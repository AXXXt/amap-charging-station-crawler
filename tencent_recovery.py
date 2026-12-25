"""Isolated Tencent recovery queue for committed formal AMap/Baidu results.

Never count a field retained in the station's latest row as a new observation.
The business key is the original task (one per station/round); at most one
outstanding lease per station and installation. All timestamps below are UTC.
"""
from contextlib import contextmanager
import os
import secrets
import sys
import time

import pymysql
from fastapi import HTTPException
from pydantic import BaseModel, Field
from typing import Literal, Optional

import collector_diagnostics as diagnostics
import cross_platform_monitor as cross
from daily_tariff_policy import complete_periods
from site_exploration_bridge import quote_identifier, unix_timestamp

SCOPES = {'AMAP_MIN240_647': 'AMAP', 'BAIDU_MIN240_499': 'BAIDU'}
TARIFF, PILES, BOTH = 1, 2, 3
LEASE_SECONDS = 300
TABLE = 'station_monitor_tencent_task'
DDL = f"""CREATE TABLE IF NOT EXISTS {TABLE} (
  origin_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  source_key CHAR(64) NOT NULL,
  platform VARCHAR(8) NOT NULL,
  reason VARCHAR(24) NOT NULL,
  missing TINYINT UNSIGNED NOT NULL,
  filled TINYINT UNSIGNED NOT NULL DEFAULT 0,
  remaining TINYINT UNSIGNED NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  device_id VARCHAR(64) NOT NULL DEFAULT '',
  lease_token VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
  expires_at BIGINT NOT NULL DEFAULT 0,
  attempts INT UNSIGNED NOT NULL DEFAULT 0,
  created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, checked_at BIGINT NOT NULL DEFAULT 0,
  outcome VARCHAR(32) NOT NULL DEFAULT '', matched_name VARCHAR(512) NOT NULL DEFAULT '',
  active_key CHAR(64) GENERATED ALWAYS AS (IF(status IN ('PENDING','RUNNING','WAIT_CROSS'),source_key,NULL)) STORED,
  active_device VARCHAR(64) GENERATED ALWAYS AS (IF(status='RUNNING',device_id,NULL)) STORED,
  UNIQUE KEY uq_active_station(active_key), UNIQUE KEY uq_active_device(active_device),
  KEY idx_dispatch(status,created_at,origin_id), KEY idx_updated(updated_at),
  KEY idx_source(source_key,origin_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci"""
# The initial cursor starts at the current round, not every historical failure.
CURSOR_DDL = """CREATE TABLE IF NOT EXISTS station_monitor_tencent_cursor (
  batch_id BIGINT UNSIGNED PRIMARY KEY, round_no INT UNSIGNED NOT NULL,
  first_round INT UNSIGNED NOT NULL, opened_at BIGINT NOT NULL,
  scanned_at BIGINT NOT NULL DEFAULT 0, closed TINYINT NOT NULL DEFAULT 0
) ENGINE=InnoDB"""


def configured():
    return len(os.getenv('TENCENT_COLLECTOR_TOKEN', '').strip()) >= 32


def authorize(header):
    if not configured():
        raise HTTPException(503, 'TENCENT_DISABLED')
    expected = 'Bearer ' + os.environ['TENCENT_COLLECTOR_TOKEN'].strip()
    if not secrets.compare_digest((header or '').encode(), expected.encode()):
        raise HTTPException(401, 'TENCENT_TOKEN_REQUIRED')


@contextmanager
def transaction(bridge):
    conn = bridge.mysql_connect()
    try:
        conn.begin()
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            yield conn, cur
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def initialize(bridge):
    with transaction(bridge) as (_, cur):
        cur.execute(DDL)
        cur.execute(CURSOR_DDL)


def reason(task):
    if task.get('cross_id'):
        task = {'result_summary': task['cross_summary'], 'last_error': task['cross_error'],
                'status': cross.STATUS_NAMES[task['cross_status']]}
    summary = diagnostics.obj(task.get('result_summary'))
    if any(str(message or '').upper().startswith('NO_MATCH') for message in
           (summary.get('skipReason'), summary.get('error'), task.get('last_error'))):
        return 'NO_MATCH'
    if task['status'] == 'FAILED' or summary.get('reportedError'):
        return 'FAILED'
    return 'GAP'


