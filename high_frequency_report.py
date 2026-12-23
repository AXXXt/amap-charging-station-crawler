"""On-demand round summaries. The model sees counters, not the roster or raw results."""
from collections import defaultdict
from datetime import datetime
import json
import os
from threading import Lock
import time

from fastapi import HTTPException
from pydantic import BaseModel, Field
import requests

from daily_tariff_policy import BEIJING

URL = 'https://vip.moma.cmecloud.cn/v1/chat/completions'
MODEL = 'deepseek-v4.1-flash-1017'
_PROMPT = ('你是重卡充电站运营分析员。只用输入的匿名统计，先解读电价和服务费，再提出具体核查建议。'
           '用简明中文写三至四句，不超过230字，不加标题、表格或Markdown。价格单位为元/度。'
           '区分日内时段差、同一时点的站间价差与相邻轮次同站价格变化；有分项依据才判断主要来自电费还是服务费。'
           '以本轮开始时间匹配价表，非实付；分时范围不是实时价，复用不等于新报价，不把跨时段、站间差异说成调价。'
           '缺少分项、无可比样本时说明限制，不能当作零或持平。不臆测原因、成本、利润、站名或趋势。'
           '待采、已停止和仅留入库记录不算采集失败。空闲变化仅限同站同容量，零空闲不等于故障。不要建议自动启停。')
_gate = Lock()
_cache = {}


class ReportRequest(BaseModel, extra='forbid'):
    number: int = Field(strict=True, gt=0)
    startedAt: int = Field(strict=True, gt=0)


def _summary(current, previous, names):
    jobs = current['jobs']
    values = list(jobs.values())
    piles = {poi: j['piles'] for poi, j in jobs.items() if j.get('piles')}
    prices = [j['tariff'] for j in values if j.get('tariff')]
    ranges = [p for p in prices if p.get('low') is not None and p.get('high') is not None]
    complete = sum(j['status'] == 'COMPLETE' for j in values)
    active = sum(bool(j.get('stage')) for j in values)
    stopped = sum(j['status'] == 'STOPPED' for j in values)
    gaps = {poi: j for poi, j in jobs.items() if j['status'] in ('PARTIAL', 'FAILED')}
    filled = sum(any((j.get(k) or {}).get('platform') in ('TENCENT', 'AMAP') for k in ('piles', 'tariff'))
                 for j in values)
    reused = sum(bool(p.get('reused')) for p in prices)
    idle = sum(p['idle'] for p in piles.values())
    total = sum(p['total'] for p in piles.values())
    full = [names.get(poi, '未命名站') for poi, p in piles.items() if not p['idle']]
    archived = current.get('archivedOnly')
    status = ('仅入库记录' if archived else '已停止' if current.get('stopped') else
              '已结束' if current.get('finishedAt') else '进行中')
    facts = {'状态': status, '有记录站数' if archived else '任务站数': len(jobs), '齐全站数': complete,
             '待采或采集中站数': active, '停止站数': stopped, '处理结束仍缺项站数': len(gaps),
             '补采有贡献站数': filled, '电价有效站数': len(prices), '电价复用站数': reused, '枪数有效站数': len(piles)}
    if gaps:
        facts.update({'终态缺枪数站数': sum(not j.get('piles') for j in gaps.values()),
                      '终态缺电价站数': sum(not j.get('tariff') for j in gaps.values())})
    if archived:
        lines = [f'仅含可追溯的 {len(jobs)} 站入库记录，{complete} 站两项齐全。不能据此推断整轮完成率或失败数。']
    else:
        parts = [f'{len(jobs)} 站中，{complete} 站两项齐全']
        for count, label in ((active, '待采或采集中'), (len(gaps), '处理结束仍缺项'), (stopped, '已停止')):
            if count:
                parts.append(f'{count} 站{label}')
        lines = ['，'.join(parts) + '。']
    lines.append(f'腾讯或高德补回有效数据 {filled} 站。分时电价有效 {len(prices)} 站，其中复用 {reused} 站。')
    if ranges:
        low, high = min(p['low'] for p in ranges), max(p['high'] for p in ranges)
        facts['各时段总价区间（元/度）'] = [low, high]
        span = f'{low:g} 至 {high:g}' if low != high else f'{low:g}'
        lines.append(f'{len(ranges)} 站可读取分时总价，范围为 {span} 元/度。')
    if piles and total:
        facts.update({'空闲枪数': idle, '总枪数': total, '零空闲站数': len(full)})
        lines.append(f'{len(piles)} 站回传枪数，空闲 {idle} / {total} 把，空闲率 {idle / total:.1%}。')
    else:
        lines.append('尚无有效枪数，暂不计算空闲率。')
    if previous:
        changes = []
        for poi, p in piles.items():
            old = previous['jobs'].get(poi, {}).get('piles')
            if old and p['total'] == old['total']:
                changes.append((p['idle'] - old['idle'], names.get(poi, '未命名站')))
        if changes:
            delta = sum(d for d, _ in changes)
            facts.update({'与上轮同站同容量站数': len(changes), '可比站空闲枪数净变化': delta})
            change = ('增加' if delta > 0 else '减少') + f' {abs(delta)} 把' if delta else '持平'
            text = f'较上轮，{len(changes)} 个同容量可比站合计空闲枪数{change}。'
            diff, name = min(changes)
            if diff < 0 and len(changes) > 1:
                text += f'其中「{name}」减少 {abs(diff)} 把。'
            lines.append(text)
        elif piles:
            lines.append('与上轮没有同站同容量样本，不计算变化。')
    if full:
        lines.append('零空闲：' + '、'.join(full) + '。')
    for poi, job in gaps.items():
        missing = '、'.join(label for k, label in (('piles', '枪数'), ('tariff', '分时电价')) if not job.get(k))
        lines.append(f'待核查：{names.get(poi, "未命名站")}（缺{missing}）。')
    return status, facts, '\n'.join(lines)


