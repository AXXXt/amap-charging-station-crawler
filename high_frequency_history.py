"""Small, read-only projections for the high-frequency monitor, never scheduler input."""
from contextlib import closing
from functools import lru_cache
import math
import re
import time

import pymysql

import collector_competitors
import collector_diagnostics
import daily_tariff_policy
from site_exploration_bridge import quote_identifier
import tencent_recovery

LIMIT = 12
_TASK = re.compile(r'HF-(BAIDU|TENCENT|AMAP)-(\d{4,15})-(\d{10})')


def visible_jobs(state):
    # In particular: no recursively nested history, device IDs, leases or receipts.
    fields = ('stage', 'status', 'attempts', 'missing', 'tariff', 'piles', 'centerIds')
    return {poi: {k: job.get(k) for k in fields} for poi, job in state['jobs'].items()
            if not job.get('withdrawn')}


def snapshot(state):
    return dict({k: state.get(k) for k in ('number', 'startedAt', 'finishedAt', 'stopped')},
                jobs=visible_jobs(state))


def _price(value):
    text = str('' if value is None else value).strip().lstrip('¥￥').strip()
    text = re.sub(r'\s*(?:元\s*)?[/／]\s*(?:度|kwh)$', '', text, flags=re.I)
    number = daily_tariff_policy.price_number(text.removesuffix('元').strip())
    return round(number, 6) if number is not None and math.isfinite(number) else None


def _period(label):
    # valid_period has already rejected malformed hours, minutes and non-period labels.
    match = collector_diagnostics.PERIOD.fullmatch(label.strip().replace('：', ':'))
    if not match:
        return 0, 1440, '全天'
    sh, sm, eh, em = map(int, match.groups())
    start, end = sh * 60 + sm, eh * 60 + em
    if end == 1439:  # Same end-of-day convention as daily_tariff_policy.complete_periods.
        end = 1440
    slot = '全天' if start == 0 and end == 1440 else f'{sh:02d}:{sm:02d}–{end // 60:02d}:{end % 60:02d}'
    return start, end, slot


def _groups(payload):
    groups = payload.get('tencentPriceGroups')
    if isinstance(groups, dict) and groups:
        # Tencent also mirrors superchargers / unknown groups into fastPrices.
        # Do not count those twice or compare them with ordinary fast charging.
        for name in ('快充价格', '慢充价格', '超充价格', '未分类'):
            if name in groups:
                yield name.removesuffix('价格'), groups[name]
    else:
        yield '快充', payload.get('fastPrices')
        yield '慢充', payload.get('slowPrices')


def tariff(payload, platform, stamp, started_at=None):
    """Keep only ranges and one unambiguous rate per kind at the round's Beijing minute."""
    day, second = divmod((started_at or stamp) + 8 * 3600, 86400)
    same_day = day == (stamp + 8 * 3600) // 86400
    values, rates = [], {}
    minute, widest = second // 60, 0
    result = dict(platform=platform, at=stamp, reused=payload.get('priceScheduleMode') == 'REUSED')
    for kind, rows in _groups(payload):
        matches, schedule = [], []
        for entry in rows if isinstance(rows, list) else []:
            if not collector_diagnostics.valid_period(entry):
                continue
            total, elec, service = (_price(entry.get(k)) for k in ('totalPrice', 'elecFee', 'serviceFee'))
            if total is None and elec is not None and service is not None:
                total = round(elec + service, 6)
            if total is None or not math.isfinite(total):
                continue
            values.append(total)
            start, end, period = _period(entry['time'])
            rate = dict(period=period, totalPrice=total, elecFee=elec, serviceFee=service)
            schedule.append(rate)
            applies = start <= minute < end if start < end else minute >= start or minute < end
            if same_day and applies:
                matches.append(rate)
        if matches and all(row == matches[0] for row in matches):
            rates[kind] = matches[0]
            # A partial schedule cannot establish the day's cheapest or priciest period.
            if len(schedule) > 1 and daily_tariff_policy.complete_periods(rows):
                low, *_, high = sorted(schedule, key=lambda r: r['totalPrice'])
                spread = round(high['totalPrice'] - low['totalPrice'], 6)
                if spread > widest:
                    widest = spread
                    result['swing'] = dict(kind=kind, low=low, high=high)
        elif matches:
            result['ambiguous'] = True
    if not values and (payload.get('uniformPriceConfirmed') is True or
                       collector_diagnostics.UNIFORM.fullmatch(str(payload.get('priceTrendTitle') or '').strip())):
        price = _price(payload.get('currentPrice'))
        if price is not None:
            values.append(price)
            if same_day:
                rates['未分类'] = dict(period='全天', totalPrice=price, elecFee=None, serviceFee=None)
    if values:
        result.update(low=min(values), high=max(values))
    if rates:
        result['rates'] = rates
    return result