def observed(row):
    # Use the same definition as the monitor: current price alone is not a
    # tariff; an explicitly confirmed uniform price is. Zero idle is valid.
    flags = diagnostics.snapshot_flags(row)
    total = int(row.get('pile_total') or 0)
    idle, busy = int(row.get('pile_idle') or 0), int(row.get('pile_busy') or 0)
    if total <= 0 or idle < 0 or busy < 0 or idle + busy != total or row.get('pile_unknown'):
        flags &= ~PILES
    return flags


FIELDS = """h.current_price,h.price_json,h.pile_total,h.pile_idle,h.pile_busy,h.pile_unknown,
  JSON_LENGTH(h.pile_json) AS pile_items,JSON_EXTRACT(h.pile_json,'$[*].status') AS pile_statuses"""


def expire(cur, now):
    cur.execute(f"""UPDATE {TABLE} SET status='PENDING',device_id='',lease_token='',expires_at=0,
                    updated_at=%s WHERE status='RUNNING' AND expires_at<=%s""", (now, now))


def scan(bridge, now):
    """Run after the primary upload and terminal task transaction are visible.

    Use an independent worker, not a new failure mode for the original queue.
    A persisted round cursor catches rollovers and service restarts. Multiple
    API workers serialize the scan, without locking the source tasks.
    """
    history = quote_identifier(bridge.dynamic_history_table, 'history')
    with transaction(bridge) as (_, cur):
        cur.execute("SELECT GET_LOCK(CONCAT('txscan:',LEFT(SHA2(DATABASE(),256),32)),0) AS acquired")
        if not cur.fetchone()['acquired']:
            return  # connection close releases the session lock after commit
        expire(cur, now)
        cross.expire(cur, now)
        cur.execute("""SELECT id,current_round,scope_key,status FROM station_monitor_batch
                    WHERE scope_key IN (%s,%s) AND (status='ACTIVE' OR (status='DRAINED' AND id NOT IN
                    (SELECT batch_id FROM station_monitor_tencent_cursor)) OR id IN
                    (SELECT batch_id FROM station_monitor_tencent_cursor WHERE closed=0))""", tuple(SCOPES))
        for batch in cur.fetchall():
            batch_id, current = batch['id'], batch['current_round']
            cur.execute('SELECT * FROM station_monitor_tencent_cursor WHERE batch_id=%s', (batch_id,))
            marker = cur.fetchone()
            if marker and now - marker['scanned_at'] < 15:
                continue
            if marker:
                start, first, opened = marker['round_no'], marker['first_round'], marker['opened_at']
            else:
                # Also catch supplements still in flight from an earlier round
                # at activation. Do not import unrelated historical failures.
                cur.execute("""SELECT MIN(r.round_no) AS oldest FROM station_monitor_round r
                    JOIN station_monitor_supplement_task x ON x.origin_round_id=r.id
                    WHERE r.batch_id=%s AND x.status IN (0,1,2)""", (batch_id,))
                start = min(cur.fetchone()['oldest'] or current, current)
                first, opened = current, now
            # Pre-upgrade, unclaimed AMap/Baidu handoffs cannot jump the new
            # queue. Keep their IDs for reuse if Tencent still leaves a gap.
            cur.execute("""UPDATE station_monitor_supplement_task SET status=4,reason='MOVED_TO_TENCENT',
                        finished_at=%s,updated_at=%s WHERE origin_batch_id=%s AND status=0 AND attempt=0
                        AND reason NOT IN ('TX_GAP_1','TX_GAP_2','TX_GAP_3')""", (now, now, batch_id))
            cur.execute(f"""SELECT t.id,t.round_no,t.local_task_id,t.source_key,t.status,t.result_summary,t.last_error,
                    IF(x.reason='MOVED_TO_TENCENT',NULL,x.local_task_id) AS cross_id,x.status AS cross_status,x.result_summary AS cross_summary,
                    x.last_error AS cross_error
                FROM station_monitor_round r JOIN station_monitor_task t ON t.round_id=r.id AND t.batch_id=r.batch_id
                LEFT JOIN station_monitor_supplement_task x ON x.origin_task_id=t.local_task_id
                LEFT JOIN {TABLE} q ON q.origin_id=t.id
                WHERE r.batch_id=%s AND r.round_no BETWEEN %s AND %s AND t.status IN ('COMPLETED','FAILED')
                  AND (r.round_no>=%s OR x.status IN (0,1,2) OR x.finished_at>=%s)
                  AND q.origin_id IS NULL AND NOT EXISTS (
                      SELECT 1 FROM {TABLE} newer WHERE newer.source_key=t.source_key AND newer.origin_id>t.id
                  ) ORDER BY t.id""", (batch_id, start, current, first, opened))
            tasks, owners = [], {}
            deferred = None
            for task in cur.fetchall():
                # A pre-upgrade handoff may still be leased. Wait for its receipt.
                if task['cross_id'] and task['cross_status'] not in (cross.COMPLETED, cross.FAILED):
                    deferred = min(deferred or current, task['round_no'])
                    continue
                task['flags'] = 0
                tasks.append(task)
                for key in (task['local_task_id'], task['cross_id']):
                    if key:
                        owners[(key, task['source_key'])] = task
            # The two task IDs have independent snapshots, even on failure.
            # Batch lookups by idx_dynamic_task rather than multiplying joins.
            ids = [key[0] for key in owners]
            for offset in range(0, len(ids), 500):
                cur.execute(f"""SELECT h.task_id,h.source_key,{FIELDS} FROM {history} h
                                WHERE h.task_id IN %s""", (tuple(ids[offset:offset+500]),))
                for receipt in cur.fetchall():
                    owner = owners.get((receipt['task_id'], receipt['source_key']))
                    if owner:
                        owner['flags'] |= observed(receipt)
            for task in tasks:
                missing = BOTH & ~task['flags']
                if not missing:
                    continue
                why = reason(task)
                cur.execute(f"""SELECT origin_id,status FROM {TABLE} WHERE active_key=%s FOR UPDATE""", (task['source_key'],))
                active = cur.fetchone()
                if active:
                    if active['origin_id'] >= task['id']:
                        continue
                    if active['status'] == 'RUNNING':
                        deferred = min(deferred or current, task['round_no'])
                        continue
                    cur.execute(f"UPDATE {TABLE} SET status='SUPERSEDED',updated_at=%s WHERE origin_id=%s", (now, active['origin_id']))
                cur.execute(f"""INSERT INTO {TABLE}(origin_id,source_key,platform,reason,missing,remaining,created_at,updated_at)
                            VALUES(%s,%s,%s,%s,%s,%s,%s,%s)""",
                            (task['id'], task['source_key'], 'BAIDU', why, missing, missing, now, now))
            cur.execute("""INSERT INTO station_monitor_tencent_cursor(batch_id,round_no,first_round,opened_at,scanned_at,closed)
                        VALUES(%s,%s,%s,%s,%s,%s)
                        ON DUPLICATE KEY UPDATE round_no=VALUES(round_no),scanned_at=VALUES(scanned_at),closed=VALUES(closed)""",
                        (batch_id, deferred or current, first, opened, now, int(not deferred and batch['status'] != 'ACTIVE')))
        # A new complete primary or a late cross-platform observation can close
        # an older gap. Re-evaluate pending work even when no phone is running.
        cur.execute(f"""SELECT q.origin_id FROM {TABLE} q WHERE q.status IN ('PENDING','WAIT_CROSS') AND q.checked_at<=%s
                        ORDER BY q.checked_at,q.origin_id LIMIT 100""", (now - 30,))
        for candidate in cur.fetchall():
            row = locked(cur, candidate['origin_id'])
            if row and row['status'] in ('PENDING', 'WAIT_CROSS'):
                refresh_gap(cur, bridge, row, now)
                cur.execute(f'UPDATE {TABLE} SET checked_at=%s WHERE origin_id=%s', (now, row['origin_id']))


