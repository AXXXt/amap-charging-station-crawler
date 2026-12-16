"""Collector alerts, opt-in map window evidence and guarded restart decisions."""
import base64
import io
import json
import os
import re
import secrets
import urllib.request
from datetime import datetime, timezone

import device_control


def init_schema(conn):
    conn.executescript('''
        CREATE TABLE IF NOT EXISTS monitor_policy (
            device_id TEXT PRIMARY KEY, auto_restart INTEGER NOT NULL, auto_capture INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS monitor_capture (
            id TEXT PRIMARY KEY, device_id TEXT NOT NULL, reason TEXT NOT NULL, requested INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'PENDING', jpeg BLOB);
        CREATE INDEX IF NOT EXISTS monitor_capture_device ON monitor_capture(device_id,requested DESC);
        CREATE TABLE IF NOT EXISTS monitor_alert (
            id INTEGER PRIMARY KEY, device_id TEXT NOT NULL, kind TEXT NOT NULL, opened INTEGER NOT NULL,
            closed INTEGER, capture_id TEXT, notify TEXT, next_try INTEGER DEFAULT 0, attempts INTEGER DEFAULT 0);
        CREATE UNIQUE INDEX IF NOT EXISTS monitor_open ON monitor_alert(device_id,kind) WHERE closed IS NULL;
        CREATE TABLE IF NOT EXISTS monitor_tick (id INTEGER PRIMARY KEY, due INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS monitor_failures (device_id TEXT PRIMARY KEY, count INTEGER, last_at INTEGER);
        INSERT OR IGNORE INTO monitor_tick VALUES(1,0);
    ''')


def sanitize(raw):
    if not isinstance(raw, dict) or raw.get('version') != 1:
        return {}
    result = {'version': 1}
    for k in ('screenOn', 'locked', 'plugged', 'charging', 'mapForeground'):
        if isinstance(raw.get(k), bool):
            result[k] = raw[k]
    for k, low, high in [('battery', 0, 100), ('freeMb', 0, 10000000), ('tempTenths', -500, 1200), ('voltageMv', 0, 20000)]:
        if type(raw.get(k)) is int and low <= raw[k] <= high:
            result[k] = raw[k]
    for k in ('mapVersion', 'capture', 'network', 'shizuku'):
        if isinstance(raw.get(k), str):
            result[k] = raw[k][:40]
    return result


def can_capture(d):
    h = d['health']
    return (d['online'] and h.get('capture') == 'READY' and d['accessibilityConnected'] is True
            and h.get('screenOn') is True and h.get('locked') is False and h.get('mapForeground') is True)


def request_capture(conn, device_id, reason, now):
    pending = pending_capture(conn, device_id, now)
    if pending:
        return pending
    # Bound storage even with repeated clicks; never delete a pending request.
    conn.execute('''DELETE FROM monitor_capture WHERE device_id=? AND id NOT IN
        (SELECT id FROM monitor_capture WHERE device_id=? ORDER BY requested DESC,rowid DESC LIMIT 11)''',
                 (device_id, device_id))
    key = secrets.token_hex(16)
    conn.execute('INSERT INTO monitor_capture(id,device_id,reason,requested) VALUES(?,?,?,?)',
                 (key, device_id, reason, now))
    return key


def pending_capture(conn, device_id, now):
    row = conn.execute("SELECT id FROM monitor_capture WHERE device_id=? AND status='PENDING' AND requested>?",
                       (device_id, now - 30)).fetchone()
    return row[0] if row else None


def decode_jpeg(encoded):
    if encoded is None:
        return None
    from PIL import Image
    data = base64.b64decode(encoded, validate=True)
    with Image.open(io.BytesIO(data), formats=['JPEG']) as image:
        if max(image.size) > 1440 or len(data) > 480000:
            raise ValueError('invalid dimensions')
        image.load()
        # Drop metadata and trailing data rather than serving uploaded bytes verbatim.
        out = io.BytesIO()
        image.convert('RGB').save(out, 'JPEG', quality=85)
        return out.getvalue()


def timestamp(text):
    try:
        return int(datetime.fromisoformat(text).timestamp())
    except (ValueError, TypeError):
        return 0


def restart_history(conn, device_id):
    rows = conn.execute("""SELECT * FROM collector_device_command WHERE device_id=? AND action='RESTART'
        ORDER BY id DESC LIMIT 5""", (device_id,))
    return [dict(device_control.payload(r), status='FAILED' if r['prior_status'] == 'FAILED' else r['status'],
                 claimedAt=r['claimed_at'], recoveredAt=r['recovered_at'],
                 startedAt=timestamp(r['requested_at'])) for r in rows]


