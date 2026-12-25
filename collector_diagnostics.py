"""Station-level explanations for the collector monitor. Clock values are server Unix seconds."""
from collections import defaultdict
import json
import math
import re

from daily_tariff_policy import price_number, seconds
from site_exploration_bridge import IDLE_PILE_STATUSES, BUSY_PILE_STATUSES


QUALITY = ('COMPLETE', 'NO_PILES', 'NO_TARIFF', 'SEPARATE', 'NEITHER')
REASONS = ('UNCLAIMED', 'PRIMARY', 'RETRY', 'CROSS_WAIT', 'CROSS_RUN', 'ENDED')
ACTIVE = ('LEASED', 'RUNNING')
TERMINAL = ('COMPLETED', 'FAILED')
PERIOD = re.compile(r'(\d{1,2}):(\d{2})\s*[-–—~～至]\s*(\d{1,2}):(\d{2})')
UNIFORM = re.compile(r'(?:全时段|全天|各时段|所有时段|任意时段|不分时段)?(?:(?:价格|电价)(?:均|都|完全)?(?:一致|统一|相同)|统一(?:电价|价格|价))')


def obj(value):
    if isinstance(value, str):
        try:
            value = json.loads(value)
        except ValueError:
            return {}
    return value if isinstance(value, dict) else {}


def money(value):
    text = str(value if value is not None else '').strip().lstrip('¥￥').strip()
    text = re.sub(r'\s*(?:元\s*)?[/／]\s*(?:度|kwh)$', '', text, flags=re.I)
    number = price_number(text.removesuffix('元').strip())
    return number is not None and math.isfinite(number)


def valid_period(row):
    if not isinstance(row, dict):
        return False
    text = str(row.get('time') or '').strip().replace('：', ':')
    match = PERIOD.fullmatch(text)
    if match:
        sh, sm, eh, em = map(int, match.groups())
        if sh >= 24 or sm >= 60 or eh > 24 or em >= 60 or (eh == 24 and em) or (sh, sm) == (eh, em):
            return False
    elif text not in ('全天', '全时段', '全天统一价'):
        return False
    return money(row.get('totalPrice')) or (money(row.get('elecFee')) and money(row.get('serviceFee')))


def snapshot_flags(row):
    price = obj(row.get('price_json'))
    tariff = any(valid_period(p) for kind in ('fastPrices', 'slowPrices')
                 for p in (price[kind] if isinstance(price.get(kind), list) else []))
    if not tariff:
        fixed = price.get('uniformPriceConfirmed') is True or UNIFORM.fullmatch(str(price.get('priceTrendTitle') or '').strip())
        tariff = bool(fixed and (money(price.get('currentPrice')) or money(row.get('current_price'))))
    # Totals alone (or all unknown) are not evidence of a pile state.
    piles = int(row.get('pile_idle') or 0) + int(row.get('pile_busy') or 0) > 0
    if row.get('pile_items'):
        statuses = row.get('pile_statuses') or []
        if isinstance(statuses, str):
            try:
                statuses = json.loads(statuses)
            except ValueError:
                statuses = []
        if not isinstance(statuses, list):
            statuses = [statuses]
        piles = any(isinstance(v, str) and v.strip() in IDLE_PILE_STATUSES | BUSY_PILE_STATUSES for v in statuses)
    return (1 if tariff else 0) | (2 if piles else 0)


def quality_by_station(receipts, start, end):
    seen = defaultdict(set)
    for row in receipts:
        if start <= row['received_at'] < end:
            seen[row['source_key']].add(snapshot_flags(row))
    result = {}
    for key, flags in seen.items():
        if 3 in flags:
            result[key] = 'COMPLETE'
        elif 1 in flags and 2 in flags:
            result[key] = 'SEPARATE'
        elif 1 in flags:
            result[key] = 'NO_PILES'
        elif 2 in flags:
            result[key] = 'NO_TARIFF'
        else:
            result[key] = 'NEITHER'
    return result


def utc(column):
    return f"TIMESTAMPDIFF(SECOND,'1970-01-01 00:00:00',{column})"


