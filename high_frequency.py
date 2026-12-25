"""Small, persistent competitor rounds. Only a Baidu high-frequency poll may open a round.

One SQLite transaction serializes the active roster, leases and result receipts across API
workers. Never hold that transaction across a MySQL or phone call. History is append-only
in the existing station bridge; the active round never borrows a previous pile reading.
"""
from contextlib import contextmanager
import json
import secrets

from fastapi import HTTPException

import collector_competitors
import collector_diagnostics
import collector_monitor
import daily_tariff_policy
import high_frequency_history as history
import monitor_scheduler
import tencent_recovery
from site_exploration_bridge import (_complete_live_card, _pile_snapshot_summary,
                                     station_source_key, unix_timestamp)
from tencent_recovery import TARIFF, PILES, BOTH

PLATFORMS = ('BAIDU', 'TENCENT', 'AMAP')
MODES = {f'MONITOR_{p}_HIGH_FREQUENCY': p for p in ('BAIDU', 'AMAP')}
INTERVAL, LEASE, HARD_LIMIT, OFFLINE = 600, 300, 900, 180


def init_schema(conn):
    conn.execute('''CREATE TABLE IF NOT EXISTS hf_current (
        id INTEGER PRIMARY KEY CHECK(id=1), state TEXT NOT NULL)''')
    conn.execute('''CREATE TABLE IF NOT EXISTS hf_outbox (
        task_id TEXT PRIMARY KEY, station_id TEXT NOT NULL, data TEXT NOT NULL,
        retry_at INTEGER NOT NULL DEFAULT 0)''')
    conn.execute('CREATE INDEX IF NOT EXISTS hf_outbox_station ON hf_outbox(station_id)')


def _schedule(state):
    # Recompute the old 30-minute deadline on upgrade and when an operator
    # changes the cadence. Never open a round from a monitor read or write.
    state.setdefault('intervalSeconds', INTERVAL)
    if state.get('finishedAt') and not state.get('stopped'):
        state['nextAt'] = max(state['finishedAt'], state['startedAt'] + state['intervalSeconds'])
    return state


def set_interval(conn, minutes):
    with _change(conn) as state:
        state['intervalSeconds'] = minutes * 60
        _schedule(state)
        return dict(intervalSeconds=state['intervalSeconds'], nextAt=state.get('nextAt'))


def _read(conn):
    row = conn.execute('SELECT state FROM hf_current WHERE id=1').fetchone()
    return _schedule(json.loads(row[0]) if row else {'number': 0, 'seen': {}, 'jobs': {}})


@contextmanager
def _change(conn):
    with conn:
        conn.execute('BEGIN IMMEDIATE')
        state = _read(conn)
        yield state
        conn.execute('INSERT OR REPLACE INTO hf_current VALUES (1,?)', (json.dumps(state, ensure_ascii=False),))


def _roster(conn):
    removed = {(a, b): t for a, b, t in conn.execute('SELECT * FROM collector_competitor_exclusion')}
    result = {}
    for center in collector_competitors.grouped_stations(removed)['centers']:
        for station in center['competitors']:
            item = result.setdefault(station['poiId'], dict(station, centerIds=[]))
            item['centerIds'].append(center['id'])
    return result


def _open(state, roster, now):
    if state['number'] and state.get('finishedAt'):
        state['history'] = [history.snapshot(state), *state.get('history', [])][:history.LIMIT]
    number = state['number'] + 1
    state.update(number=number, startedAt=now, finishedAt=None, nextAt=None, stopped=False, jobs={})
    for i, (poi, station) in enumerate(roster.items(), 1):
        details = station.copy()
        center_ids = details.pop('centerIds', None)
        state['jobs'][poi] = dict(station=details, centerIds=center_ids,
                                  serial=number * 1000 + i, stage='BAIDU',
                                  readyAt=now, missing=BOTH, attempts=[], lease=None, status='PENDING')


def _finish(state, now):
    if state['jobs'] and not state.get('finishedAt') and not any(j['stage'] for j in state['jobs'].values()):
        state['finishedAt'] = now
        _schedule(state)