def worker(bridge):
    ready = False
    while True:
        try:
            if not ready:
                initialize(bridge)
                ready = True
            scan(bridge, int(time.time()))
        except Exception as exc:
            print(f'Tencent queue unavailable: {type(exc).__name__} {str(exc)[:200]}', file=sys.stderr)
        time.sleep(20)


def locked(cur, origin):
    cur.execute(f'SELECT * FROM {TABLE} WHERE origin_id=%s FOR UPDATE', (origin,))
    return cur.fetchone()


def refresh_gap(cur, bridge, row, now):
    """Recheck committed primary and cross-end data at claim AND result time."""
    cur.execute('SELECT * FROM station_monitor_task WHERE id=%s AND source_key=%s', (row['origin_id'], row['source_key']))
    task = cur.fetchone()
    if not task or task['status'] not in ('COMPLETED', 'FAILED'):
        row['status'] = 'SUPERSEDED'
        cur.execute(f"UPDATE {TABLE} SET status='SUPERSEDED',updated_at=%s WHERE origin_id=%s", (now, row['origin_id']))
        return None
    history = quote_identifier(bridge.dynamic_history_table, 'history')
    # The two formal batches have independent round numbers. Include the
    # other platform's overlapping current round even if its task was created
    # first. A previous round of the same batch can never fill today's gap.
    cur.execute("""SELECT t.local_task_id,x.local_task_id AS supplement,x.status AS cross_status FROM station_monitor_task t
        JOIN station_monitor_batch b ON b.id=t.batch_id
        LEFT JOIN station_monitor_supplement_task x ON x.origin_task_id=t.local_task_id
        WHERE t.source_key=%s AND b.scope_key IN (%s,%s) AND
        (t.id>=%s OR (b.id<>%s AND b.status='ACTIVE' AND t.round_no=b.current_round
                      AND COALESCE(t.finished_at,t.created_at)>=%s))""",
        (row['source_key'], *SCOPES, row['origin_id'],
         task['batch_id'], task['created_at']))
    ids = {task['local_task_id']}
    for pair in cur.fetchall():
        ids.add(pair['local_task_id'])
        if pair['supplement']:
            if pair['cross_status'] not in (cross.COMPLETED, cross.FAILED):
                # A newer/overlapping formal task may have just started its
                # cross-end attempt. Revoke any older Tencent lease, without
                # recording a false success. The scanner will revisit this row.
                if row['status'] != 'WAIT_CROSS':
                    cur.execute(f"""UPDATE {TABLE} SET status='WAIT_CROSS',device_id='',lease_token='',
                                expires_at=0,updated_at=%s WHERE origin_id=%s""", (now, row['origin_id']))
                    row['status'] = 'WAIT_CROSS'
                return None
            ids.add(pair['supplement'])
    # Use idx_dynamic_task, not a scan of a station's entire snapshot history.
    cur.execute(f"""SELECT {FIELDS} FROM {history} h WHERE h.source_key=%s AND h.task_id IN %s""",
                (row['source_key'], tuple(ids)))
    remaining = row['missing']
    for receipt in cur.fetchall():
        remaining &= ~observed(receipt)
    status = 'PENDING' if row['status'] == 'WAIT_CROSS' else row['status']
    if not remaining:
        status = 'COVERED'
    if status != row['status'] or remaining != row['remaining']:
        cur.execute(f"UPDATE {TABLE} SET remaining=%s,status=%s,updated_at=%s WHERE origin_id=%s",
                    (remaining, status, now, row['origin_id']))
    row.update(status=status, remaining=remaining)
    return task if remaining else None