def read_tasks(cur, scopes, cutoff, day_start, has_cross):
    # Limit completed history by round, using batch_id/round_no, then round_id on tasks.
    # Last hour can span midnight. Older outstanding supplements are intentionally included.
    since = min(day_start, cutoff - 3600)
    cur.execute(f"""SELECT t.source_key,b.scope_key,t.round_no=b.current_round AS current_round,
            r.status AS round_status,t.status,t.attempt,t.max_attempts,t.last_error,t.lease_device_id,
            t.local_task_id,{utc('t.started_at')} AS started,{utc('t.finished_at')} AS finished,
            {utc('t.available_at')} AS available,{utc('t.updated_at')} AS updated,
            t.progress, JSON_UNQUOTE(JSON_EXTRACT(t.result_summary,'$.skipReason')) AS skip_reason
        FROM station_monitor_batch b JOIN station_monitor_round r ON r.batch_id=b.id
        JOIN station_monitor_task t ON t.round_id=r.id AND t.batch_id=b.id
        WHERE b.status='ACTIVE' AND b.scope_key IN (%s,%s) AND r.round_no<=b.current_round
          AND (r.round_no=b.current_round OR r.finished_at>=TIMESTAMPADD(SECOND,%s,'1970-01-01 00:00:00'))""",
                (*scopes, since))
    rows = list(cur.fetchall())
    if has_cross:
        cur.execute("""SELECT t.source_key,b.scope_key,s.target_scope_key,r.round_no=b.current_round AS current_round,
                r.status AS round_status,s.status AS cross_status,s.attempt,s.max_attempts,s.last_error,
                s.reason AS origin_reason,s.lease_device_id,s.local_task_id,s.started_at AS started,
                s.finished_at AS finished,s.available_at AS available,s.updated_at AS updated,s.progress,
                JSON_UNQUOTE(JSON_EXTRACT(s.result_summary,'$.skipReason')) AS skip_reason
            FROM station_monitor_supplement_task s JOIN station_monitor_batch b ON b.id=s.origin_batch_id
            JOIN station_monitor_round r ON r.id=s.origin_round_id AND r.batch_id=b.id
            JOIN station_monitor_task t ON t.local_task_id=s.origin_task_id AND t.round_id=r.id AND t.batch_id=b.id
            WHERE b.status IN ('ACTIVE','DRAINED') AND b.scope_key IN (%s,%s) AND s.target_scope_key IN (%s,%s)
              AND s.reason<>'MOVED_TO_TENCENT'
              AND (s.target_scope_key<>b.scope_key OR s.reason IN ('TX_GAP_1','TX_GAP_2','TX_GAP_3')) AND r.round_no<=b.current_round
              AND (s.status IN (0,1,2) OR s.finished_at>=%s)""", (*scopes, *scopes, since))
        for row in cur.fetchall():
            row['status'] = ('PENDING', 'LEASED', 'RUNNING', 'COMPLETED', 'FAILED')[row['cross_status']]
            rows.append(row)
    for row in rows:
        row['progress'] = obj(row['progress'])
        row['owner'] = scopes[row['scope_key']]
        row['executor'] = (scopes[row['target_scope_key']] if row.get('target_scope_key')
                           else row['progress'].get('_fixedExecutor', row['owner']))
    return rows


def claim_at(row):
    return max(seconds(row.get('started')), seconds(obj(row.get('progress')).get('_monitorClaimAt')))


def failure(row):
    progress = obj(row.get('progress'))
    retry = obj(obj(progress.get('_effectiveResultRetry')).get('summary'))
    msg = row.get('skip_reason') or retry.get('skipReason') or row.get('last_error')
    return str(msg or '')[:180]


FAILURE_LABELS = {
    'LEASE_EXPIRED': '领取后未在租约内上报', 'NO_MATCH': '搜索结果未匹配站点',
    'NO_MATCH_RETRY': '搜索结果未匹配站点', 'NO_VALID_RESULT': '采集结果缺少有效数据',
    'NO_VALID_RESULT_RETRY': '采集结果缺少有效数据', 'MISSING_STATION_DATA': '详情缺少站点数据',
}


def missing_reason(rows, start, cutoff):
    active = [r for r in rows if r.get('current_round') or r.get('target_scope_key')]
    def matches(cross, statuses):
        return any(bool(r.get('target_scope_key')) == cross and r['status'] in statuses for r in active)
    events = [r for r in rows if 0 < claim_at(r) <= cutoff]
    last = max(events, key=lambda r: (claim_at(r), r.get('finished') or 0), default=None)
    errors = [r for r in rows if failure(r) or r.get('origin_reason')]
    last_error = max(errors, key=lambda r: r.get('finished') or r.get('updated') or 0, default={})
    own_failure = failure(last_error)
    message = own_failure or last_error.get('origin_reason') or ''
    # A new pending primary must not obscure the earlier round's open supplement.
    if matches(True, ACTIVE):
        reason = 'CROSS_RUN'
    elif any(not r.get('target_scope_key') and r['status'] in ACTIVE for r in active):
        reason = 'PRIMARY' if any(not r.get('target_scope_key') and r['status'] in ACTIVE and r['attempt'] <= 1
                                  for r in active) else 'RETRY'
    elif matches(True, ('PENDING',)):
        reason = 'CROSS_WAIT'
    elif any(r['status'] == 'PENDING' and r['attempt'] > 0 for r in active):
        reason = 'RETRY'
    elif any(
            start <= claim_at(r) <= cutoff or (r.get('finished') and start <= r['finished'] <= cutoff) for r in rows):
        reason = 'ENDED'
        # A voluntary return also leaves a same-day claim, even before the replacement lease.
        if any(r['status'] == 'PENDING' and r.get('current_round') and start <= claim_at(r) <= cutoff for r in active):
            reason = 'RETRY'
    else:
        reason = 'UNCLAIMED'
    return {'reason': reason, 'lastPlatform': last['executor'] if last else None,
            'lastClaimAt': claim_at(last) if last else None, 'lastFailure': FAILURE_LABELS.get(message, message),
            'failurePlatform': last_error.get('executor' if own_failure else 'owner')}