def _advance(conn, job, outcome, now):
    platform, lease = job['stage'], job['lease']
    if lease and platform != 'TENCENT':
        conn.execute("""UPDATE collector_device SET current_task_id=NULL, status='IDLE'
                        WHERE id=? AND current_task_id=?""", (lease['device'], lease['id']))
    job['attempts'].append(dict(platform=platform, outcome=outcome, at=now,
                                filled=(lease or {}).get('filled', 0)))
    job.update(stage=None, lease=None, readyAt=now)
    if outcome in ('REMOVED', 'STOPPED') or job.get('withdrawn'):
        job['status'] = 'REMOVED' if job.get('withdrawn') else outcome
    elif not job['missing']:
        job['status'] = 'COMPLETE'
    elif platform == 'AMAP':
        job['status'] = 'FAILED' if job['missing'] == BOTH else 'PARTIAL'
    else:
        job.update(stage=PLATFORMS[PLATFORMS.index(platform) + 1], status='PENDING')


def _tick(conn, state, now):
    if not state['jobs'] or state.get('finishedAt'):
        return
    roster = _roster(conn)
    for poi, j in state['jobs'].items():
        if not j['stage']:
            continue
        if poi not in roster:
            j['withdrawn'] = True
            if not j['lease']:
                _advance(conn, j, 'REMOVED', now)
                continue
        if j['lease'] and j['lease']['until'] <= now:
            _advance(conn, j, 'TIMEOUT', now)
    busy = {j['stage'] for j in state['jobs'].values() if j['lease']}
    for j in state['jobs'].values():
        p = j['stage']
        if p and p not in busy and now - max(j['readyAt'], state['seen'].get(p, 0)) >= OFFLINE:
            _advance(conn, j, 'OFFLINE', now)
    _finish(state, now)


def roster_changed(conn, now):
    # Inside the exclusion transaction: restoring immediately cannot resurrect
    # an already withdrawn task in this round. A leased station may finish once.
    state = _read(conn)
    _tick(conn, state, now)
    conn.execute('UPDATE hf_current SET state=? WHERE id=1', (json.dumps(state, ensure_ascii=False),))


def tick(conn, now):
    with _change(conn) as state:
        _tick(conn, state, now)


def tencent_session(generation, stopped_at, now):
    # Conservative lower bound: both values are truncated to whole seconds.
    # The phone compares this with monotonic elapsed time since the original tap,
    # including *all* failed handshakes. No agreement between wall clocks required.
    stopped = unix_timestamp(stopped_at)
    age = max(0, now - stopped - 1) if stopped else 0
    return dict(generation=generation, secondsSinceStop=age if generation else -1)


def _tx_presence(state, device, phase, now):
    workers = {k: v for k, v in state.get('txWorkers', {}).items() if now - v['at'] < OFFLINE}
    state['txWorkers'] = workers
    if phase in ('STOPPED', 'ERROR', 'HUMAN'):
        workers.pop(device, None)
        if not workers:
            state['seen'].pop('TENCENT', None)
            state['txLast'] = dict(phase=phase, at=now)
        return
    state.pop('txLast', None)
    workers[device] = dict(phase=phase, at=now)


def tencent_status(conn, device, phase, now):
    # A diagnostic report is not a claim or lease renewal. In particular, a
    # phone stuck uploading must not postpone fallback for unclaimed stations.
    with _change(conn) as state:
        _tx_presence(state, device, phase, now)


def _tx_view(state, now):
    workers = list(state.get('txWorkers', {}).values())
    if not workers:
        if state.get('txLast'):
            return state['txLast']
        seen = state['seen'].get('TENCENT')
        return dict(phase='WAITING' if seen and now - seen < OFFLINE else 'OFFLINE', at=seen)
    live = {w['phase'] for w in workers if now - w['at'] < OFFLINE}
    phase = next((p for p in ('COLLECTING', 'RETRYING', 'WAITING') if p in live), 'OFFLINE')
    return dict(phase=phase, at=max(w['at'] for w in workers))