_PLATFORMS = {'BAIDU': '百度', 'AMAP': '高德', 'TENCENT': '腾讯'}


def _money(number):
    # Preserve sub-cent changes while keeping at least two decimal places.
    return f'{number:.2f}' if number == round(number, 2) else f'{number:.6f}'.rstrip('0')


def _split(rate):
    if rate.get('elecFee') is None or rate.get('serviceFee') is None:
        return '分项不全'
    # The collection policy tolerates rounding, but do not attribute an unexplained cent.
    if round(rate['elecFee'] + rate['serviceFee'] - rate['totalPrice'], 6):
        return '分项与总价不符'
    return ''


def _difference(a, b):
    """Explain the signed difference, without assigning unexplained amounts to a fee."""
    delta = round(a['totalPrice'] - b['totalPrice'], 6)

    def describe(label, number):
        return label + (('高 ' if number > 0 else '低 ') + _money(abs(number)) if number else '持平')

    text = describe('总价', delta)
    if _split(a) or _split(b):
        return delta, text + '，分项不足以归因', '无法归因'
    elec = round(a['elecFee'] - b['elecFee'], 6)
    service = round(a['serviceFee'] - b['serviceFee'], 6)
    text += '，' + describe('电费', elec) + '、' + describe('服务费', service)
    if not delta:
        return delta, text, '两项相抵' if service else '两项持平'
    driver = ('电费和服务费各占一半' if abs(elec) == abs(service) else
              '服务费' if abs(service) > abs(elec) else '电费')
    return delta, text, driver


def _compare(tariff, kind, rate, old):
    if tariff.get('reused'):
        return None, '本轮复用，不判涨跌', None
    prior = old.get('rates', {}).get(kind)
    if not prior or tariff.get('platform') != old.get('platform'):
        return None, '无同平台同类型记录', None
    if rate['period'] != prior['period']:
        return None, '时段不同，不判涨跌', None
    if tariff['at'] <= old['at']:
        return None, '无更新报价', None
    delta, text, driver = _difference(rate, prior)
    if old.get('reused'):
        text += '（上轮为复用）'
    return delta, text, driver