class Request(BaseModel):
    deviceId: str = Field(pattern=r'^tx-[a-f0-9]{32}$')
    generation: Optional[int] = Field(default=None, ge=0)
    taskId: Optional[int] = Field(default=None, gt=0)
    leaseToken: str = Field(default='', max_length=64)
    outcome: Literal['OK', 'PARTIAL', 'SKIP_GENERIC', 'NO_MATCH', 'RETRY_EXHAUSTED', 'ERROR'] = 'ERROR'
    matchedName: str = Field(default='', max_length=512)
    capturedAt: int = Field(default=0, ge=0)
    prices: dict = Field(default_factory=dict, max_length=6)
    guns: list[dict] = Field(default_factory=list, max_length=2000)
    gunTotal: int = Field(default=0, ge=0, le=2000)


def tariff_fields(prices, captured):
    groups = {}
    for kind, rows in prices.items():
        if kind not in ('快充价格', '超充价格', '慢充价格', '未分类') or not isinstance(rows, list) or not 1 <= len(rows) <= 96:
            continue
        if not all(isinstance(r, dict) for r in rows):
            continue
        periods = [{'time': f"{r.get('start')}-{r.get('end')}", 'totalPrice': str(r.get('price', '')),
                    'elecFee': str(r.get('electricity', '')), 'serviceFee': str(r.get('service', ''))} for r in rows]
        if complete_periods(periods):
            groups[kind] = periods
    if not groups:
        return {}
    fast = groups.get('快充价格') or groups.get('超充价格') or groups.get('未分类') or []
    return {'fastPrices': fast, 'slowPrices': groups.get('慢充价格', []), 'tencentPriceGroups': groups,
            'priceSchedulePlatform': 'TENCENT', 'priceScheduleCapturedAt': captured * 1000,
            'priceScheduleMode': 'COLLECTED', 'priceTrendTitle': '分时段价格参考'}


