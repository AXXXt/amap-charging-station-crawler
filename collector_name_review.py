"""Confirmed three-day name checks, serialized across API workers by a MySQL session lock."""
import time

import pymysql

import collector_map_names as maps
from collector_monitor import DAY_SECONDS, SCOPES, midnight, name_review_version
from priority_station_scopes import NAME_REVIEW_TABLE as TABLE, fixed_count
from site_exploration_bridge import quote_identifier

LOCK = 'collector_monitor_station_name_review_v1'
DDL = f"""CREATE TABLE IF NOT EXISTS {TABLE} (
    job_id CHAR(32) NOT NULL, source_key CHAR(64) NOT NULL, batch_id BIGINT UNSIGNED NOT NULL,
    platform VARCHAR(8) NOT NULL, old_name VARCHAR(512) NOT NULL, map_name VARCHAR(512) NOT NULL DEFAULT '',
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING', reason VARCHAR(128) NOT NULL DEFAULT '',
    created_ms BIGINT UNSIGNED NOT NULL, checked_at BIGINT UNSIGNED NULL,
    PRIMARY KEY(job_id,source_key), KEY ix_name_review_latest(created_ms,job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"""


class ReviewConflict(Exception):
    pass


def missing_keys(platform_counts):
    return [p for p, count in platform_counts.items() if count and not maps.configured(p)]


def submitted(cur, job):
    try:
        cur.execute(f'SELECT 1 FROM {TABLE} WHERE job_id=%s LIMIT 1', (job,))
        return cur.fetchone() is not None
    except pymysql.ProgrammingError as exc:
        if exc.args[0] == 1146:
            return None
        raise


def eligible_list(cursor, table):
    cursor.execute('SELECT UNIX_TIMESTAMP() AS cutoff')
    cutoff = int(cursor.fetchone()['cutoff'])
    day = midnight(cutoff)
    cursor.execute("SELECT id,scope_key,station_count FROM station_monitor_batch WHERE status='ACTIVE' AND scope_key IN (%s,%s)", tuple(SCOPES))
    batches = {platform: [] for platform in SCOPES.values()}
    active = cursor.fetchall()
    for row in active:
        batches[SCOPES[row['scope_key']]].append(row['id'])
    unified = len(active) == 1 and batches['BAIDU'] and active[0]['station_count'] == fixed_count()
    if not unified and any(len(ids) != 1 for ids in batches.values()):
        raise ReviewConflict('MONITOR_STATION_LIST_UNAVAILABLE')
    batch_ids = tuple(row['id'] for row in active)
    cursor.execute(f"""SELECT s.source_key,s.station_name,s.batch_id,b.scope_key
        FROM station_monitor_batch_station s JOIN station_monitor_batch b ON b.id=s.batch_id
        WHERE s.batch_id IN %s AND NOT EXISTS (
           SELECT 1 FROM station_monitor_batch_station other
           WHERE other.batch_id IN %s AND other.source_key=s.source_key AND other.batch_id<>s.batch_id
        ) AND NOT EXISTS (SELECT 1 FROM {table} h WHERE h.source_key=s.source_key AND COALESCE(h.task_id,'') NOT LIKE 'HF-%%'
                          AND h.received_at >= %s AND h.received_at <= %s)
        ORDER BY s.batch_id,s.sequence_no""", (batch_ids, batch_ids, day - 2 * DAY_SECONDS, cutoff))
    rows = [{'sourceKey': r['source_key'], 'name': r['station_name'] or '未登记站名', 'oldName': r['station_name'],
             'platform': SCOPES[r['scope_key']], 'batchId': r['batch_id']} for r in cursor.fetchall()]
    return rows, name_review_version({'dayStart':day, 'batches':batches}, rows)


def submit(connect, history_table, version, job, background, invalidate):
    table = quote_identifier(history_table, 'dynamic history table')
    conn = connect()
    handed_off = False
    try:
        with conn.cursor() as cur:
            cur.execute('SELECT GET_LOCK(%s,0) AS acquired',(LOCK,))
            acquired = cur.fetchone()['acquired'] == 1
            existing = submitted(cur, job)
            if existing:
                return {'jobId': job}
            if not acquired:
                raise ReviewConflict('NAME_REVIEW_BUSY')
            rows, live_version = eligible_list(cur, table)
            if live_version != version or not rows:
                raise ReviewConflict('NAME_REVIEW_LIST_CHANGED')
            missing = sorted({r['platform'] for r in rows if not maps.configured(r['platform'])})
            if missing:
                raise ReviewConflict('NAME_REVIEW_KEY_MISSING_' + '_'.join(missing))
            if existing is None:
                cur.execute(DDL)
            # A lost session releases the global lock. The next confirmation seals its unfinished items.
            cur.execute(f"UPDATE {TABLE} SET status='SKIPPED',reason='上次核对中断',checked_at=UNIX_TIMESTAMP() WHERE status='PENDING'")
            created = time.time_ns() // 1_000_000
            cur.executemany(f'''INSERT INTO {TABLE} (job_id,source_key,batch_id,platform,old_name,created_ms)
                                VALUES(%s,%s,%s,%s,%s,%s)''',
                            [(job,r['sourceKey'],r['batchId'],r['platform'],r['oldName'],created) for r in rows])
        conn.commit()
        # No simultaneous use of this connection. Its advisory lock belongs to the server session.
        background.add_task(run, conn, table, job, rows, invalidate)
        handed_off = True
        return {'jobId':job}
    finally:
        if not handed_off:
            conn.close()