def stop(conn, now, device=None):
    with _change(conn) as state:
        released = 0
        for j in state['jobs'].values():
            lease = j['lease']
            if j['stage'] and (not device or lease and lease['device'] == device):
                released += int(bool(lease))
                _advance(conn, j, 'RELEASE' if device else 'STOPPED', now)
        _finish(state, now)
        if not device:
            state.update(stopped=True, nextAt=None, seen={}, txWorkers={}, txLast=dict(phase='STOPPED', at=now))
        return released


def _task(job, number):
    station, lease = job['station'], job['lease']
    fields = dict(station_name=station.get('searchName') or station['name'],
                  station_address=station.get('address', ''), city=station.get('city', ''),
                  district=station.get('district', ''))
    if job['stage'] == 'TENCENT':
        return dict(id=job['serial'], leaseToken=lease['token'], station=fields,
                    platform='BAIDU', missing=job['missing'], round=number)
    task = monitor_scheduler.task_payload(dict(**fields, local_task_id=lease['id'],
        lease_token=lease['token'], attempt=1, max_attempts=1, amap_poi_id=station['poiId'],
        latitude=station.get('latitude'), longitude=station.get('longitude'), type='HENAN_POI_DETAIL'))
    return dict(task, maxRecoveryAttempts=0, missing=job['missing'], round=number)


def claim(conn, platform, device, now):
    with _change(conn) as state:
        if platform != 'TENCENT':
            peer = collector_monitor.switch_pairs(conn).get(device)
            if peer and unix_timestamp(peer['last_heartbeat_at']) >= now - 90 and (
                    peer['current_task_id'] or collector_monitor.switch_caps(peer).get('collectionRunning')):
                return {'task': None, 'reason': 'HF_PEER_BUSY'}
        _tick(conn, state, now)
        state['seen'][platform] = now
        if platform == 'TENCENT':
            _tx_presence(state, device, 'WAITING', now)
        if platform == 'BAIDU' and (not state['jobs'] or state.get('stopped') or
                                    state.get('nextAt') and now >= state['nextAt']):
            roster = _roster(conn)
            if not roster:
                return {'task': None, 'reason': 'HF_EMPTY'}
            _open(state, roster, now)
        jobs = list(state['jobs'].values())
        # Lost claim responses are replayed, never duplicated or extended indefinitely.
        for j in jobs:
            if j['lease'] and j['lease']['device'] == device:
                if j['stage'] != platform:
                    raise HTTPException(409, 'HF_WRONG_PLATFORM')
                if 'observation' in j['lease']:
                    # Upload succeeded but the final complete call was lost. Keep the
                    # accepted fields and advance, rather than opening the map twice.
                    _advance(conn, j, 'COMPLETE', now)
                    _finish(state, now)
                    break
                if j['lease'].get('acknowledged'):
                    return {'task': None, 'reason': 'HF_BUSY'}
                return {'task': _task(j, state['number']), 'reason': 'HF_RESUME'}
        for j in jobs:
            if j['stage'] == platform and not j['lease']:
                ident = f"HF-{platform}-{j['serial']}-{state['startedAt']}"
                j.update(status='RUNNING', lease=dict(id=ident, token=secrets.token_urlsafe(32),
                         device=device, started=now, until=now + LEASE, filled=0))
                return {'task': _task(j, state['number']), 'reason': 'HF_CLAIMED'}
        return {'task': None, 'reason': 'HF_WAIT', 'nextAt': state.get('nextAt')}


def _matches(lease, device, task, token):
    return bool(lease and lease['id'] == task and lease['device'] == device and token and
                secrets.compare_digest(lease['token'].encode(), token.encode()))


def _active(state, platform, device, task, token, now):
    for j in state['jobs'].values():
        lease = j['lease']
        if j['stage'] == platform and _matches(lease, device, task, token) and now < lease['until']:
            state['seen'][platform] = now
            lease['until'] = min(now + LEASE, lease['started'] + HARD_LIMIT)
            return j
    raise HTTPException(409, 'TASK_LEASE_STALE')


def _fresh(captured, job, now):
    if not job['lease']['started'] - 60 <= captured <= now + 60:
        raise HTTPException(422, 'INVALID_OBSERVATION_TIME')