def _recover(rows, owners, before, earliest):
    # Older releases kept only successful field writes. An absent row says nothing
    # about the original roster, end time, failures or attempts for that round.
    found = {}
    for row in rows:
        match = _TASK.fullmatch(str(row.get('task_id') or ''))
        poi = owners.get(row['source_key'])
        if not match or not poi:
            continue
        platform, serial, start = match.groups()
        number, index = divmod(int(serial), 1000)
        start, captured = int(start), int(row['captured_at'])
        if not (index and earliest <= number < before['number'] and start < before['startedAt']
                and start - 60 <= captured <= before['startedAt'] + 60):
            continue
        flags = tencent_recovery.observed(row)
        if not flags:
            continue
        if number not in found or start > found[number]['startedAt']:
            found[number] = dict(number=number, startedAt=start, archivedOnly=True, jobs={})
        if found[number]['startedAt'] != start:
            continue
        job = found[number]['jobs'].setdefault(poi, dict(status='RECORDED', stage=None))
        if flags & tencent_recovery.PILES and 'piles' not in job:
            job['piles'] = dict(platform=platform, at=captured, idle=int(row['pile_idle']), total=int(row['pile_total']))
        if flags & tencent_recovery.TARIFF and 'tariff' not in job:
            payload = collector_diagnostics.obj(row['price_json'])
            stamp = daily_tariff_policy.seconds(payload.get('priceScheduleCapturedAt')) or captured
            if not 0 < stamp <= captured + 60:
                stamp = captured
            if not collector_diagnostics.money(payload.get('currentPrice')):
                payload = dict(payload, currentPrice=row.get('current_price'))
            job['tariff'] = tariff(payload, platform, stamp, start)
        if 'piles' in job and 'tariff' in job:
            job['status'] = 'COMPLETE'
    return [found[n] for n in sorted(found, reverse=True)]


@lru_cache(maxsize=4)
def _legacy(connect, table, pairs, number, started, earliest, cache_window):
    # Bounded indexed reads while the new archive fills up, not on each 5s poll.
    table = quote_identifier(table, 'dynamic history table')
    query = f'''(SELECT h.source_key,h.task_id,h.captured_at,{tencent_recovery.FIELDS}
                 FROM {table} h WHERE h.source_key=%s AND h.captured_at BETWEEN %s AND %s
                   AND h.task_id LIKE 'HF-%%' ORDER BY h.captured_at DESC,h.id DESC LIMIT 36)'''
    try:
        with closing(connect()) as conn, conn.cursor() as cursor:
            args = [v for key, _ in pairs for v in (key, started - 86400, started + 60)]
            cursor.execute(' UNION ALL '.join([query] * len(pairs)), args)
            return _recover(cursor.fetchall(), dict(pairs), dict(number=number, startedAt=started), earliest)
    except (pymysql.MySQLError, OSError, ValueError, TypeError, KeyError):
        # Failure must never break the live view or discard complete snapshots.
        return None


def recent(current, history, roster, connect, table):
    oldest = history[-1] if history else current
    if not connect or len(history) >= LIMIT or oldest['number'] <= 1:
        return history, True
    pairs = tuple(sorted({(key, s['poiId']) for c in roster['centers'] for s in c['competitors'] + c['excluded']
                          for key in collector_competitors.source_keys(s)}))
    if not pairs:
        return history, True
    older = _legacy(connect, table, pairs, oldest['number'], oldest['startedAt'],
                    max(1, current['number'] - LIMIT), int(time.monotonic() // 120))
    return (history + (older or []))[:LIMIT], older is not None