def still_missing(table):
    # Use the database clock and Shanghai midnight again at write time, including the current second.
    return f"""NOT EXISTS (SELECT 1 FROM {table} h WHERE h.source_key=s.source_key AND COALESCE(h.task_id,'') NOT LIKE 'HF-%%'
        AND h.received_at BETWEEN UNIX_TIMESTAMP()-MOD(UNIX_TIMESTAMP()+28800,86400)-172800 AND UNIX_TIMESTAMP())"""


def check_one(conn, table, job, item):
    batch, source, old = item['batchId'], item['sourceKey'], item['oldName']
    scope = next(s for s,p in SCOPES.items() if p == item['platform'])
    guard = f"""s.batch_id=%s AND s.source_key=%s AND BINARY s.station_name=BINARY %s
                AND b.scope_key=%s AND b.status='ACTIVE' AND {still_missing(table)}
                AND NOT EXISTS (SELECT 1 FROM station_monitor_batch bx
                                WHERE bx.status='ACTIVE' AND bx.scope_key=b.scope_key AND bx.id<>b.id)
                AND NOT EXISTS (SELECT 1 FROM station_monitor_batch_station sx JOIN station_monitor_batch bx ON bx.id=sx.batch_id
                                WHERE bx.status='ACTIVE' AND bx.scope_key IN (%s,%s) AND bx.id<>b.id AND sx.source_key=s.source_key)"""
    args = (batch,source,old,scope,*SCOPES)
    select = f'SELECT s.* FROM station_monitor_batch_station s JOIN station_monitor_batch b ON b.id=s.batch_id WHERE {guard}'
    with conn.cursor() as cur:
        cur.execute(select,args)
        station = cur.fetchone()
    conn.rollback()  # Network I/O never holds a row lock or an open transaction.
    skipped = ('SKIPPED', '', '已有新入库、名单归属或站点资料已变化')
    if station:
        try:
            status, name, reason = maps.resolve(station,item['platform'])
        except maps.MapFailure as exc:
            status, name, reason = 'ERROR', '', str(exc)
    else:
        status, name, reason = skipped
    with conn.cursor() as cur:
        if station:
            # Round creation also locks the batch before copying roster names into new task rows.
            cur.execute('SELECT id FROM station_monitor_batch WHERE id=%s FOR UPDATE',(batch,))
            cur.fetchone()
            cur.execute(select + ' FOR UPDATE',args)
            if cur.fetchone() != station:
                status, name, reason = skipped
            elif status == 'CHANGED':
                cur.execute('UPDATE station_monitor_batch_station SET station_name=%s WHERE batch_id=%s AND source_key=%s',
                            (name,batch,source))
                cur.execute("""UPDATE station_monitor_task t JOIN station_monitor_batch b ON b.id=t.batch_id
                    SET t.station_name=%s, t.updated_at=UTC_TIMESTAMP() WHERE t.batch_id=%s AND t.round_no=b.current_round AND t.source_key=%s
                    AND t.status='PENDING' AND BINARY t.station_name=BINARY %s""",(name,batch,source,old))
        cur.execute(f'''UPDATE {TABLE} SET status=%s,map_name=%s,reason=%s,checked_at=UNIX_TIMESTAMP()
                        WHERE job_id=%s AND source_key=%s''',(status,name,reason,job,source))
    conn.commit()  # Name, pending task and audit result commit together.
    return status


def run(conn, table, job, rows, invalidate):
    try:
        for item in rows:
            try:
                if check_one(conn,table,job,item) == 'CHANGED':
                    invalidate()
            except Exception:
                conn.rollback()
                with conn.cursor() as cur:
                    cur.execute(f"""UPDATE {TABLE} SET status='ERROR',reason='核对未完成，请重试',checked_at=UNIX_TIMESTAMP()
                                    WHERE job_id=%s AND source_key=%s AND status='PENDING'""", (job,item['sourceKey']))
                conn.commit()
            time.sleep(.25)
    finally:
        conn.close()


