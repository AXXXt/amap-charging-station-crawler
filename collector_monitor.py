"""Read-only collection metrics and the collector's structured DeepSeek event log."""
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import sqlite3
import time
import collector_diagnostics as diagnostics
import collector_health
import priority_station_scopes
import fleet_control
import device_control
import re
from typing import Literal, Optional

import pymysql
from pydantic import BaseModel, Field, model_validator

from site_exploration_bridge import quote_identifier


SCOPES = {"BAIDU_MIN240_499": "BAIDU", "AMAP_MIN240_647": "AMAP"}
PLATFORMS = tuple(SCOPES.values())
SHANGHAI = timezone(timedelta(hours=8))
DAY_SECONDS = 24 * 60 * 60
BIN_SECONDS = 300
TREND_BINS = 24
RECOVERY_TREND_DAYS = 7
RECOVERY_TOKEN_COLUMNS = ("prompt_tokens", "completion_tokens", "total_tokens")
WINDOWS = (10, 30, 60)
UNCLASSIFIED = "UNCLASSIFIED"
DEVICE_PLATFORMS = (*PLATFORMS, UNCLASSIFIED)


def midnight(stamp):
    return int(datetime.fromtimestamp(stamp, SHANGHAI).replace(hour=0, minute=0, second=0, microsecond=0).timestamp())


DEFAULT_RESULT_TABLE = "site_exploration_charging_station_result"
CATALOG_PAGE_SIZE = 50


def catalog_source(catalog, result_table):
    # Both keys are unique station identities in their respective source tables.
    if catalog == "tasks":
        return "henan_heavy_truck_charging_station_task", "task_key", "station_name", "address"
    if catalog == "archive":
        table = quote_identifier(result_table, "station result table")
        return (table, "source_key", "COALESCE(NULLIF(matched_station_name,''),requested_name)",
                "COALESCE(NULLIF(collected_address,''),source_address)")
    raise ValueError("UNKNOWN_STATION_CATALOG")


def catalog_sizes(cursor, result_table):
    counts = {}
    for catalog in ("tasks", "archive"):
        table, key, _, _ = catalog_source(catalog, result_table)
        try:
            cursor.execute(f"SELECT COUNT(*) AS n FROM {table} WHERE {key} <> ''")
            counts[catalog] = int(cursor.fetchone()["n"])
        except pymysql.MySQLError as exc:
            if exc.args[0] not in (1142, 1146):
                raise
            counts[catalog] = None  # An unavailable catalog must not erase day/round metrics.
    return counts