def enrich(conn, devices, now, devices_only=False):
    if not conn.execute("SELECT 1 FROM sqlite_master WHERE name='monitor_policy'").fetchone():
        return {}
    policies = {r['device_id']: r for r in conn.execute('SELECT * FROM monitor_policy')}
    for d in devices:
        p = policies.get(d['id'])
        d['policy'] = {'autoRestart': bool(p and p['auto_restart']), 'autoCapture': bool(p and p['auto_capture'])}
        d['restarts'] = restart_history(conn, d['id'])
        if devices_only:
            continue
        d['captures'] = [dict(r) for r in conn.execute('''SELECT id,reason,requested,status FROM monitor_capture
            WHERE device_id=? AND requested>? ORDER BY requested DESC,rowid DESC LIMIT 12''', (d['id'], now-86400))]
    if devices_only:
        return {}
    alerts = [dict(r, title=TITLES.get(r['kind'], r['kind'])) for r in conn.execute('''
        SELECT a.id,a.kind,a.device_id AS deviceId,a.opened,a.closed,a.notify,c.id AS captureId,c.status AS captureStatus
        FROM monitor_alert a LEFT JOIN monitor_capture c ON a.capture_id=c.id AND c.requested>?
        WHERE a.closed IS NULL OR a.closed>? ORDER BY a.closed IS NULL DESC,COALESCE(a.closed,a.opened) DESC''',
        (now-86400, now-86400))]
    return {'alerts': alerts, 'wechat': bool(webhook())}


TITLES = {'OFFLINE': '采集端离线', 'HOT': '电池温度过高', 'LOW': '电量不足', 'STORAGE': '存储不足',
          'LOCKED': '屏幕关闭或已锁定', 'ACCESS': '无障碍未连接', 'SHIZUKU': 'Shizuku 不可用',
          'STALLED': '采集长时间无进展', 'RESTART': '重新启动失败', 'NO_RESULT': '重启领任务后仍未入库',
          'REVIEW': '百度自愈需要人工检查', 'COLLECTION': '采集任务连续失败'}


def task_result(conn, device_id, success, now):
    if success:
        conn.execute('DELETE FROM monitor_failures WHERE device_id=?', (device_id,))
    else:
        conn.execute('''INSERT INTO monitor_failures VALUES(?,1,?) ON CONFLICT(device_id) DO UPDATE SET
            count=CASE WHEN last_at<? THEN 1 ELSE count+1 END, last_at=excluded.last_at''', (device_id, now, now-300))


def detect(conn, d, now):
    running = d['runRequested'] is True and not d['stopRequired']
    cmd, h = d['command'] or {}, d['health']
    if cmd.get('action') == 'RESTART' and cmd['status'] == 'FAILED':
        yield 'RESTART'
    if not d['online']:
        if running:
            yield 'OFFLINE'
        return
    if h.get('tempTenths', 0) >= 450:
        yield 'HOT'
    if h.get('battery', 100) <= 15 and h.get('plugged') is False:
        yield 'LOW'
    if h.get('freeMb', 1024) < 1024:
        yield 'STORAGE'
    if not running or cmd.get('status') == 'QUEUED' or (d.get('diagnostic') or {}).get('state') == 'RESTING':
        return
    if d['accessibilityConnected'] is False:
        yield 'ACCESS'
    if conn.execute('SELECT 1 FROM monitor_failures WHERE device_id=? AND count>=3 AND last_at>?',
                    (d['id'], now-300)).fetchone():
        yield 'COLLECTION'
    if h.get('locked') or h.get('screenOn') is False:
        yield 'LOCKED'
    if h.get('shizuku') not in (None, 'READY'):
        yield 'SHIZUKU'
    if (d.get('diagnostic') or {}).get('state') == 'STALLED':
        yield 'STALLED'
    if cmd.get('action') == 'RESTART' and d['restarts']:
        last = d['restarts'][0]
        if last['claimedAt'] and not last['recoveredAt'] and now - last['claimedAt'] >= 600:
            yield 'NO_RESULT'
    recent = conn.execute('''SELECT outcome FROM collector_recovery_event WHERE device_id=? AND updated_at>?
        ORDER BY updated_at DESC,rowid DESC LIMIT 1''', (d['id'], now-300)).fetchone()
    if recent and recent[0] in ('NEEDS_REVIEW', 'REJECTED'):
        yield 'REVIEW'