def phase_events(rows):
    # The first pass ends either at terminal status or when it is first requeued. A renewed lease is not a completion.
    events = {'main': [], 'retry': []}
    for row in rows:
        progress = obj(row.get('progress'))
        first_end = seconds(progress.get('_monitorFirstEnd'))
        if first_end:
            events['main'].append(first_end)
        if row['status'] in TERMINAL and row.get('finished'):
            stage = 'retry' if row['attempt'] > 1 else 'main'
            if stage != 'main' or not first_end:
                events[stage].append(row['finished'])
    return events


def phase_report(rows, cutoff):
    current = [r for r in rows if r.get('current_round') and not r.get('target_scope_key')]
    result = {}
    samples = phase_events([r for r in rows if not r.get('target_scope_key')])
    current_ends = phase_events(current)
    eta = [0, 0]
    enough = True
    for phase in ('main', 'retry'):
        waiting = sum(r['status'] == 'PENDING' and (r['attempt'] > 0) == (phase == 'retry') for r in current)
        running = sum(r['status'] in ACTIVE and (r['attempt'] > 1) == (phase == 'retry') for r in current)
        starts = ([r['started'] for r in current if r.get('started')] if phase == 'main' else
                  [seconds(obj(r.get('progress')).get('_monitorRetryAt')) for r in current])
        starts = [s for s in starts if s and s <= cutoff]
        end = cutoff if running or waiting else max(current_ends[phase], default=0)
        elapsed = end - min(starts) if starts and end >= min(starts) else None
        if phase == 'main' and not (running or waiting) and any(
                r['attempt'] > 1 and not obj(r.get('progress')).get('_monitorFirstEnd') for r in current):
            elapsed = None  # A legacy retry has no timestamp for the end of its first pass.
        recent = [s for s in samples[phase] if cutoff - 3600 <= s <= cutoff]
        remaining = waiting + running
        if remaining:
            # Two trailing windows measure throughput including waits and parallel devices.
            short_count = sum(s >= cutoff - 1800 for s in recent)
            if len(recent) < 3 or short_count < 2 or max(recent, default=0) < cutoff - 900:
                enough = False
            else:
                durations = [3600 * remaining / len(recent), 1800 * remaining / short_count]
                eta[0] += min(durations) * .8
                eta[1] += max(durations) * 1.25
        result[phase] = {'pending': waiting, 'running': running, 'remaining': remaining,
                         'elapsedSeconds': elapsed, 'samples60': len(recent)}
    remaining = sum(result[k]['remaining'] for k in ('main', 'retry'))
    cross = [r for r in rows if r.get('target_scope_key') and r['status'] in ('PENDING', *ACTIVE)]
    result.update(remaining=remaining, currentCross=sum(bool(r.get('current_round')) for r in cross),
                  previousCross=sum(not r.get('current_round') for r in cross),
                  estimate=[cutoff + max(60, math.ceil(n / 60) * 60) for n in eta] if enough and remaining else None,
                  estimateState='WAIT_ROUND' if not current else 'DONE' if not remaining else 'ESTIMATE' if enough else 'LOW_SAMPLE')
    return result


def summarize_tasks(rows, scopes, cutoff):
    by_station = defaultdict(list)
    by_owner = defaultdict(list)
    claimable = defaultdict(list)
    for row in rows:
        by_station[row['source_key']].append(row)
        by_owner[row['owner']].append(row)
        current = row.get('current_round') and row.get('round_status') == 'RUNNING'
        if row.get('target_scope_key'):
            eligible = row.get('round_status') in ('RUNNING', 'COMPLETED') and row['attempt'] == 0
        else:
            eligible = current and row['attempt'] < row['max_attempts']
        if eligible and row['status'] == 'PENDING' and row['available'] <= cutoff:
            claimable[row['executor']].append(row['available'])
    return (by_station, {p: phase_report(by_owner[p], cutoff) for p in scopes.values()},
            {p: min(claimable[p], default=None) for p in scopes.values()})