def _pricing(current, previous, centers, names):
    """Compare only like-for-like posted rates. Keep names and details local."""
    when = datetime.fromtimestamp(current['startedAt'], BEIJING).strftime('%m/%d %H:%M')
    members = defaultdict(list)
    for center in centers:
        for station in center['competitors'] + center['excluded']:
            members[station['poiId']].append(center.get('id'))
    rows, changes, swings, groups = [], [], [], defaultdict(list)
    old_jobs = previous['jobs'] if previous else {}
    matched = ambiguous = 0
    for poi, job in current['jobs'].items():
        tariff = job.get('tariff') or {}
        rates = tariff.get('rates') or {}
        matched += bool(rates)
        ambiguous += bool(tariff.get('ambiguous'))
        old = old_jobs.get(poi, {}).get('tariff') or {}
        name = names.get(poi, '未命名站')
        swing = tariff.get('swing')
        if swing:
            delta, text, driver = _difference(swing['high'], swing['low'])
            swings.append((delta, name, swing, text, driver))
        for kind, rate in rates.items():
            delta, text, driver = _compare(tariff, kind, rate, old)
            source = _PLATFORMS.get(tariff['platform'], '未知')
            row = dict(rate, station=name, kind=kind, source=source + (' · 复用' if tariff.get('reused') else ''),
                       issue=_split(rate), change=text)
            rows.append(row)
            if delta is not None:
                changes.append((delta, name, kind, text, driver))
            if kind != '未分类':
                for center in job.get('centerIds') or members[poi]:
                    groups[center, kind, source].append(row)

    stats = {'匹配站数': matched, '站点与充电类型组合数': len(rows), '分项完整且相符条数': sum(not r['issue'] for r in rows)}
    lines = []
    if not rows:
        lines.append('本轮未取得适用于该时点的明确分时明细，不能判断电费、服务费或总价变化。')
    else:
        parts = []
        for field, label in (('elecFee', '电费'), ('serviceFee', '服务费'), ('totalPrice', '总价')):
            values = [r[field] for r in rows if r[field] is not None and (field == 'totalPrice' or not r['issue'])]
            if values:
                lo, hi = min(values), max(values)
                stats[label + '范围'] = [lo, hi]
                parts.append(label + ' ' + (_money(lo) if lo == hi else f'{_money(lo)}–{_money(hi)}'))
        lines.append(f'{matched} 站匹配该时点：' + '，'.join(parts) + ' 元/度。')
    if ambiguous:
        lines.append(f'{ambiguous} 站有重叠报价，已排除有歧义的时段。')
    incomplete = len(rows) - stats['分项完整且相符条数']
    if incomplete:
        lines.append(f'{incomplete} 条分项不齐或与总价不符，仅采用总价，不推算电费或服务费。')

    # Only highlight the largest spread within a single catchment, type and platform.
    spreads = []
    for (_, kind, source), group in groups.items():
        if len(group) > 1:
            low, *_, high = sorted(group, key=lambda row: row['totalPrice'])
            delta, text, driver = _difference(high, low)
            spreads.append((delta, kind, source, high, low, text, driver))
    if spreads:
        delta, kind, source, high, low, text, driver = max(spreads, key=lambda x: x[0])
        stats['同区域同端同类型最大站间总价差'] = delta
        if delta:
            stats['最大站间价差主因'] = driver
            reason = '，价差主要来自' + driver if driver in ('电费', '服务费') else ''
            lines.append(f'同组最大价差（{source}·{kind}）：「{high["station"]}」比「{low["station"]}」{text}{reason}。')
        else:
            lines.append('同一周边组、同平台且同充电类型的可比站点总价一致。')
    elif rows:
        lines.append('同一周边组内暂无同平台、同充电类型的站间可比样本。')

    if swings:
        delta, name, swing, text, driver = max(swings, key=lambda x: x[0])
        stats.update({'完整价表最大单站日内时段差': delta, '日内最大价差主因': driver})
        lines.append(f'日内价差最大：「{name}」{swing["kind"]} {swing["high"]["period"]} 比 {swing["low"]["period"]} {text}。')

    if changes:
        up = sum(d > 0 for d, *_ in changes)
        down = sum(d < 0 for d, *_ in changes)
        flat = len(changes) - up - down
        stats['上轮同站同端同类型同时段对比'] = dict(上涨=up, 下降=down, 持平=flat)
        lines.append(f'较上轮，{len(changes)} 条报价的站点、平台、充电类型和时段均相同，总价 {up} 涨、{down} 降、{flat} 平。')
        offset = sum(item[-1] == '两项相抵' for item in changes)
        if offset:
            stats['总价持平且分项变动相抵条数'] = offset
            lines.append(f'其中 {offset} 条总价持平，但电费与服务费反向变化、金额相抵。')
        delta, name, kind, text, driver = max(changes, key=lambda item: abs(item[0]))
        if delta:
            stats.update({'最大单条总价变化（有符号）': delta, '最大变化主因': driver})
            reason = '，主要来自' + driver if driver in ('电费', '服务费') else ''
            lines.append(f'变化最大：「{name}」{kind}{text}{reason}。')
    elif rows:
        lines.append('没有可与上轮直接比较的新报价，暂不判断涨跌。')
    return dict(asOf=when, summary='\n'.join(lines), rows=rows), stats