def pile_fields(guns, total):
    if not guns or len(guns) != total:
        return {}
    counts, piles, ids = {}, [], set()
    for gun in guns:
        ident = str(gun.get('display_id') or gun.get('id') or '').strip()
        state, kind = gun.get('status'), gun.get('type')
        if not ident or len(ident) > 128 or ident in ids or kind not in ('超充', '快充', '慢充'):
            return {}
        if state not in ('空闲', '占用未充电', '充电中', '充电', '占用', '占用充电中', '故障', '离线', '不可用', '维护中', '预约中', '已预约', '使用中', '停用'):
            return {}
        ids.add(ident)
        prefix = {'快充': 'fast', '超充': 'super', '慢充': 'slow'}[kind]
        counts[prefix+'Total'] = counts.get(prefix+'Total', 0) + 1
        counts[prefix+'Available'] = counts.get(prefix+'Available', 0) + int(state == '空闲')
        # Preserve printed/truncated IDs as display text, never invent a gun ID.
        piles.append({'name': ident, 'chargingType': kind, 'status': '空闲' if state == '空闲' else '占用',
                      'tencentStatus': state, 'idTruncated': bool(gun.get('id_truncated'))})
    return {**{k: str(v) for k, v in counts.items()}, 'chargingPiles': piles,
            'chargingPileTotal': total, 'chargingPileCount': total, 'pileStatusSource': 'TENCENT_DETAIL'}


def validated_result(req, remaining, now):
    if req.outcome not in ('OK', 'PARTIAL') or not req.matchedName.strip():
        return {}, 0
    captured = unix_timestamp(req.capturedAt)
    if not captured or captured > now + 60 or captured < now - 3600:
        raise HTTPException(422, 'INVALID_OBSERVATION_TIME')
    price = tariff_fields(req.prices, captured) if remaining & TARIFF else {}
    piles = pile_fields(req.guns, req.gunTotal) if remaining & PILES else {}
    return {**price, **piles}, (TARIFF if price else 0) | (PILES if piles else 0)


def claim(bridge, req, now):
    with transaction(bridge) as (_, cur):
        expire(cur, now)
        cur.execute(f'SELECT * FROM {TABLE} WHERE active_device=%s FOR UPDATE', (req.deviceId,))
        row = cur.fetchone()
        while True:
            if not row:
                cur.execute(f"""SELECT * FROM {TABLE} WHERE status='PENDING' ORDER BY created_at,origin_id
                                LIMIT 1 FOR UPDATE SKIP LOCKED""")
                row = cur.fetchone()
            if not row:
                return {'task': None}
            task = refresh_gap(cur, bridge, row, now)
            if task:
                break
            row = None
        token = row['lease_token'] or secrets.token_urlsafe(32)
        cur.execute(f"""UPDATE {TABLE} SET status='RUNNING',device_id=%s,lease_token=%s,expires_at=%s,
                    attempts=attempts+%s,updated_at=%s WHERE origin_id=%s""",
                    (req.deviceId, token, now+LEASE_SECONDS, int(row['status'] == 'PENDING'), now, row['origin_id']))
        station = {k: task[k] for k in ('station_name', 'station_address', 'city', 'district')}
        return {'task': {'id': row['origin_id'], 'leaseToken': token, 'station': station,
                         'platform': row['platform'], 'missing': row['remaining']}}