def _mobile_fields(payload, platform, missing, captured, now):
    result = {}
    if missing & PILES:
        # Never infer occupancy from a total alone or from a partial drill-down.
        if _complete_live_card(payload):
            for key in ('fast', 'slow', 'super'):
                for suffix in ('Available', 'Total', 'Power'):
                    if key + suffix in payload:
                        result[key + suffix] = payload[key + suffix]
        else:
            piles = payload.get('chargingPiles')
            if (isinstance(piles, list) and piles and all(isinstance(g, dict) and str(g.get('status') or '').strip() for g in piles)
                    and str(payload.get('chargingPileTotal')) == str(len(piles))):
                groups, total = _pile_snapshot_summary(payload)
                if not total['unknown']:
                    result['chargingPiles'] = piles
                    for key, group in groups.items():
                        if group['total']:
                            result[key + 'Available'] = str(group['idle'])
                            result[key + 'Total'] = str(group['total'])
    if missing & TARIFF:
        reused = payload.get('priceScheduleMode') == 'REUSED'
        stamp = daily_tariff_policy.seconds(payload.get('priceScheduleCapturedAt')) or (0 if reused else captured)
        valid = (collector_monitor.midnight(now) <= stamp <= min(now, captured) + 60 and
                 now - stamp < daily_tariff_policy.RECHECK_SECONDS)
        if reused:
            valid = bool(daily_tariff_policy.cached_tariff([{'price_json': payload, 'captured_at': captured}], platform, now))
        if valid and collector_diagnostics.snapshot_flags({'price_json': payload}) & TARIFF:
            for field in ('fastPrices', 'slowPrices', 'currentPrice', 'priceTrendTitle', 'uniformPriceConfirmed'):
                if field in payload:
                    result[field] = payload[field]
            result.update(priceSchedulePlatform=platform, priceScheduleCapturedAt=stamp * 1000,
                          priceScheduleMode='REUSED' if reused else 'COLLECTED')
    return result


