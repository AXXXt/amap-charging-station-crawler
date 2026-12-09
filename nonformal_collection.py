"""One-pass collection outside the fixed heavy-truck task rosters.

Identity exclusion uses reviewed aliases and original map IDs; names and nearby
POIs are never treated as proof that two stations are the same.
"""
from __future__ import annotations
import json
import math
import re
import pymysql
import priority_station_scopes

BAIDU_SCOPE = "BAIDU_NONFORMAL"
AMAP_SCOPE = "AMAP_NONFORMAL"
MODES = {"MONITOR_BAIDU_NONFORMAL": BAIDU_SCOPE, "MONITOR_AMAP_NONFORMAL": AMAP_SCOPE}
CAPABILITY = "nonformalPileDetails"
UNIFORM = re.compile(r"(?:全时段|全天|各时段|所有时段|任意时段|不分时段)?(?:(?:价格|电价)(?:均|都|完全)?(?:一致|统一|相同)|统一(?:电价|价格|价))")


def capable(device):
    raw = dict(device).get("capabilities") or {}
    try:
        value = json.loads(raw) if isinstance(raw, str) else raw
        return isinstance(value, dict) and value.get(CAPABILITY) == 1
    except (TypeError, ValueError):
        return False


def select_candidates(rows, aliases, formal):
    parent = {}
    def find(key):
        parent.setdefault(key, key)
        if parent[key] != key:
            parent[key] = find(parent[key])
        return parent[key]
    def join(left, right):
        if left and right:
            parent[find(left)] = find(right)
    for alias in aliases:
        if int(alias.get("status") or 0) == 1:
            join(alias["source_key"], alias["canonical_source_key"])
    by_id = {}
    for row in rows:
        key, poi = row["source_key"], str(row.get("source_station_id") or "").strip()
        if poi:
            join(key, by_id.setdefault(poi, key))
    excluded_keys = {find(item["source_key"]) for item in formal if item.get("source_key")}
    excluded_ids = {str(item.get("source_station_id") or item.get("amap_poi_id") or "").strip()
                    for item in formal} - {""}
    groups = {}
    for row in rows:
        key = find(row["source_key"])
        if key in excluded_keys or str(row.get("source_station_id") or "") in excluded_ids:
            continue
        name = str(row.get("matched_station_name") or row.get("requested_name") or "").strip()
        if not name or name.casefold() in {"test", "测试", "测试站", "测试站点"}:
            continue
        previous = groups.get(key)
        # Prefer the explicitly reviewed canonical row, otherwise the latest record.
        score = (row["source_key"] == key, int(row.get("received_at") or 0), int(row.get("id") or 0))
        if previous is None or score > previous[0]:
            groups[key] = (score, row, name)
    result = []
    for _, row, name in groups.values():
        result.append({
            "source_key": row["source_key"], "source_station_id": row.get("source_station_id") or "",
            "matched_station_name": name, "city": row.get("city") or "", "district": row.get("district") or "",
            "station_address": row.get("collected_address") or row.get("source_address") or "",
            "latitude": row.get("source_latitude"), "longitude": row.get("source_longitude"),
        })
    return sorted(result, key=lambda row: (row["city"], row["district"], row["source_key"]))


def candidate_rows(conn):
    formal = [item for scope in priority_station_scopes.load_scopes().values() for item in scope["stations"]]
    with conn.cursor() as cursor:
        cursor.execute("SELECT id,source_key,source_station_id,requested_name,matched_station_name,city,district,"
                       "source_address,collected_address,source_latitude,source_longitude,received_at "
                       "FROM site_exploration_charging_station_result WHERE source_key<>''")
        rows = cursor.fetchall()
        try:
            cursor.execute("SELECT source_key,canonical_source_key,status FROM station_monitor_station_alias WHERE status=1")
            aliases = cursor.fetchall()
        except pymysql.err.ProgrammingError as error:
            if error.args[0] != 1146:
                raise
            aliases = []
        keys = tuple(priority_station_scopes.EXPECTED_SCOPES)
        cursor.execute("SELECT s.source_key,s.amap_poi_id FROM station_monitor_batch_station s "
                       "JOIN station_monitor_batch b ON b.id=s.batch_id "
                       "WHERE b.scope_key IN (%s,%s) AND b.status IN ('ACTIVE','PAUSED')", keys)
        formal.extend(cursor.fetchall())
    return select_candidates(rows, aliases, formal)


def has_timed_tariff(price):
    for field in ("fastPrices", "slowPrices"):
        for period in price.get(field) or []:
            if not isinstance(period, dict):
                continue
            match = re.fullmatch(r"(\d{1,2}):(\d{2})\s*[-–—~～至]\s*(\d{1,2}):(\d{2})",
                                 str(period.get("time") or "").replace("：", ":").strip())
            if not match:
                continue
            a, b, c, d = map(int, match.groups())
            try:
                value = float(period.get("totalPrice"))
            except (ValueError, TypeError, OverflowError):
                continue
            if (0 <= a < 24 and 0 <= b < 60 and 0 <= c <= 24 and 0 <= d < 60
                    and (c < 24 or d == 0) and a * 60 + b != c * 60 + d
                    and math.isfinite(value) and value >= 0):
                return True
    return False


def has_explicit_uniform_tariff(price):
    # Keep the monitor's strict confirmation vocabulary without importing its
    # diagnostics module, which depends on the bridge and would form a cycle.
    if price.get("uniformPriceConfirmed") is not True and not UNIFORM.fullmatch(str(price.get("priceTrendTitle") or "").strip()):
        return False
    text = str(price.get("currentPrice") if price.get("currentPrice") is not None else "").strip().lstrip("¥￥").strip()
    text = re.sub(r"\s*(?:元\s*)?[/／]\s*(?:度|kwh)$", "", text, flags=re.I).removesuffix("元").strip()
    try:
        value = float(text)
    except (TypeError, ValueError, OverflowError):
        return False
    return math.isfinite(value) and value >= 0


def valid_snapshot(snapshot):
    def obj(value, default):
        try:
            return json.loads(value) if isinstance(value, str) else value or default
        except (ValueError, TypeError):
            return default
    price = obj(snapshot.get("price_json"), {})
    piles = obj(snapshot.get("pile_json"), [])
    if not isinstance(price, dict) or not isinstance(piles, list):
        return False
    if price.get("priceScheduleMode") == "REUSED" or not (has_timed_tariff(price) or has_explicit_uniform_tariff(price)):
        return False
    return complete_piles(price, piles)


def complete_piles(proof, piles):
    """Accept a fresh, fully enumerated list, never a summary or loading sheet."""
    if not isinstance(piles, list) or proof.get("pileDetailsEntered") is not True or proof.get("pileDetailsComplete") is not True:
        return False
    try:
        expected = int(proof.get("pileDetailsExpectedTotal") or 0)
    except (TypeError, ValueError, OverflowError):
        return False
    if expected <= 0 or len(piles) != expected:
        return False
    known = {"空闲", "充电中", "使用中", "占用", "已占用", "占用中", "已满", "故障", "离线", "维护中", "预约", "不可用"}
    ids = set()
    for pile in piles:
        if not isinstance(pile, dict):
            return False
        identity = (str(pile.get("deviceId") or "").strip(), str(pile.get("chargingType") or ""),
                    str(pile.get("ratedPower") or ""))
        if not identity[0] or identity in ids or str(pile.get("status") or "").strip() not in known:
            return False
        ids.add(identity)
    return True