def _interpret(facts):
    key = os.environ.get('HF_REPORT_API_KEY', '').strip()
    if not key:
        return '', '未配置模型密钥，已生成本地统计。'
    prompt = json.dumps(facts, ensure_ascii=False, sort_keys=True)
    # Bound duplicate costs and concurrent upstream calls per process. No DB locks here.
    if not _gate.acquire(blocking=False):
        return '', '模型正在处理其他报告，已生成本地统计。可稍后重试。'
    try:
        now = time.monotonic()
        cached = _cache.get(prompt)
        if cached and now - cached[0] < 600:
            return cached[1], ''
        response = requests.post(URL, headers={'Authorization': 'Bearer ' + key},
            json={'model': MODEL, 'messages': [{'role': 'system', 'content': _PROMPT},
                                               {'role': 'user', 'content': prompt}],
                  'stream': False, 'max_tokens': 1200, 'temperature': 0.2},
            timeout=(4, 25), allow_redirects=False)
        if response.status_code != 200:
            raise ValueError('upstream status')
        choice = response.json()['choices'][0]
        text = choice['message']['content']
        if (choice.get('finish_reason') == 'length' or not isinstance(text, str) or not text.strip()
                or len(text) > 1500 or key in text or '<think>' in text or '</think>' in text):
            raise ValueError('unusable model output')
        if len(_cache) >= 48:
            _cache.pop(next(iter(_cache)))
        _cache[prompt] = (now, text.strip())
        return text.strip(), ''
    except (requests.RequestException, ValueError, KeyError, IndexError, TypeError, AttributeError):
        # Do not forward upstream bodies, headers or exception details to the browser.
        return '', '模型暂不可用，已生成本地统计。可稍后重试。'
    finally:
        _gate.release()


def generate(data, request):
    rounds = [data['round'], *data.get('history', [])]
    current = next((r for r in rounds if (r['number'], r.get('startedAt')) == (request.number, request.startedAt)), None)
    if not current or not current['jobs']:
        raise HTTPException(409, 'HF_ROUND_UNAVAILABLE')
    previous = next((r for r in rounds if r['number'] == request.number - 1), None)
    names = {s['poiId']: s['name'] for c in data['centers'] for s in c['competitors'] + c['excluded']}
    status, facts, summary = _summary(current, previous, names)
    pricing, facts['轮次开始时适用的价表（元/度）'] = _pricing(current, previous, data['centers'], names)
    analysis, notice = _interpret(facts)
    return dict(number=request.number, startedAt=request.startedAt, asOf=data['checkedAt'], status=status,
                summary=summary, pricing=pricing, analysis=analysis, model=MODEL if analysis else None, notice=notice)