def read_catalog_page(connect, result_table, catalog, page, query=""):
    table, key, name, address = catalog_source(catalog, result_table)
    where = f"FROM {table} WHERE {key} <> ''"
    args = ()
    if query.strip():
        where += f" AND LOCATE(%s, CONCAT_WS(' ', {name}, city, district, {address})) > 0"
        args = (query.strip(),)
    conn = connect()
    try:
        with conn.cursor() as cur:
            cur.execute("START TRANSACTION READ ONLY")
            cur.execute(f"SELECT COUNT(*) AS n {where}", args)
            total = int(cur.fetchone()["n"])
            pages = max(1, (total + CATALOG_PAGE_SIZE - 1) // CATALOG_PAGE_SIZE)
            page = min(max(1, page), pages)
            cur.execute(f"""SELECT {name} AS name, city, district, {address} AS address {where}
                            ORDER BY city, district, name, {key} LIMIT %s OFFSET %s""",
                        (*args, CATALOG_PAGE_SIZE, (page - 1) * CATALOG_PAGE_SIZE))
            return {"items": cur.fetchall(), "total": total, "page": page, "pages": pages,
                    "pageSize": CATALOG_PAGE_SIZE}
    finally:
        conn.close()


def read_rounds(cursor):
    # Main rounds advance independently; the previous round can still have
    # supplements in flight. These UTC DATETIME fields are not session time.
    cursor.execute("""
        SELECT b.id AS batch_id, b.scope_key, r.id AS round_id, r.round_no, r.status,
               r.round_no = b.current_round AS is_current,
               CASE WHEN r.started_at IS NOT NULL THEN (
                   SELECT COUNT(*) FROM station_monitor_round started
                    WHERE started.batch_id = r.batch_id AND started.started_at IS NOT NULL
                      AND started.round_no <= r.round_no
               ) END AS display_number,
               TIMESTAMPDIFF(SECOND, '1970-01-01 00:00:00', r.started_at) AS started_at,
               TIMESTAMPDIFF(SECOND, '1970-01-01 00:00:00', r.finished_at) AS finished_at
          FROM station_monitor_batch b
          JOIN station_monitor_round r ON r.batch_id = b.id
           AND (r.round_no = b.current_round OR r.id = (
               SELECT previous.id FROM station_monitor_round previous
                WHERE previous.batch_id = b.id AND previous.round_no < b.current_round
                  AND previous.status = 'COMPLETED' AND previous.started_at IS NOT NULL
                  AND previous.finished_at IS NOT NULL
                ORDER BY previous.round_no DESC LIMIT 1
           ))
         WHERE b.status = 'ACTIVE' AND b.scope_key IN (%s, %s)
    """, tuple(SCOPES))
    return cursor.fetchall()


def read_ingestion(connect, history_table, result_table=DEFAULT_RESULT_TABLE):
    table = quote_identifier(history_table, "dynamic history table")
    conn = connect()
    try:
        with conn.cursor() as cursor:
            cursor.execute("START TRANSACTION READ ONLY")
            cursor.execute("SELECT UNIX_TIMESTAMP() AS cutoff")
            cutoff = int(cursor.fetchone()["cutoff"])
            # Count receipts from each current round's formal task IDs, including
            # receipts before midnight. Supplement IDs are in a separate table.
            cursor.execute(f"""
                SELECT b.id AS batch_id, b.scope_key, b.station_count, s.source_key, s.station_name,
                       s.city, s.station_address, s.sequence_no, r.id AS round_id,
                       TIMESTAMPDIFF(SECOND, '1970-01-01 00:00:00', r.started_at) AS round_started_at,
                       COUNT(h.id) AS round_snapshots
                  FROM station_monitor_batch b
                  LEFT JOIN station_monitor_batch_station s ON s.batch_id = b.id
                  LEFT JOIN station_monitor_round r ON r.batch_id = b.id AND r.round_no = b.current_round
                  LEFT JOIN station_monitor_task t ON t.round_id = r.id AND t.source_key = s.source_key
                  LEFT JOIN {table} h ON h.task_id = t.local_task_id AND h.source_key = t.source_key
                                      AND h.received_at > 0 AND h.received_at < %s
                 WHERE b.status = 'ACTIVE' AND b.scope_key IN (%s, %s)
                 GROUP BY b.id, b.scope_key, b.station_count, s.source_key, s.station_name,
                          s.city, s.station_address, s.sequence_no, r.id, r.started_at
            """, (cutoff, *SCOPES))
            membership = cursor.fetchall()
            cursor.execute("""
                SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE()
                   AND table_name = 'station_monitor_supplement_task'
            """)
            has_supplements = cursor.fetchone() is not None
            # Join on the task and source key. A supplement runs on its target platform.
            task_joins = """
                LEFT JOIN station_monitor_task t ON t.local_task_id = h.task_id AND t.source_key = h.source_key
                LEFT JOIN station_monitor_batch b ON b.id = t.batch_id
            """
            primary_scope = """CASE WHEN b.scope_key='AMAP_MIN240_647'
                         AND JSON_UNQUOTE(JSON_EXTRACT(t.progress,'$._fixedExecutor'))='BAIDU'
                         THEN 'BAIDU_MIN240_499' ELSE b.scope_key END"""
            scope = primary_scope
            supplement_batch = "NULL"
            if has_supplements:
                task_joins += """
                    LEFT JOIN station_monitor_supplement_task s ON s.local_task_id = h.task_id
                    LEFT JOIN station_monitor_task origin ON origin.local_task_id = s.origin_task_id
                        AND origin.batch_id = s.origin_batch_id AND origin.round_id = s.origin_round_id
                        AND origin.source_key = h.source_key
                    LEFT JOIN station_monitor_batch ob ON ob.id = origin.batch_id
                """
                scope = f"""CASE WHEN s.local_task_id IS NULL THEN {primary_scope}
                           WHEN ob.scope_key IN (%s, %s) AND (s.target_scope_key <> ob.scope_key OR s.reason IN ('TX_GAP_1','TX_GAP_2','TX_GAP_3'))
                           THEN s.target_scope_key END"""
                supplement_batch = "origin.batch_id"
            scope_args = tuple(SCOPES) if has_supplements else ()
            # Keep both Shanghai calendar days; window/trend metrics still use their own bounds.
            earliest = min(midnight(cutoff) - DAY_SECONDS, cutoff - BIN_SECONDS * TREND_BINS)
            cursor.execute(f"""
                SELECT h.source_key, h.device_id, h.received_at, {scope} AS collector_scope,
                       {supplement_batch} AS supplement_batch, h.price_json, h.current_price, h.pile_idle, h.pile_busy,
                       JSON_LENGTH(h.pile_json) AS pile_items, JSON_EXTRACT(h.pile_json, '$[*].status') AS pile_statuses
                  FROM {table} h {task_joins}
                 WHERE COALESCE(h.task_id,'') NOT LIKE 'HF-%%' AND h.received_at >= %s AND h.received_at < %s
            """, (*scope_args, earliest, cutoff))
            receipts = cursor.fetchall()
            cursor.execute(f"""
                SELECT h.source_key, h.device_id, {scope} AS collector_scope, MAX(h.received_at) AS received_at
                  FROM {table} h {task_joins}
                 WHERE COALESCE(h.task_id,'') NOT LIKE 'HF-%%' AND h.received_at > 0 AND h.received_at < %s
                 GROUP BY h.source_key, h.device_id, collector_scope
            """, (*scope_args, cutoff))
            latest = cursor.fetchall()
            rounds = read_rounds(cursor)
            supplement_tasks = None
            if has_supplements:
                cursor.execute("""
                    SELECT b.id AS batch_id, b.scope_key, b.status AS batch_status, s.target_scope_key,
                           SUM(s.status = 0) AS pending,
                           SUM(s.status IN (1, 2)) AS running,
                           SUM(s.status = 4 AND s.finished_at >= %s AND s.finished_at < %s) AS failed_today
                      FROM station_monitor_batch b
                      JOIN station_monitor_supplement_task s ON s.origin_batch_id = b.id
                      JOIN station_monitor_task origin ON origin.local_task_id = s.origin_task_id
                           AND origin.batch_id = b.id AND origin.round_id = s.origin_round_id
                     WHERE b.status IN ('ACTIVE','DRAINED') AND b.scope_key IN (%s, %s)
                       AND s.target_scope_key IN (%s, %s) AND s.reason <> 'MOVED_TO_TENCENT'
                       AND (s.target_scope_key <> b.scope_key OR s.reason IN ('TX_GAP_1','TX_GAP_2','TX_GAP_3'))
                       AND s.created_at < %s
                       AND (s.status IN (0, 1, 2) OR (s.finished_at >= %s AND s.finished_at < %s))
                     GROUP BY b.id, b.scope_key, b.status, s.target_scope_key
                """, (midnight(cutoff), cutoff, *SCOPES, *SCOPES, cutoff, midnight(cutoff), cutoff))
                supplement_tasks = cursor.fetchall()
            catalogs = catalog_sizes(cursor, result_table)
            tasks = diagnostics.read_tasks(cursor, SCOPES, cutoff, midnight(cutoff), has_supplements)
        return summarize_ingestion(cutoff, membership, receipts, latest, has_supplements,
                                   rounds=rounds, supplement_tasks=supplement_tasks, catalogs=catalogs, tasks=tasks)
    finally:
        try:
            conn.rollback()
        finally:
            conn.close()


def summarize_round_coverage(membership, confirmed, ready):
    platforms = dict.fromkeys(PLATFORMS)
    for row in membership:
        platform = SCOPES[row["scope_key"]]
        if not ready[platform] or row.get("round_id") is None:
            continue
        if platforms[platform] is None:
            scope_size = len(confirmed[platform])
            platforms[platform] = {"startedAt": row["round_started_at"], "stations": 0,
                                   "stationsInScope": scope_size, "outstanding": scope_size, "snapshots": 0}
        if row["source_key"] in confirmed[platform] and row["round_snapshots"] > 0:
            stats = platforms[platform]
            stats["stations"] += 1
            stats["outstanding"] -= 1
            stats["snapshots"] += row["round_snapshots"]
    total = None
    expected = [platforms[p] for p in PLATFORMS if confirmed[p] or not ready[p]]
    if expected and all(stats is not None for stats in expected):
        total = {key: sum(stats[key] for stats in expected)
                 for key in ("stations", "stationsInScope", "outstanding", "snapshots")}
    return {"platforms": platforms, "total": total}


def summarize_round_times(cutoff, rounds, batches, ready):
    result = {p: {"current": None, "lastCompleted": None} if ready[p] and rounds is not None else None
              for p in PLATFORMS}
    for row in rounds or []:
        platform = SCOPES.get(row["scope_key"])
        if not platform or result[platform] is None or row["batch_id"] not in batches[platform]:
            continue
        start, finish = row.get("started_at"), row.get("finished_at")
        end = finish if finish is not None else cutoff
        elapsed = end - start if start is not None and start <= end <= cutoff else None
        record = {"id": row["round_id"], "number": row["round_no"], "displayNumber": row.get("display_number"),
                  "status": row["status"],
                  "startedAt": start, "finishedAt": finish, "elapsedSeconds": elapsed}
        if row["is_current"]:
            result[platform]["current"] = record
        elif row["status"] == "COMPLETED" and finish is not None and finish <= cutoff:
            result[platform]["lastCompleted"] = record
    return result


def summarize_supplement_tasks(rows, batches, ready):
    if rows is None or not all(ready.values()):
        return None
    result = {p: {"pending": 0, "running": 0, "failedToday": 0} for p in PLATFORMS}
    for row in rows:
        owner = SCOPES.get(row["scope_key"])
        target = SCOPES.get(row["target_scope_key"])
        if not owner or (row["batch_id"] not in batches[owner] and row.get('batch_status') != 'DRAINED'):
            continue
        if target == "AMAP" or (owner == "AMAP" and target == "BAIDU"):
            # Old, already leased AMap → Baidu jobs remain separately attributable.
            lane = "BAIDU" if target == "AMAP" else "AMAP"
            for output, field in (("pending", "pending"), ("running", "running"), ("failedToday", "failed_today")):
                result[lane][output] += int(row[field] or 0)
    return result


def summarize_ingestion(cutoff, membership, receipts, latest, has_supplements, *,
                        rounds=None, supplement_tasks=None, catalogs=None, tasks=None):
    batches = {platform: set() for platform in PLATFORMS}
    members = {platform: set() for platform in PLATFORMS}
    for row in membership:
        platform = SCOPES[row["scope_key"]]
        batches[platform].add(row["batch_id"])
        if row["source_key"]:
            members[platform].add(row["source_key"])
    ready = {platform: len(batches[platform]) == 1 for platform in PLATFORMS}
    # A unified batch has no separate AMap primary. An old, incomplete pair
    # must still raise an availability warning instead of hiding lost stations.
    unified = (ready['BAIDU'] and not batches['AMAP'] and
               membership[0].get('station_count') == priority_station_scopes.fixed_count())
    if unified:
        ready['AMAP'] = True
    overlap = set.intersection(*members.values())
    confirmed = {platform: members[platform] - overlap if ready[platform] else set() for platform in PLATFORMS}
    ownership = {key: platform for platform, keys in confirmed.items() for key in keys}
    unassigned = set.union(*members.values()) - ownership.keys()
    today_start = midnight(cutoff)
    yesterday_start = today_start - DAY_SECONDS
    trend_start = cutoff - TREND_BINS * BIN_SECONDS
    trend = [{"endAt": trend_start + (i + 1) * BIN_SECONDS, "BAIDU": 0, "AMAP": 0} for i in range(TREND_BINS)]
    platform_rows = defaultdict(list)
    collector_rows = defaultdict(list)
    by_device = defaultdict(list)
    supplement_rows = defaultdict(list)
    fallback_rows, tencent_rows = [], []
    for row in receipts:
        stamp = row["received_at"]
        if stamp < min(yesterday_start, trend_start) or stamp >= cutoff:
            continue
        key = row["source_key"]
        owner = ownership.get(key, "UNASSIGNED" if key in unassigned else "OUTSIDE")
        platform_rows[owner].append(row)
        if owner not in PLATFORMS:
            continue
        # Tencent contributes to station coverage, but is separately metered.
        # Do not label it as an unknown AMap/Baidu client or inflate their rates.
        if (row.get("device_id") or "").startswith("tx-"):
            tencent_rows.append(row)
            continue
        collector = SCOPES.get(row["collector_scope"])
        if collector == 'AMAP' and row.get('supplement_batch') is not None:
            fallback_rows.append(row)
        collector_rows[collector].append(row)
        by_device[row["device_id"] or ""].append((collector, row))
        if collector and stamp >= trend_start:
            trend[(stamp - trend_start) // BIN_SECONDS][collector] += 1
        if collector and collector != owner and row["supplement_batch"] in batches[owner]:
            supplement_rows[owner].append(row)

    def count(rows):
        return {"snapshots": len(rows), "stations": len({r["source_key"] for r in rows if r["source_key"]})}

    def window_counts(rows):
        return {str(n): count([r for r in rows if r["received_at"] >= cutoff - 60 * n]) for n in WINDOWS}

    def daily(rows, start, end):
        return count([r for r in rows if start <= r["received_at"] < end])

    def today(rows):
        return daily(rows, today_start, cutoff)

    def section(rows, stations):
        stats = {"windows": window_counts(rows)}
        for name, start, end in (("today", today_start, cutoff), ("yesterday", yesterday_start, today_start)):
            totals = daily(rows, start, end)
            stats[name] = {**totals, "stationsInScope": stations, "outstanding": stations - totals["stations"]}
        return stats

    latest_station = {}
    latest_device = {}
    latest_collector = {}
    latest_by_device_platform = defaultdict(dict)
    for row in latest:
        if row["source_key"] in ownership:
            stamp = row["received_at"]
            source = row["source_key"]
            latest_station[source] = max(stamp, latest_station.get(source, 0))
            device = row["device_id"] or ""
            if device.startswith("tx-"):
                continue
            latest_device[device] = max(stamp, latest_device.get(device, 0))
            collector = SCOPES.get(row["collector_scope"])
            platform = collector or UNCLASSIFIED
            device_latest = latest_by_device_platform[device]
            device_latest[platform] = max(stamp, device_latest.get(platform, 0))
            if collector:
                latest_collector[collector] = max(stamp, latest_collector.get(collector, 0))
    all_formal_rows = [r for platform in PLATFORMS for r in platform_rows[platform]]
    all_ready = all(ready.values())
    # Retain the name snapshot in the cache. The overview omits this list and the
    # authenticated paginated endpoint reads it without a second database scan.
    covered_today = {r["source_key"] for r in all_formal_rows if today_start <= r["received_at"] < cutoff}
    quality = diagnostics.quality_by_station(all_formal_rows, today_start, cutoff)
    previous = diagnostics.quality_by_station(all_formal_rows, yesterday_start, cutoff - DAY_SECONDS)
    quality_counts = Counter(quality.values())
    task_map, queues, claimable = diagnostics.summarize_tasks(tasks or [], SCOPES, cutoff)
    quality_rows = []
    outstanding_today = None
    if all_ready:
        outstanding_today = []
        for row in membership:
            source = row["source_key"]
            if source not in ownership:
                continue
            station = {"sourceKey": source, "name": row.get("station_name") or "未登记站名",
                       "platform": ownership[source], "city": row.get("city") or "",
                       "address": row.get("station_address") or "", "latestAt": latest_station.get(source)}
            if source in covered_today:
                quality_rows.append({**station, "quality": quality[source]})
            else:
                outstanding_today.append({**station, **diagnostics.missing_reason(task_map[source], today_start, cutoff)})
        quality_rows.sort(key=lambda r: (r['name'], r['sourceKey']))
        outstanding_today.sort(key=lambda row: (PLATFORMS.index(row["platform"]), row["name"], row["sourceKey"]))
    devices = {}
    for device in (by_device.keys() | latest_device.keys()):
        rows = by_device[device]
        devices[device] = {
            "windows": {p: window_counts([r for collector, r in rows if collector == p]) for p in PLATFORMS},
            "unclassified": window_counts([r for collector, r in rows if collector is None]),
            "total": window_counts([r for _, r in rows]),
            "latestAt": latest_device.get(device),
            "latestByPlatform": latest_by_device_platform.get(device, {}),
        }
    return {
        "cutoff": cutoff, "dayStart": today_start, "yesterdayStart": yesterday_start,
        "batches": {p: sorted(batches[p]) for p in PLATFORMS},
        "fixedDispatch": {"unified": unified, "tencentToday": today(tencent_rows),
                          "fallbackToday": today(fallback_rows) if has_supplements else None},
        "platforms": {p: section(platform_rows[p], len(confirmed[p])) if ready[p] else None for p in PLATFORMS},
        "total": section(all_formal_rows, len(ownership)) if all_ready else None,
        "roundCoverage": summarize_round_coverage(membership, confirmed, ready),
        "catalogs": catalogs,
        "rounds": summarize_round_times(cutoff, rounds, batches, ready),
        "supplementTasks": summarize_supplement_tasks(supplement_tasks, batches, ready),
        "outstandingToday": outstanding_today, "qualityRows": quality_rows if all_ready else None,
        "quality": {"counts": {k: quality_counts[k] for k in diagnostics.QUALITY},
                    "yesterdaySameTime": sum(v == 'COMPLETE' for v in previous.values())} if all_ready else None,
        "queues": {p: queues[p] if ready[p] and tasks is not None else None for p in PLATFORMS},
        "claimableSince": claimable if all_ready and tasks is not None else None,
        "threeDayOutstandingCount": (sum(stale_for_three_days(row, today_start) for row in outstanding_today)
                                     if outstanding_today is not None else None),
        "speed": {
            "platforms": {p: {"windows": window_counts(collector_rows[p]), "latestAt": latest_collector.get(p)}
                          for p in PLATFORMS},
            "total": {"windows": window_counts(collector_rows["BAIDU"] + collector_rows["AMAP"])},
            "unclassified": {"windows": window_counts(collector_rows[None]), "today": today(collector_rows[None])},
        } if all_ready else None,
        "trend": trend if all_ready else None,
        "devices": devices,
        "overlapStations": len(overlap), "unassignedStations": len(unassigned),
        "outside": {"windows": window_counts(platform_rows["OUTSIDE"]), "today": today(platform_rows["OUTSIDE"]) } if all_ready else None,
        "unassigned": {"windows": window_counts(platform_rows["UNASSIGNED"]), "today": today(platform_rows["UNASSIGNED"])},
        "supplement": {p: {"windows": window_counts(supplement_rows[p]), "today": today(supplement_rows[p])}
                       for p in PLATFORMS} if all_ready and has_supplements else None,
    }


def stale_for_three_days(row, day_start):
    return row["latestAt"] is None or row["latestAt"] < day_start - 2 * DAY_SECONDS


def outstanding_rows(ingestion, days):
    rows = ingestion.get("outstandingToday")
    if rows is None or ingestion.get("total") is None:
        raise ValueError("MONITOR_STATION_LIST_UNAVAILABLE")
    if days == 3:
        return [row for row in rows if stale_for_three_days(row, ingestion["dayStart"])]
    return rows


def name_review_version(ingestion, rows):
    # A confirmation covers all pages, but only these identities, owners and original names.
    members = sorted((r["platform"], r["sourceKey"], r["name"]) for r in rows)
    value = [ingestion["dayStart"], ingestion["batches"], members]
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def public_ingestion(ingestion):
    return {key: value for key, value in ingestion.items() if key not in {"outstandingToday", "qualityRows"}}


def valid_list_filters(days, reason, quality):
    return ((days == 1 or (days == 3 and not (reason or quality))) and not (reason and quality)
            and (reason is None or reason in diagnostics.REASONS)
            and (quality is None or quality in ('ALL', *diagnostics.QUALITY)))


def list_outstanding(ingestion, *, platform=None, query="", page=1, page_size=50, days=1, reason=None, quality=None):
    if not valid_list_filters(days, reason, quality):
        raise ValueError("INVALID_STATION_LIST_FILTERS")
    rows = ingestion.get('qualityRows') if quality else outstanding_rows(ingestion, days)
    if rows is None:
        raise ValueError("MONITOR_STATION_LIST_UNAVAILABLE")
    term = query.strip().casefold()
    filtered = [row for row in rows if (not platform or row["platform"] == platform)
                and (not reason or row.get("reason") == reason)
                and (not quality or quality == "ALL" or row.get("quality") == quality)
                and (not term or term in " ".join((row["name"], row["city"], row["address"])).casefold())]
    pages = max(1, (len(filtered) + page_size - 1) // page_size)
    page = max(1, min(page, pages))
    counts = Counter(row["platform"] for row in rows)
    reason_counts = Counter(row.get("reason") for row in rows if not platform or row["platform"] == platform)
    quality_counts = Counter(row.get("quality") for row in rows if not platform or row["platform"] == platform)
    return {"cutoff": ingestion["cutoff"], "dayStart": ingestion["dayStart"], "total": len(rows),
            "reasonCounts": {k: reason_counts[k] for k in diagnostics.REASONS},
            "qualityCounts": {k: quality_counts[k] for k in diagnostics.QUALITY},
            "windowStart": ingestion["dayStart"] - (days - 1) * DAY_SECONDS,
            "listVersion": name_review_version(ingestion, rows) if days == 3 else None,
            "platforms": {p: counts[p] for p in PLATFORMS},
            "matched": len(filtered), "page": page, "pageSize": page_size, "pages": pages,
            "items": filtered[(page - 1) * page_size:page * page_size]}


class MonitorPhone(BaseModel):
    id: str = Field(min_length=1)  # ADB serial when available, otherwise a local inventory identifier.
    name: str = Field(min_length=1)
    clients: dict[Literal["BAIDU", "AMAP"], list[str]] = Field(default_factory=dict)


class MonitorDeviceRoster(BaseModel):
    phones: list[MonitorPhone] = Field(default_factory=list)
    excluded: list[str] = Field(default_factory=list)


def read_device_view(ingestion, operations, db_path):
    path = Path(db_path).with_name("collector-monitor-devices.json")
    try:
        roster = MonitorDeviceRoster.model_validate_json(path.read_bytes())
        if len({phone.id for phone in roster.phones}) != len(roster.phones):
            raise ValueError("Duplicate phone identifiers in the collector monitor roster")
    except FileNotFoundError:
        roster = MonitorDeviceRoster()
    except (OSError, ValueError):
        return {**build_device_view(ingestion, operations), "inventoryError": True}
    return build_device_view(ingestion, operations, roster)


def build_device_view(ingestion, operations, roster=None):
    """Resolve the physical phone separately from each app and its actual receipt platform."""
    roster = roster or MonitorDeviceRoster()
    registered = {row["id"]: row for row in (operations or {}).get("devices", [])}
    readings = (ingestion or {}).get("devices", {})
    can_measure = (ingestion or {}).get("total") is not None
    aliases = defaultdict(set)
    phones = {}

    def app(platform, expected=False):
        return {"platform": platform, "expected": expected, "clientIds": [], "registrationIds": [],
                "snapshots": {str(w): None for w in WINDOWS}, "latestAt": None}

    def phone(phone_id, name, expected):
        return {"id": phone_id, "name": name, "apps": {p: app(p, p in expected) for p in PLATFORMS}}

    def windows_for(reading, platform):
        if platform == UNCLASSIFIED:
            return reading.get("unclassified", {})
        return reading.get("windows", {}).get(platform, {})

    def add_client(lane, client_id, registration, reading):
        lane["clientIds"].append(client_id)
        if registration:
            lane["registrationIds"].append(client_id)
        if can_measure:
            windows = windows_for(reading, lane["platform"])
            for window in lane["snapshots"]:
                lane["snapshots"][window] = (lane["snapshots"][window] or 0) + windows.get(window, {}).get("snapshots", 0)
            last = reading.get("latestByPlatform", {}).get(lane["platform"])
            if last and last > (lane["latestAt"] or 0):
                lane["latestAt"] = last

    for entry in roster.phones:
        phones[entry.id] = phone(entry.id, entry.name, entry.clients)
        for platform, client_aliases in entry.clients.items():
            for client_alias in filter(None, client_aliases):
                aliases[client_alias].add((entry.id, platform))

    excluded = set(roster.excluded)
    longest_window = str(max(WINDOWS))
    unassigned = []
    for client_id in sorted(registered.keys() | readings.keys()):
        device = registered.get(client_id, {})
        reading = readings.get(client_id, {})
        code = device.get("deviceCode")
        diagnostic = client_id in excluded or (code is not None and code in excluded)
        if diagnostic:
            # Disregard diagnostic registration and heartbeat, but account for any actual receipts.
            device = {}
            code = None
        matches = aliases.get(client_id, set()) | aliases.get(code, set()) if not diagnostic else set()
        phone_ids = {identity for identity, _ in matches}
        serial = (device.get("adbSerial") or "").strip()
        if serial:
            phone_ids.add(serial)
        identity = next(iter(phone_ids)) if len(phone_ids) == 1 else None

        registered_platform = (device.get("platform") or UNCLASSIFIED) if device else None
        declared_platforms = {platform for _, platform in matches}
        if registered_platform is not None:
            declared_platforms.add(registered_platform)
        # Keep recent unmatched receipts visible, without treating old history-only IDs as new phones.
        show_client = bool(identity or device)
        for platform in DEVICE_PLATFORMS:
            recent = windows_for(reading, platform).get(longest_window, {}).get("snapshots", 0)
            has_history = platform in reading.get("latestByPlatform", {})
            if not (recent or show_client and (platform in declared_platforms or has_history)):
                continue
            if identity is not None:
                if identity not in phones:
                    phones[identity] = phone(identity, device.get("name") or "手机", ())
                apps = phones[identity]["apps"]
                if platform not in apps:
                    apps[platform] = app(platform)
                lane = apps[platform]
            else:
                lane = app(platform)
                unassigned.append(lane)
            # A heartbeat from one app cannot describe an upload on the other platform.
            add_client(lane, client_id, device if registered_platform == platform else None, reading)

    return {"phones": list(phones.values()), "unassigned": unassigned}


class RecoveryUsage(BaseModel):
    promptTokens: int = Field(strict=True, ge=0, le=10_000_000)
    completionTokens: int = Field(strict=True, ge=0, le=10_000_000)
    totalTokens: int = Field(strict=True, ge=0, le=10_000_000)

    @model_validator(mode="after")
    def check_total(self):
        if self.totalTokens != self.promptTokens + self.completionTokens:
            raise ValueError("totalTokens must equal promptTokens plus completionTokens")
        return self


class RecoveryEvent(BaseModel):
    invocationId: str = Field(pattern=r"^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$", min_length=36, max_length=36)
    stage: Literal["OPEN_MAP", "SEARCH_INPUT", "SEARCH", "OPEN_DETAIL", "READ_DETAIL", "PRICE"]
    cause: Literal["POPUP", "UNEXPECTED_PAGE", "STAGE_TIMEOUT"]
    outcome: Literal["REQUESTED", "NO_ACTION", "REJECTED", "RESUMED", "NEEDS_REVIEW", "CANCELLED"]
    modelStatus: Literal["PENDING", "DECISION", "HTTP_ERROR", "NETWORK_ERROR", "INVALID_RESPONSE", "TIMEOUT", "CANCELLED"] = "PENDING"
    action: Optional[Literal["PAUSE_AND_BACK", "PAUSE_AND_CLOSE_OVERLAY", "CLICK_NODE", "NONE"]] = None
    modelMs: Optional[int] = Field(default=None, ge=0, le=120_000)
    httpStatus: Optional[int] = Field(default=None, ge=100, le=599)
    appliedActions: int = Field(default=0, ge=0, le=20)
    usage: Optional[RecoveryUsage] = None


def init_schema(conn):
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS collector_monitor_progress (
            device_id TEXT PRIMARY KEY, enabled_at INTEGER NOT NULL DEFAULT 0,
            task_ref TEXT NOT NULL DEFAULT '', stage TEXT NOT NULL DEFAULT '', changed_at INTEGER NOT NULL DEFAULT 0,
            rest_until INTEGER NOT NULL DEFAULT 0, rest_kind TEXT NOT NULL DEFAULT ''
        );
        CREATE TABLE IF NOT EXISTS collector_recovery_event (
            device_id TEXT NOT NULL,
            invocation_id TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            stage TEXT NOT NULL,
            cause TEXT NOT NULL,
            outcome TEXT NOT NULL,
            model_status TEXT NOT NULL,
            action TEXT,
            model_ms INTEGER,
            http_status INTEGER,
            applied_actions INTEGER NOT NULL,
            prompt_tokens INTEGER,
            completion_tokens INTEGER,
            total_tokens INTEGER,
            PRIMARY KEY (device_id, invocation_id)
        );
        CREATE INDEX IF NOT EXISTS idx_recovery_received ON collector_recovery_event(received_at);
    """)
    with conn:
        conn.execute("BEGIN IMMEDIATE")
        columns = {row[1] for row in conn.execute("PRAGMA table_info(collector_recovery_event)")}
        for name in RECOVERY_TOKEN_COLUMNS:
            if name not in columns:
                conn.execute(f"ALTER TABLE collector_recovery_event ADD COLUMN {name} INTEGER")


def record_heartbeat(conn, device_id, capabilities, previous_heartbeat, now):
    running = capabilities.get('collectionRunning')
    if not isinstance(running, bool):
        return
    conn.execute('INSERT OR IGNORE INTO collector_monitor_progress(device_id) VALUES (?)', (device_id,))
    if not running:
        conn.execute("""UPDATE collector_monitor_progress SET enabled_at=0, rest_until=0, rest_kind='',
                     task_ref='', stage='', changed_at=0 WHERE device_id=? AND enabled_at<>0""", (device_id,))
        return
    conn.execute('''UPDATE collector_monitor_progress SET enabled_at=?
                    WHERE device_id=? AND (enabled_at=0 OR ?)''',
                 (now, device_id, not heartbeat_recent(previous_heartbeat, now)))
    kind = capabilities.get('plannedRestKind')
    left = capabilities.get('plannedRestSeconds')
    if kind in ('BAIDU_REST', 'COOLDOWN') and type(left) is int and 0 < left <= 3600:
        # Convert remaining duration to server time. Repeated heartbeats must not push a fixed deadline out.
        conn.execute('''UPDATE collector_monitor_progress SET rest_until=?,rest_kind=? WHERE device_id=?
                        AND (rest_kind<>? OR ABS(rest_until-?)>5)''', (now + left, kind, device_id, kind, now + left))


MONITOR_STAGES = {'OPEN_MAP', 'SEARCH_INPUT', 'SEARCH', 'OPEN_DETAIL', 'READ_DETAIL', 'PRICE', 'SAVING', 'RETURNING'}


def record_task_step(conn, device_id, task_id, stage, now):
    if not stage:
        return  # A lease heartbeat alone is not a change of step.
    conn.execute('INSERT OR IGNORE INTO collector_monitor_progress(device_id) VALUES (?)', (device_id,))
    if stage == 'BAIDU_REST':
        conn.execute("""UPDATE collector_monitor_progress SET task_ref='',stage=?,changed_at=?,rest_until=?,rest_kind=?
                        WHERE device_id=?""", (stage, now, now + 300, stage, device_id))
    else:
        conn.execute("""UPDATE collector_monitor_progress SET task_ref=?,stage=?,changed_at=?,rest_until=0,rest_kind=''
                        WHERE device_id=? AND (task_ref<>? OR stage<>?)""", (task_id or '', stage, now, device_id, task_id or '', stage))


def device_diagnostic(device, ingestion, now):
    track = device.pop('_track', {})
    if not device['online'] or device['stopRequired'] or device['runRequested'] is not True or not track.get('enabled_at'):
        return None
    # High-frequency standby deliberately ignores the formal backlog for up to 30 min.
    if device.get('collectionMode') in ('OTHER', 'HIGH_FREQUENCY'):
        return None
    platform = device['platform']
    rest = track.get('rest_until', 0)
    if rest > now:
        return {'state': 'RESTING', 'step': track['rest_kind'], 'until': rest}
    if not ingestion or not ingestion.get('claimableSince') or abs(now - ingestion['cutoff']) > 90:
        return None
    receipt = ingestion.get('devices', {}).get(device['id'], {}).get('latestByPlatform', {}).get(platform, 0)
    since = max(track['enabled_at'], track['changed_at'], receipt or 0, rest)
    busy = bool(device['currentTaskId'])
    if busy:
        if device['currentTaskId'] != track['task_ref']:
            return None  # Old pointer: wait for a confirmed task event.
        step, threshold = track['stage'], 300
    else:
        ready_at = ingestion['claimableSince'].get(platform)
        if ready_at is None:
            return None
        since = max(since, ready_at)
        after_rest = bool(rest and track['rest_kind'] == 'BAIDU_REST')
        step, threshold = ('AFTER_REST', 120) if after_rest else ('WAIT_CLAIM', 480)
    if now - since < threshold:
        return None
    return {'state': 'STALLED', 'step': step, 'since': since, 'seconds': now - since}


def attach_diagnostics(ingestion, operations):
    devices = operations['devices'] if operations else []
    for device in devices:
        device['diagnostic'] = device_diagnostic(device, ingestion, operations['checkedAt'])
    if not ingestion or not ingestion.get('queues'):
        return
    # The copy belongs to this response, not to the shared MySQL snapshot cache.
    queues = dict(ingestion['queues'])
    for platform, report in queues.items():
        if not report or not report['remaining']:
            continue
        clients = [d for d in devices if d['platform'] == platform and d.get('collectionMode') not in ('OTHER', 'HIGH_FREQUENCY')]
        active = [d for d in clients if d['online'] and not d['stopRequired'] and d['runRequested'] is True]
        active_states = {(d['diagnostic'] or {}).get('state') for d in active}
        if active and None in active_states:
            continue
        if 'STALLED' in active_states:
            state = 'STALLED'
        elif active:
            state = 'RESTING'
        elif any(d['online'] for d in clients) and all(d['stopRequired'] or d['runRequested'] is False for d in clients if d['online']):
            state = 'PAUSED'
        elif clients and not any(d['online'] for d in clients):
            state = 'OFFLINE'
        else:
            state = 'UNKNOWN'
        queues[platform] = {**report, 'estimateState': state, 'estimate': None}
    ingestion['queues'] = queues


def save_event(conn, device_id, event, now):
    usage = event.usage if event.outcome != "REQUESTED" else None
    tokens = (usage.promptTokens, usage.completionTokens, usage.totalTokens) if usage else (None, None, None)
    with conn:
        conn.execute("""
            INSERT INTO collector_recovery_event (device_id, invocation_id, received_at, updated_at, stage, cause,
                outcome, model_status, action, model_ms, http_status, applied_actions,
                prompt_tokens, completion_tokens, total_tokens)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(device_id, invocation_id) DO UPDATE SET
                updated_at=excluded.updated_at, outcome=excluded.outcome, model_status=excluded.model_status,
                action=excluded.action, model_ms=excluded.model_ms, http_status=excluded.http_status,
                applied_actions=excluded.applied_actions, prompt_tokens=excluded.prompt_tokens,
                completion_tokens=excluded.completion_tokens, total_tokens=excluded.total_tokens
            WHERE collector_recovery_event.outcome='REQUESTED' AND excluded.outcome<>'REQUESTED'
              AND collector_recovery_event.stage=excluded.stage AND collector_recovery_event.cause=excluded.cause
        """, (device_id, event.invocationId, now, now, event.stage, event.cause, event.outcome,
              event.modelStatus, event.action, event.modelMs, event.httpStatus, event.appliedActions, *tokens))
        conn.execute("DELETE FROM collector_recovery_event WHERE received_at < ?", (now - 30 * DAY_SECONDS,))


def device_platform(device):
    try:
        package = json.loads(device["capabilities"]).get("targetPackage", "")
    except (AttributeError, ValueError, TypeError):
        package = ""
    return {"com.baidu.baidumap": "BAIDU", "com.autonavi.minimap": "AMAP"}.get(str(package).lower())


def switch_caps(device):
    try:
        caps = json.loads(device['capabilities'])
    except (ValueError, TypeError):
        return {}
    if not isinstance(caps, dict) or caps.get('remoteDeviceControl') != 1 or caps.get('collectorSwitch') != 1:
        return {}
    key = caps.get('phonePair')
    return caps if isinstance(key, str) and re.fullmatch(r'[a-f0-9]{64}', key) else {}


def switch_pairs(conn):
    # Ignore names, roster aliases and short Android ID suffixes. Ambiguous registrations fail closed.
    phones = defaultdict(list)
    for row in conn.execute('SELECT * FROM collector_device'):
        caps = switch_caps(row)
        if caps:
            phones[caps['phonePair']].append(row)
    pairs = {}
    for rows in phones.values():
        if len(rows) == 2 and {device_platform(d) for d in rows} == {'AMAP', 'BAIDU'}:
            a, b = rows
            pairs[a['id']], pairs[b['id']] = b, a
    return pairs


def switch_problem(conn, source, target, now, *, stopping=None, continue_stop=False):
    if not target:
        return '未找到同机采集端，请安装并升级两个采集程序'
    # A paired idle Xiaomi app can be frozen despite having accessibility enabled. Only
    # upgraded peers may attempt wake-up. The stop receipt must prove the peer responded.
    can_wake = switch_caps(source).get('peerWake') == switch_caps(target).get('peerWake') == 1
    if stopping and can_wake and (target['last_heartbeat_at'] or '') <= stopping['requested_at']:
        return '同机采集端未响应唤醒，请检查无障碍和后台权限'
    for row in (source, target):
        caps = switch_caps(row)
        health = caps.get('health')
        # Fleet stop marks even frozen, already idle clients STOPPING. They must still
        # report a fresh idle heartbeat before the source's receipt can authorize START.
        waking = (row is target and not stopping and can_wake and target['status'] in ('STOPPED', 'STOPPING')
                  and bool(target['last_heartbeat_at']))
        if (not waking and not heartbeat_recent(row['last_heartbeat_at'], now)) or caps.get('accessibilityConnected') is not True:
            return '请确认同机两端在线并已开启无障碍'
        if not isinstance(health, dict) or health.get('shizuku') != 'READY' or health.get('screenOn') is not True or health.get('locked') is not False:
            return '请亮屏解锁并确认两端已授权 Shizuku'
        command = device_control.latest(conn, row['id'])
        if command and (not stopping or command['id'] != stopping['id']):
            if continue_stop and row is source and device_control.pending_plain_stop(command):
                continue
            if command['status'] == 'QUEUED' or not command['release_complete']:
                return '同机已有指令等待执行'
            if stopping and command['id'] > stopping['id']:
                return '目标端已有更新的指令'
    caps = switch_caps(target)
    if caps.get('plannedRestKind') or switch_caps(source).get('plannedRestKind') == 'BAIDU_REST':
        return '设备正在计划休息，稍后再切换'
    if caps.get('collectionRunning') is not False or target['current_task_id']:
        return '目标端已在采集或仍持有任务'
    return ''


def heartbeat_recent(value, now):
    try:
        heartbeat = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if heartbeat.tzinfo is None:
            heartbeat = heartbeat.replace(tzinfo=timezone.utc)
        # The poll clock is integer seconds; a heartbeat in that same second is not in the future.
        return 0 <= now - int(heartbeat.timestamp()) <= 90
    except (AttributeError, ValueError):
        return False


def read_operations_db(db_path, **filters):
    uri = Path(db_path).resolve().as_uri() + "?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=5)
    try:
        conn.row_factory = sqlite3.Row
        conn.execute("BEGIN")
        return read_operations(conn, **filters)
    finally:
        try:
            conn.rollback()
        finally:
            conn.close()


def summarize_recovery(conn, now):
    """Use the original receipt time for both call and usage totals, including late results."""
    start = midnight(now) - (RECOVERY_TREND_DAYS - 1) * DAY_SECONDS
    daily = [
        {"date": datetime.fromtimestamp(start + offset * DAY_SECONDS, SHANGHAI).date().isoformat(),
         "calls": 0, "usageReported": 0, "promptTokens": 0, "completionTokens": 0, "totalTokens": 0}
        for offset in range(RECOVERY_TREND_DAYS)
    ]
    counts_today = Counter()
    attention = 0
    # Local read-only previews can point at a database the new release has not migrated yet.
    columns = {row[1] for row in conn.execute("PRAGMA table_info(collector_recovery_event)")}
    token_summary = ("COUNT(total_tokens), SUM(prompt_tokens), SUM(completion_tokens), SUM(total_tokens)"
                     if set(RECOVERY_TOKEN_COLUMNS) <= columns else "0, NULL, NULL, NULL")
    for offset, outcome, model_status, calls, reported, prompt, completion, tokens in conn.execute(f"""
        SELECT (received_at - ?) / ? AS day_offset, outcome, model_status, COUNT(*), {token_summary}
          FROM collector_recovery_event WHERE received_at BETWEEN ? AND ?
         GROUP BY day_offset, outcome, model_status
    """, (start, DAY_SECONDS, start, now)):
        day = daily[offset]
        day["calls"] += calls
        day["usageReported"] += reported
        day["promptTokens"] += prompt or 0
        day["completionTokens"] += completion or 0
        day["totalTokens"] += tokens or 0
        if offset == len(daily) - 1:
            counts_today[outcome] += calls
            if outcome in {"NEEDS_REVIEW", "REJECTED"} or (outcome == "NO_ACTION" and model_status in {
                "HTTP_ERROR", "NETWORK_ERROR", "INVALID_RESPONSE", "TIMEOUT"
            }):
                attention += calls
    for day in daily:
        if day["calls"] and not day["usageReported"]:
            day.update(promptTokens=None, completionTokens=None, totalTokens=None)
    return daily, counts_today, attention


def read_operations(conn, now=None, outcome=None, device_id=None, before=None, log_days=1, *, devices_only=False):
    """Read only metadata and bounded, structured recovery events from the mobile database."""
    if now is None:
        now = int(time.time())
    state = conn.execute("SELECT * FROM fleet_control WHERE id=1").fetchone()
    generation = state["generation"]
    tracks = {}
    if conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='collector_monitor_progress'").fetchone():
        tracks = {r['device_id']: dict(r) for r in conn.execute('SELECT * FROM collector_monitor_progress')}
    devices = []
    pairs = switch_pairs(conn)
    for row in conn.execute("""
        SELECT d.*, COALESCE(c.allowed_generation, 0) AS allowed_gen,
               COALESCE(c.stopped_generation, 0) AS stopped_gen
          FROM collector_device d LEFT JOIN fleet_device_control c ON c.device_id = d.id
         ORDER BY d.name, d.id
    """):
        try:
            capabilities = json.loads(row["capabilities"]) or {}
        except (TypeError, ValueError):
            capabilities = {}
        if not isinstance(capabilities, dict):
            capabilities = {}
        control = fleet_control.snapshot(conn, row)
        devices.append({"id": row["id"], "name": row["name"], "platform": device_platform(row),
                        "_track": tracks.get(row["id"], {}),
                        "deviceCode": row["device_code"] if "device_code" in row.keys() else None,
                        "adbSerial": row["adb_serial"] if "adb_serial" in row.keys() else None,
                        "appVersion": row["app_version"], "status": row["status"], "heartbeatAt": row["last_heartbeat_at"],
                        "online": heartbeat_recent(row["last_heartbeat_at"], now), "currentTaskId": row["current_task_id"],
                        "recoveryTelemetry": capabilities.get("deepSeekRecoveryTelemetry") is True,
                        "recoveryEnabled": capabilities.get("deepSeekRecoveryEnabled"),
                        "stopSupported": capabilities.get("fleetStopSupported") is True,
                        "remoteControlSupported": capabilities.get("remoteDeviceControl") == 1,
                        "restartSupported": capabilities.get("remoteMapRestart") == 1,
                        "switchProblem": switch_problem(conn, row, pairs.get(row['id']), now),
                        "health": collector_health.sanitize(capabilities.get('health')),
                        "collectionMode": capabilities.get("collectionMode"),
                        "runRequested": capabilities.get("collectionRunning"),
                        "accessibilityConnected": capabilities.get("accessibilityConnected"),
                        "lastError": row["last_error"] if "last_error" in row.keys() else "",
                        "command": control.get("deviceCommand"),
                        "stopRequired": control["stopRequired"],
                        "stopAcknowledged": (control["deviceCommand"]["status"] == "APPLIED" if control.get("deviceStopRequired")
                            else generation > 0 and row["stopped_gen"] >= generation)})
    if devices_only:
        collector_health.enrich(conn, devices, now, devices_only=True)
        return {"checkedAt": now, "devices": devices}
    pending = sum(d["stopRequired"] and not d["stopAcknowledged"] for d in devices)
    daily, counts_today, attention = summarize_recovery(conn, now)
    first = conn.execute("SELECT MIN(received_at) FROM collector_recovery_event").fetchone()[0]
    clauses = ["e.received_at >= ?", "e.received_at <= ?"]
    values = [midnight(now) - (log_days - 1) * DAY_SECONDS, now]
    if outcome:
        clauses.append("e.outcome = ?")
        values.append(outcome)
    if device_id:
        clauses.append("e.device_id = ?")
        values.append(device_id)
    if before is not None:
        clauses.append("e.rowid < ?")
        values.append(before)
    rows = conn.execute(f"""
        SELECT e.rowid AS event_id, e.*, d.name AS device_name FROM collector_recovery_event e
        LEFT JOIN collector_device d ON d.id = e.device_id
        WHERE {' AND '.join(clauses)} ORDER BY e.rowid DESC LIMIT 21
    """, values).fetchall()
    events = [dict(row) for row in rows[:20]]
    stop_result = conn.execute("SELECT response FROM fleet_stop_request WHERE request_id = ?", (state["request_id"],)).fetchone()
    released_tasks = (json.loads(stop_result["response"])["releasedTaskCount"] if stop_result and stop_result["response"]
                      else sum(json.loads(state["released_tasks"]).values()))
    return {"checkedAt": now, "devices": devices, **collector_health.enrich(conn, devices, now),
            "fleet": {"generation": generation, "requestedAt": state["requested_at"], "requestId": state["request_id"],
                      "allowedDevices": sum(not d["stopRequired"] for d in devices),
                      "releaseComplete": bool(state["release_complete"]), "pending": pending,
                      "acknowledged": sum(d["stopRequired"] and d["stopAcknowledged"] for d in devices),
                      "releasedTasks": released_tasks,
                      "retryRequestId": state["request_id"] if not state["release_complete"] else None},
            "recovery": {"model": "deepseek-v4-flash", "since": first, "todayCalls": sum(counts_today.values()),
                         "todayOutcomes": dict(counts_today), "todayAttention": attention, "daily": daily,
                         "events": events,
                         "nextBefore": events[-1]["event_id"] if len(rows) > 20 else None}}