def recovery_after_rename(cur, table, job, rows):
    """Batch only the displayed identities, across rounds and both executing platforms."""
    keys = [r['source_key'] for r in rows if r['status'] == 'CHANGED' and r['checked_at']]
    if not keys:
        return {}
    marks = ','.join(['%s'] * len(keys))
    where = f"i.job_id=%s AND i.source_key IN ({marks})"
    args = (job, *keys)
    cur.execute(f"""SELECT i.source_key, MIN(h.received_at) AS recovered FROM {TABLE} i
        JOIN {table} h ON h.source_key=i.source_key COLLATE utf8mb4_general_ci AND h.received_at>i.checked_at
            AND h.received_at<=UNIX_TIMESTAMP() AND COALESCE(h.task_id,'') NOT LIKE 'HF-%%' WHERE {where} GROUP BY i.source_key""", args)
    recovered = {r['source_key']: int(r['recovered']) for r in cur.fetchall()}
    last_claim = "GREATEST(COALESCE(TIMESTAMPDIFF(SECOND,'1970-01-01 00:00:00',t.started_at),0),COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(t.progress,'$._monitorClaimAt')) AS UNSIGNED),0))"
    cur.execute(f"""SELECT i.source_key,t.status,{last_claim} AS claimed FROM {TABLE} i
        JOIN station_monitor_task t ON t.source_key=i.source_key COLLATE utf8mb4_general_ci
        WHERE {where} AND {last_claim}>i.checked_at""", args)
    attempts = list(cur.fetchall())
    cur.execute("SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='station_monitor_supplement_task'")
    if cur.fetchone():
        cross_claim = "GREATEST(s.started_at,COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(s.progress,'$._monitorClaimAt')) AS UNSIGNED),0))"
        cur.execute(f"""SELECT i.source_key,CASE s.status WHEN 1 THEN 'LEASED' WHEN 2 THEN 'RUNNING'
                WHEN 3 THEN 'COMPLETED' WHEN 4 THEN 'FAILED' ELSE 'PENDING' END AS status,{cross_claim} AS claimed
            FROM {TABLE} i JOIN station_monitor_task t ON t.source_key=i.source_key COLLATE utf8mb4_general_ci
            JOIN station_monitor_supplement_task s ON s.origin_task_id=t.local_task_id
                AND s.origin_round_id=t.round_id AND s.origin_batch_id=t.batch_id
            WHERE {where} AND {cross_claim}>i.checked_at""", args)
        attempts.extend(cur.fetchall())
    result = {key: {'effect': 'WAITING', 'firstRecoveredAt': None} for key in keys}
    for attempt in attempts:
        item = result[attempt['source_key']]
        if attempt['status'] in ('RUNNING', 'LEASED'):
            item['effect'] = 'RUNNING'
        elif item['effect'] == 'WAITING':
            item['effect'] = 'NO_RECEIPT'
    for key, stamp in recovered.items():
        result[key] = {'effect': 'RECOVERED', 'firstRecoveredAt': stamp}
    return result


def latest(connect, page, job_id=None, changed_only=False, history_table='site_exploration_charging_station_dynamic_history'):
    """Read one confirmed job (latest by default), with filtering before pagination."""
    page_size = 50
    conn = connect()
    try:
        with conn.cursor() as cur:
            cur.execute('START TRANSACTION READ ONLY')
            if job_id is None:
                cur.execute(f'SELECT job_id,created_ms FROM {TABLE} ORDER BY created_ms DESC,job_id DESC LIMIT 1')
            else:
                cur.execute(f'SELECT job_id,created_ms FROM {TABLE} WHERE job_id=%s LIMIT 1', (job_id,))
            last = cur.fetchone()
            if not last:
                return None
            job = last['job_id']
            cur.execute(f'SELECT status,COUNT(*) AS n FROM {TABLE} WHERE job_id=%s GROUP BY status', (job,))
            counts = {r['status']: int(r['n']) for r in cur.fetchall()}
            total = sum(counts.values())
            matched = counts.get('CHANGED', 0) if changed_only else total
            pages = max(1, (matched + page_size - 1) // page_size)
            page = min(max(1, page), pages)
            running = False
            interrupted = False
            if counts.get('PENDING'):
                cur.execute('SELECT IS_USED_LOCK(%s) AS owner', (LOCK,))
                running = cur.fetchone()['owner'] is not None
                interrupted = not running
                if interrupted:
                    counts['SKIPPED'] = counts.get('SKIPPED', 0) + counts.pop('PENDING')
            status_filter = " AND status='CHANGED'" if changed_only else ""
            cur.execute(f'''SELECT source_key,checked_at,platform,old_name,map_name,status,reason FROM {TABLE} WHERE job_id=%s{status_filter}
                            ORDER BY platform,old_name,source_key LIMIT %s OFFSET %s''',
                        (job, page_size, (page - 1) * page_size))
            page_rows = cur.fetchall()
            effects = recovery_after_rename(cur, quote_identifier(history_table, 'dynamic history table'), job, page_rows) if changed_only else {}
            items = []
            for row in page_rows:
                if interrupted and row['status'] == 'PENDING':
                    row.update(status='SKIPPED', reason='上次核对中断')
                items.append({'platform': row['platform'], 'before': row['old_name'], 'mapName': row['map_name'],
                              'status': row['status'], 'reason': row['reason'], **effects.get(row['source_key'], {})})
            return {'jobId': job, 'startedAt': int(last['created_ms']) // 1000, 'counts': counts,
                    'running': running, 'interrupted': interrupted, 'total': total, 'items': items,
                    'matched': matched, 'page': page, 'pages': pages, 'pageSize': page_size}
    except pymysql.ProgrammingError as exc:
        if exc.args[0] == 1146 and TABLE in str(exc):  # Opening the page does not create tables.
            return None
        raise
    finally:
        conn.close()
