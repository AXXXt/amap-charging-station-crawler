"""Durable, per-client start/stop commands; all callers serialize with dispatch_guard."""
import json
import time
import uuid


class DeviceControlError(Exception):
    pass


MODES = {"BAIDU": "DEVICE_DISPATCH", "AMAP": "PRIORITY_DETAIL"}


def init_schema(conn):
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS collector_device_command (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            request_id TEXT NOT NULL UNIQUE,
            action TEXT NOT NULL,
            mode TEXT NOT NULL,
            fleet_generation INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'QUEUED',
            release_complete INTEGER NOT NULL DEFAULT 1,
            released_tasks TEXT NOT NULL DEFAULT '{}',
            requested_at TEXT NOT NULL,
            acknowledged_at TEXT NOT NULL DEFAULT '',
            error TEXT NOT NULL DEFAULT ''
        );
        CREATE INDEX IF NOT EXISTS idx_device_command_latest ON collector_device_command(device_id, id DESC);
    """)
    with conn:
        conn.execute('BEGIN IMMEDIATE')
        columns = {r[1] for r in conn.execute('PRAGMA table_info(collector_device_command)')}
        for name, spec in [('automatic', 'INTEGER NOT NULL DEFAULT 0'), ('claimed_at', 'INTEGER'),
                           ('claimed_task', 'TEXT'), ('recovered_at', 'INTEGER'), ('prior_status', 'TEXT'),
                           ('switch_peer', 'TEXT'), ('switch_until', 'INTEGER'), ('switch_mode', 'TEXT')]:
            if name not in columns:
                conn.execute(f'ALTER TABLE collector_device_command ADD COLUMN {name} {spec}')


def latest(conn, device_id):
    return conn.execute('SELECT * FROM collector_device_command WHERE device_id=? ORDER BY id DESC LIMIT 1',
                        (device_id,)).fetchone()


def payload(row):
    if row is None:
        return None
    counts = json.loads(row['released_tasks'])
    switching = 'switch_peer' in row.keys() and bool(row['switch_peer'])
    return {'commandId': row['id'], 'requestId': row['request_id'], 'deviceId': row['device_id'],
            'action': row['action'], 'mode': row['mode'],
            'switching': switching, 'stopGeneration': row['fleet_generation'],
            'switchExpired': switching and row['status'] == 'QUEUED' and row['switch_until'] <= int(time.time()),
            'status': row['status'], 'releaseComplete': bool(row['release_complete']),
            'automatic': bool(row['automatic']) if 'automatic' in row.keys() else False,
            'releasedTasks': counts, 'releasedTaskCount': sum(counts.values()),
            'requestedAt': row['requested_at'], 'acknowledgedAt': row['acknowledged_at'], 'error': row['error']}


def active(conn, device_id, generation):
    row = latest(conn, device_id)
    if row is None or row['status'] == 'CANCELLED' or row['fleet_generation'] != generation:
        return None
    return row


def pending_plain_stop(command):
    return bool(command and command['status'] == 'QUEUED' and command['action'] == 'STOP'
                and command['release_complete'] and not command['switch_peer'])


def grant_start(conn, device_id, generation, command_id):
    # Record the command order at the user start, never on retries, heartbeats or automatic restarts.
    # Only the starting app gets dispatch permission. The peer stays stopped until handoff.
    conn.execute("""INSERT INTO fleet_device_control(device_id,allowed_generation,resume_command_id) VALUES(?,?,?)
                    ON CONFLICT(device_id) DO UPDATE SET allowed_generation=excluded.allowed_generation,
                    resume_command_id=excluded.resume_command_id""", (device_id, generation, command_id))


def begin(conn, device, platform, action, request_id, generation, now, automatic=False, switch_peer=None, *, start_mode=None):
    existing = conn.execute('SELECT * FROM collector_device_command WHERE request_id=?', (request_id,)).fetchone()
    if existing:
        if (existing['device_id'] != device['id'] or existing['action'] != action
                or bool(existing['automatic']) != automatic or existing['switch_peer'] != switch_peer
                or action == 'START' and existing['mode'] != (start_mode or MODES.get(platform))):
            raise DeviceControlError('REQUEST_ID_CONFLICT')
        return existing
    previous = latest(conn, device['id'])
    if previous and not previous['release_complete']:
        raise DeviceControlError('DEVICE_RELEASE_IN_PROGRESS_RETRY_PREVIOUS_REQUEST')
    if platform not in MODES:
        raise DeviceControlError('UNKNOWN_DEVICE_PLATFORM')
    mode = start_mode if action == 'START' and start_mode else MODES[platform]
    with conn:
        conn.execute("UPDATE collector_device_command SET status='CANCELLED' WHERE device_id=? AND status='QUEUED'",
                     (device['id'],))
        cursor = conn.execute("""INSERT INTO collector_device_command
            (device_id, request_id, action, mode, fleet_generation, release_complete, requested_at, automatic, switch_peer, switch_until, switch_mode)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)""", (device['id'], request_id, action, mode, generation,
                                        int(action not in {'STOP', 'RESTART'}), now, automatic,
                                        switch_peer, int(time.time()) + 90 if switch_peer else None,
                                        start_mode if switch_peer else None))
        if action == 'START' and not automatic:
            grant_start(conn, device['id'], generation, cursor.lastrowid)
    return conn.execute('SELECT * FROM collector_device_command WHERE id=?', (cursor.lastrowid,)).fetchone()


def cancel_for_manual_resume(conn, device_id):
    conn.execute("UPDATE collector_device_command SET prior_status=status,status='CANCELLED' WHERE device_id=? AND status <> 'CANCELLED'",
                 (device_id,))


def cancel_for_fleet_stop(conn):
    with conn:
        conn.execute("UPDATE collector_device_command SET prior_status=status,status='CANCELLED', release_complete=1 WHERE status <> 'CANCELLED'")


def release_mysql_leases(conn, device_id, now, *, refund_supplements=False):
    # Reuse the established release semantics, with an explicit device filter on every update.
    import fleet_control
    return fleet_control.release_mysql_leases(conn, now, device_id=device_id, refund_supplements=refund_supplements)


def record_mysql_release(conn, command_id, counts):
    row = conn.execute('SELECT * FROM collector_device_command WHERE id=?', (command_id,)).fetchone()
    previous = json.loads(row['released_tasks'])
    for key, value in counts.items():
        previous[key] = previous.get(key, 0) + value
    with conn:
        conn.execute('UPDATE collector_device_command SET released_tasks=? WHERE id=?', (json.dumps(previous), command_id))


def finish_stop(conn, command_id, now):
    row = conn.execute('SELECT * FROM collector_device_command WHERE id=?', (command_id,)).fetchone()
    if row['status'] != 'QUEUED' or row['release_complete']:
        return payload(row)
    with conn:
        result = conn.execute("""UPDATE scan_task SET
            status=CASE WHEN recovery_attempt>0 THEN 'FAILED' ELSE 'PENDING' END,
            attempt=CASE WHEN recovery_attempt=0 THEN MAX(attempt-1,0) ELSE attempt END,
            recovery_attempt=MAX(recovery_attempt-1,0), assigned_device_id=NULL, lease_token=NULL,
            lease_expires_at=NULL, started_at=NULL, finished_at=NULL, available_at=?, updated_at=?,
            last_error='DEVICE_STOP_RELEASED' WHERE assigned_device_id=? AND status IN ('LEASED','RUNNING')""",
            (now, now, row['device_id']))
        counts = json.loads(row['released_tasks'])
        counts['sqliteTasks'] = result.rowcount
        conn.execute("UPDATE collector_device SET current_task_id=NULL,status='STOPPING',updated_at=? WHERE id=?",
                     (now, row['device_id']))
        if row['action'] == 'RESTART' and not row['automatic']:
            grant_start(conn, row['device_id'], row['fleet_generation'], row['id'])
        conn.execute('UPDATE collector_device_command SET release_complete=1,released_tasks=? WHERE id=?',
                     (json.dumps(counts), command_id))
    return payload(conn.execute('SELECT * FROM collector_device_command WHERE id=?', (command_id,)).fetchone())


def acknowledge(conn, device, command_id, status, error, now, fleet, *, switch_target=None):
    row = active(conn, device['id'], fleet['stopGeneration'])
    if row is None or row['id'] != command_id:
        raise DeviceControlError('COMMAND_SUPERSEDED')
    if not row['release_complete'] or not fleet['releaseComplete']:
        raise DeviceControlError('COMMAND_RELEASE_IN_PROGRESS')
    if row['action'] in {'START', 'RESTART'} and fleet['stopRequired'] and row['status'] == 'QUEUED':
        raise DeviceControlError('FLEET_STOPPED')
    if row['status'] in {'APPLIED', 'FAILED'}:
        return payload(row)
    # A late receipt can arrive before the next health tick or config poll.
    if row['switch_peer'] and row['switch_until'] <= int(time.time()):
        status, error = 'FAILED', '切换已超时，请确认两端在线后重试'
    with conn:
        if status == 'APPLIED' and row['action'] == 'STOP' and row['switch_peer']:
            # Commit the receipt, dispatch permission and exactly one target START atomically.
            if switch_target is None or switch_target['id'] != row['switch_peer']:
                raise DeviceControlError('SWITCH_PAIR_UNAVAILABLE')
            target = row['switch_peer']
            mode = row['switch_mode'] or (MODES['BAIDU'] if row['mode'] == MODES['AMAP'] else MODES['AMAP'])
            start = conn.execute("""INSERT INTO collector_device_command
                (device_id,request_id,action,mode,fleet_generation,requested_at,switch_peer,switch_until)
                VALUES(?,?,'START',?,?,?,?,?)""", (target, 'switch-start-' + uuid.uuid4().hex, mode,
                row['fleet_generation'], now, device['id'], int(time.time()) + 90))
            grant_start(conn, target, row['fleet_generation'], start.lastrowid)
        conn.execute('UPDATE collector_device_command SET status=?, acknowledged_at=?,error=? WHERE id=?',
                     (status, now, error[:500], row['id']))
        # A start receipt confirms service startup; normal heartbeat describes actual task progress.
        if status == 'APPLIED' and row['action'] == 'STOP':
            conn.execute("UPDATE collector_device SET status='STOPPED',current_task_id=NULL,updated_at=? WHERE id=?",
                         (now, device['id']))
    return payload(latest(conn, device['id']))


def track_claim(conn, device_id, task_id, now):
    with conn:
        conn.execute('''UPDATE collector_device_command SET claimed_at=COALESCE(claimed_at,?), claimed_task=?
            WHERE id=(SELECT MAX(id) FROM collector_device_command WHERE device_id=?)
            AND action='RESTART' AND status='APPLIED' AND recovered_at IS NULL''', (now, task_id, device_id))


def track_snapshot(conn, device_id, task_id, captured, now):
    with conn:
        conn.execute('''UPDATE collector_device_command SET recovered_at=?
            WHERE id=(SELECT MAX(id) FROM collector_device_command WHERE device_id=?)
            AND action='RESTART' AND status='APPLIED' AND recovered_at IS NULL
            AND claimed_task=? AND claimed_at<=?''', (now, device_id, task_id, captured))