def reconcile(conn, d, now, ingestion_ok):
    device_id = d['id']
    opened = {r['kind']: r for r in conn.execute('SELECT * FROM monitor_alert WHERE device_id=? AND closed IS NULL', (device_id,))}
    active = set(detect(conn, d, now))
    for kind in active - opened.keys():
        capture = None
        if kind in ('STALLED', 'REVIEW', 'NO_RESULT', 'RESTART', 'COLLECTION') and d['policy']['autoCapture'] and can_capture(d):
            capture = request_capture(conn, device_id, kind, now)
        conn.execute('INSERT INTO monitor_alert(device_id,kind,opened,capture_id,notify) VALUES(?,?,?,?,?)',
                     (device_id, kind, now, capture, 'PENDING' if webhook() else None))
    for kind in opened.keys() - active:
        if kind == 'STALLED' and not ingestion_ok or not d['online'] and kind in ('HOT','LOW','STORAGE'):
            continue
        conn.execute('UPDATE monitor_alert SET closed=?,notify=?,attempts=0,next_try=0 WHERE id=?',
                     (now, 'PENDING' if webhook() else None, opened[kind]['id']))
    return active


def may_restart(conn, d, now):
    h = d['health']
    if not (d['policy']['autoRestart'] and d['online'] and d['currentTaskId'] and d['runRequested'] is True
            and d['restartSupported'] and d['remoteControlSupported'] and d['accessibilityConnected'] is True
            and not d['stopRequired'] and (d['command'] or {}).get('status') != 'QUEUED'
            and (d.get('diagnostic') or {}).get('state') == 'STALLED' and now - timestamp(d['heartbeatAt']) <= 45
            and h.get('shizuku') == 'READY' and h.get('locked') is False and h.get('screenOn') is True
            and h.get('mapForeground') is True and h.get('tempTenths', 0) < 450
            and (h.get('battery', 100) > 15 or h.get('plugged')) and h.get('freeMb', 1024) >= 1024):
        return False
    if pending_capture(conn, d['id'], now):
        return False
    recent = conn.execute('''SELECT requested_at FROM collector_device_command WHERE device_id=? AND action='RESTART' AND automatic=1
        ORDER BY id DESC LIMIT 2''', (d['id'],)).fetchall()
    return all(now - timestamp(r[0]) >= limit for r, limit in zip(recent, [600, 1800]))


def expire_restarts(conn, now):
    conn.execute("""UPDATE collector_device_command SET status='FAILED',error='切换已超时，请确认两端在线后重试'
        WHERE switch_until<=? AND release_complete=1 AND status='QUEUED'""", (now,))
    conn.execute("""UPDATE collector_device_command SET status='FAILED',error='自动重启已过期，请人工检查'
        WHERE automatic=1 AND action='RESTART' AND release_complete=1 AND status='QUEUED' AND requested_at<?""",
        (datetime.fromtimestamp(now-90, timezone.utc).isoformat(),))


def maintain(conn, now):
    conn.execute("UPDATE monitor_capture SET status='TIMEOUT' WHERE status='PENDING' AND requested<=?", (now-30,))
    conn.execute('DELETE FROM monitor_capture WHERE requested<=?', (now-86400,))
    conn.execute('DELETE FROM monitor_alert WHERE closed<=?', (now-7*86400,))
    expire_restarts(conn, now)


def webhook():
    url = os.getenv('COLLECTOR_WECHAT_WEBHOOK', '').strip()
    return url if re.fullmatch(r'https://qyapi\.weixin\.qq\.com/cgi-bin/webhook/send\?key=[\w-]+', url) else None


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def notify(conn, now):
    url = webhook()
    if not url:
        return
    rows = conn.execute('''SELECT a.*,d.name FROM monitor_alert a JOIN collector_device d ON d.id=a.device_id
        WHERE notify='PENDING' AND next_try<=? ORDER BY a.id LIMIT 10''', (now,)).fetchall()
    if not rows:
        return
    lines = [f"{'已解除' if r['closed'] else '异常'} · {r['name'][:40]} · {TITLES[r['kind']]}" for r in rows]
    data = json.dumps({'msgtype':'text', 'text':{'content':'采集监控台\n' + '\n'.join(lines)}}).encode()
    try:
        request = urllib.request.Request(url, data, {'Content-Type': 'application/json'})
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=4) as reply:
            success = json.loads(reply.read(4096)).get('errcode') == 0
    except Exception:
        success = False  # Never log the webhook key.
    with conn:
        for row in rows:
            status = 'SENT' if success else 'FAILED' if row['attempts'] >= 2 else 'PENDING'
            conn.execute('''UPDATE monitor_alert SET attempts=attempts+1,notify=?,next_try=?
                WHERE id=? AND closed IS ?''', (status, now+60, row['id'], row['closed']))