def _record(conn, j, payload, captured, now, started_at):
    lease, station, platform = j['lease'], j['station'], j['stage']
    if payload.get('priceScheduleCapturedAt'):
        j['tariff'] = history.tariff(payload, platform, payload['priceScheduleCapturedAt'] // 1000, started_at)
        lease['filled'] |= TARIFF
    if _complete_live_card(payload):
        _, summary = _pile_snapshot_summary(payload)
        j['piles'] = dict(platform=platform, at=captured, idle=summary['idle'], total=summary['total'])
        lease['filled'] |= PILES
    j['missing'] &= ~lease['filled']
    if not lease['filled']:
        return
    payload.update(stationName=station.get('searchName') or station['name'], remoteTaskId=lease['id'])
    event = dict(station=station, platform=platform, device=lease['device'], captured=captured,
                 received=now, payload=payload)
    conn.execute('INSERT INTO hf_outbox(task_id,station_id,data) VALUES (?,?,?)',
                 (lease['id'], station['poiId'], json.dumps(event, ensure_ascii=False)))


def upload(conn, platform, device, token, item, payload, now):
    task, obs = item.get('taskId'), item.get('observationId')
    with _change(conn) as state:
        j = _active(state, platform, device, task, token, now)
        poi = j['station']['poiId']
        if (not obs or not isinstance(payload, dict) or item.get('stationId') != poi or
                payload.get('sourceStationId', poi) != poi or payload.get('remoteTaskId') != task):
            raise HTTPException(422, 'HF_OBSERVATION_MISMATCH')
        lease = j['lease']
        duplicate = 'observation' in lease
        if duplicate and lease['observation'] != obs:
            raise HTTPException(409, 'HF_ALREADY_REPORTED')
        if not duplicate:
            captured = unix_timestamp(item.get('capturedAt'))
            _fresh(captured, j, now)
            fields = _mobile_fields(payload, platform, j['missing'], captured, now)
            _record(conn, j, fields, captured, now, state['startedAt'])
            lease['observation'] = obs
        return dict(accepted=int(not duplicate), duplicates=int(duplicate), acceptedIds=[] if duplicate else [obs],
                    duplicateIds=[obs] if duplicate else [], failedIds=[], errors=[])


def action(conn, platform, device, task, token, op, now, request=None):
    with _change(conn) as state:
        if platform == 'TENCENT':
            task = f"HF-TENCENT-{task}-{state.get('startedAt')}"
        if op in ('result', 'complete', 'release', 'fail'):
            for j in state['jobs'].values():
                receipt = j.get('receipts', {}).get(platform)
                if _matches(receipt, device, task, token) and receipt['op'] == op:
                    return receipt['reply']
        job = _active(state, platform, device, task, token, now)
        if platform == 'TENCENT':
            _tx_presence(state, device, 'COLLECTING' if op == 'renew' else 'WAITING', now)
        if op in ('ack', 'progress', 'renew'):
            job['lease']['acknowledged'] = True
            return dict(status='RUNNING', task=_task(job, state['number']))
        lease = job['lease']
        if op == 'result':
            payload, filled = tencent_recovery.validated_result(request, job['missing'], now)
            if filled:
                captured = unix_timestamp(request.capturedAt)
                _fresh(captured, job, now)
                if collector_monitor.midnight(now) > captured:
                    payload = {k: v for k, v in payload.items() if k not in ('fastPrices', 'slowPrices',
                               'priceScheduleCapturedAt', 'priceSchedulePlatform', 'priceScheduleMode',
                               'tencentPriceGroups', 'priceTrendTitle')}
                payload['tencentMatchedName'] = request.matchedName
                _record(conn, job, payload, captured, now, state['startedAt'])
        _advance(conn, job, op.upper(), now)
        _finish(state, now)
        reply = dict(status=job['status'], filled=lease['filled'], remaining=job['missing'],
                     task={'id': task, 'leaseToken': ''}, released=True)
        job.setdefault('receipts', {})[platform] = dict(id=task, token=token, device=device, op=op, reply=reply)
        return reply


def view(conn, now):
    state = _read(conn)
    pending = conn.execute('SELECT COUNT(*) FROM hf_outbox').fetchone()[0]
    public = {k: state.get(k) for k in ('number', 'startedAt', 'finishedAt', 'nextAt', 'stopped')}
    return dict(**public, jobs=history.visible_jobs(state), history=state.get('history', []),
                pendingWrites=pending, intervalSeconds=state['intervalSeconds'],
                tencentWorker=_tx_view(state, now),
                online={p: now - state['seen'].get(p, 0) < OFFLINE for p in PLATFORMS})


def flush(conn, bridge, now, limit=32):
    """Lease the head per station: a bad write must not block unrelated stations.
    A crash after MySQL commit replays the same deterministic history snapshot key.
    """
    if not bridge.enabled:
        return 0
    written = 0
    for _ in range(limit):
        with conn:
            conn.execute('BEGIN IMMEDIATE')
            row = conn.execute('''SELECT task_id, data FROM hf_outbox AS q
                WHERE q.retry_at<=? AND NOT EXISTS (SELECT 1 FROM hf_outbox AS earlier
                    WHERE earlier.station_id=q.station_id AND earlier.rowid<q.rowid)
                ORDER BY q.retry_at, q.rowid LIMIT 1''', (now,)).fetchone()
            if not row:
                break
            ident, raw = row
            conn.execute('UPDATE hf_outbox SET retry_at=? WHERE task_id=?', (now + 60, ident))
        event = json.loads(raw)
        s = event['station']
        key = station_source_key(s['poiId'])
        task = dict(id=ident, type='HENAN_POI_DETAIL', keyword=s.get('searchName') or s['name'],
                    source_station_id=s['poiId'], province='河南省', city=s.get('city', ''), district=s.get('district', ''),
                    search_region=s.get('address', ''), source_payload={k: s.get(k) for k in ('address', 'latitude', 'longitude')},
                    _formal_source_key=key)
        bridge.upsert_result(task, ident, s['poiId'], event['device'], event['payload'], event['captured'],
                             event['received'], recovery_key=key if event['platform'] == 'TENCENT' else None)
        with conn:
            conn.execute('DELETE FROM hf_outbox WHERE task_id=?', (ident,))
        written += 1
    return written