def action(bridge, req, op, now):
    with transaction(bridge) as (conn, cur):
        row = locked(cur, req.taskId)
        if not row or row['device_id'] != req.deviceId or not req.leaseToken or not secrets.compare_digest(
                row['lease_token'].encode(), req.leaseToken.encode()):
            raise HTTPException(409, 'STALE_LEASE')
        if op == 'result' and row['status'] in ('COMPLETE', 'PARTIAL', 'FAILED', 'COVERED'):
            return {'status': row['status'], 'filled': row['filled'], 'remaining': row['remaining']}
        if row['status'] != 'RUNNING' or row['expires_at'] <= now:
            raise HTTPException(409, 'STALE_LEASE')
        if op == 'release':
            cur.execute(f"""UPDATE {TABLE} SET status='PENDING',device_id='',lease_token='',expires_at=0,updated_at=%s
                            WHERE origin_id=%s""", (now, req.taskId))
            return {'status': 'PENDING'}
        if op == 'renew':
            cur.execute(f'UPDATE {TABLE} SET expires_at=%s,updated_at=%s WHERE origin_id=%s',
                        (now+LEASE_SECONDS, now, req.taskId))
            return {'status': 'RUNNING'}
        # Lock in the same order as the station writer. Re-read the gap after
        # acquiring the row, so a concurrent AMap/Baidu upload wins.
        table = quote_identifier(bridge.result_table, 'result')
        cur.execute(f'SELECT captured_at FROM {table} WHERE source_key=%s FOR UPDATE', (row['source_key'],))
        latest = cur.fetchone()
        task = refresh_gap(cur, bridge, row, now)
        if not task:
            return {'status': row['status'], 'filled': 0, 'remaining': row['remaining']}
        payload, filled = validated_result(req, row['remaining'], now)
        captured = unix_timestamp(req.capturedAt)
        if filled:
            # Only materialize requested, validated fields; no UI dumps, no
            # station identity supplied by the client, no artificial fresh data.
            recovery = {'id': 'TX-' + str(req.taskId), 'type': 'HENAN_POI_DETAIL', 'keyword': task['station_name'],
                        'source_station_id': task['amap_poi_id'], 'search_region': task['station_address'],
                        'province': '河南省', 'city': task['city'], 'district': task['district'],
                        'source_payload': {'latitude': task['latitude'], 'longitude': task['longitude']}}
            payload.update(stationName=task['station_name'], tencentMatchedName=req.matchedName,
                           recoveryOrigin=task['local_task_id'], recoveryFields=filled, recoveredAt=captured)
            latest_at = unix_timestamp(latest['captured_at']) if latest else 0
            bridge.upsert_result(recovery, recovery['id'], task['amap_poi_id'], req.deviceId, payload,
                                 captured, now, connection=conn, recovery_key=task['source_key'],
                                 latest_at=latest_at)
        remaining = row['remaining'] & ~filled
        status = 'COMPLETE' if filled and not remaining else 'PARTIAL' if filled else 'FAILED'
        cur.execute(f"""UPDATE {TABLE} SET status=%s,filled=%s,remaining=%s,outcome=%s,matched_name=%s,
                    expires_at=0,updated_at=%s WHERE origin_id=%s""",
                    (status, filled, remaining, req.outcome, req.matchedName, now, req.taskId))
        if remaining:
            cross.enqueue(cur, task, f'TX_GAP_{remaining}', now, after_tencent=True)
        return {'status': status, 'filled': filled, 'remaining': remaining}


def release_all(bridge, now):
    with transaction(bridge) as (_, cur):
        cur.execute(f"""UPDATE {TABLE} SET status='PENDING',device_id='',lease_token='',expires_at=0,
                        updated_at=%s WHERE status='RUNNING'""", (now,))
        return cur.rowcount


def report(bridge, now, status='', page=1):
    midnight = (now + 28800) // 86400 * 86400 - 28800
    size = 12
    scope = "(q.status IN ('PENDING','RUNNING') OR q.updated_at >= %s) AND q.status NOT IN ('SUPERSEDED','WAIT_CROSS')"
    with transaction(bridge) as (_, cur):
        cur.execute('SELECT MAX(scanned_at) AS last_scan FROM station_monitor_tencent_cursor')
        scanned = cur.fetchone()['last_scan']
        cur.execute(f'SELECT q.status,COUNT(*) AS n FROM {TABLE} q WHERE {scope} GROUP BY q.status', (midnight,))
        counts = {r['status']: r['n'] for r in cur.fetchall()}
        total = counts.get(status, 0) if status else sum(counts.values())
        pages = max(1, (total + size - 1) // size)
        page = min(page, pages)
        cur.execute(f"""SELECT q.origin_id AS id,t.station_name AS name,t.batch_id AS batch,t.round_no AS roundNo,
                q.platform,q.status,q.reason,q.missing,q.remaining,q.filled,q.device_id AS device,
                q.matched_name AS matchedName,q.outcome,q.updated_at AS updatedAt,
                IF(x.reason='MOVED_TO_TENCENT',NULL,x.target_scope_key) AS crossScope,x.status AS crossStatus,
                x.reason IN ('TX_GAP_1','TX_GAP_2','TX_GAP_3') AS afterTencent
                FROM {TABLE} q JOIN station_monitor_task t ON t.id=q.origin_id
                LEFT JOIN station_monitor_supplement_task x ON x.origin_task_id=t.local_task_id WHERE {scope}
                AND (%s='' OR q.status=%s) ORDER BY q.updated_at DESC,q.origin_id DESC LIMIT %s OFFSET %s""",
                    (midnight, status, status, size, (page-1)*size))
        rows = cur.fetchall()
        for row in rows:
            row['crossPlatform'] = SCOPES.get(row.pop('crossScope'))
        return {'counts': counts, 'rows': rows, 'total': total, 'page': page, 'pages': pages,
                'scannedAt': scanned, 'now': now}
