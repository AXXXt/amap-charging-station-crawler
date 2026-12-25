'use strict';

const $ = id => document.getElementById(id);
const endpoint = '/api/v1/collector-monitor';
const pageParams = new URLSearchParams(location.search);
const previewMode = pageParams.get('preview') === '1';
const demoMode = previewMode && pageParams.get('demo') === '1';
const platformNames = { BAIDU: '百度', AMAP: '高德' };
const reasonNames = { UNCLAIMED: '今日尚未领取', PRIMARY: '主任务采集中', RETRY: '本端重试', CROSS_WAIT: '跨端待领取', CROSS_RUN: '跨端采集中', ENDED: '已结束仍未入库' };
const qualityNames = { COMPLETE: '电价和桩状态齐全', NO_PILES: '缺桩状态', NO_TARIFF: '缺有效电价', SEPARATE: '两项在不同记录', NEITHER: '两项均缺' };
const effectNames = { WAITING: '更名后待领取', RUNNING: '更名后执行中', NO_RECEIPT: '已尝试，尚未入库', RECOVERED: '已恢复入库' };
const outcomeNames = {
  REQUESTED: '等待结果', NO_ACTION: '未执行恢复', REJECTED: '校验未通过',
  RESUMED: '恢复续采', NEEDS_REVIEW: '恢复未完成', CANCELLED: '已取消',
};
const stageNames = {
  OPEN_MAP: '打开地图', SEARCH_INPUT: '打开搜索输入框', SEARCH: '搜索站点',
  OPEN_DETAIL: '打开详情', READ_DETAIL: '读取详情', PRICE: '读取电价',
};
const causeNames = { POPUP: '检测到弹窗', UNEXPECTED_PAGE: '页面异常', STAGE_TIMEOUT: '阶段超时' };
const actionNames = { PAUSE_AND_BACK: '返回上一页', PAUSE_AND_CLOSE_OVERLAY: '关闭遮挡弹窗', CLICK_NODE: '点击关闭节点', NONE: '无需操作' };
const modelNames = {
  PENDING: '等待响应', DECISION: '收到可解析建议', HTTP_ERROR: '接口返回错误', NETWORK_ERROR: '网络请求失败',
  INVALID_RESPONSE: '建议格式或内容校验失败', TIMEOUT: '模型请求超时', CANCELLED: '模型请求已取消',
};
const digitFormat = new Intl.NumberFormat('zh-CN');
const compactUsage = new Intl.NumberFormat('zh-CN', { notation: 'compact', maximumFractionDigits: 1 });
const timeZone = 'Asia/Shanghai';
const clock = new Intl.DateTimeFormat('zh-CN', { timeZone, hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' });
const minutes = new Intl.DateTimeFormat('zh-CN', { timeZone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23' });
const date = new Intl.DateTimeFormat('zh-CN', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' });
const roundTime = new Intl.DateTimeFormat('zh-CN', { timeZone, month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' });
const digits = value => value == null ? '—' : digitFormat.format(value);
const at = (value, formatter = clock) => value ? formatter.format(value * 1000) : '—';
const element = (tag, text, className = '') => {
  const item = document.createElement(tag);
  if (text != null) item.textContent = text;
  if (className) item.className = className;
  return item;
};
const setText = (id, value) => { $(id).textContent = value; };
const measure = (record, window) => record?.windows?.[window];
const ratePerHour = (snapshots, durationMinutes) => snapshots == null ? null : snapshots * (60 / durationMinutes);
const trendBinMinutes = 5;
const trendSeries = [
  { key: 'total', color: '--ink', width: 2.6, dash: [] },
  { key: 'BAIDU', color: '--accent', width: 2, dash: [] },
  { key: 'AMAP', color: '--secondary', width: 2, dash: [5, 4] },
];
const modelErrors = new Set(['HTTP_ERROR', 'NETWORK_ERROR', 'INVALID_RESPONSE', 'TIMEOUT']);

let key = '';
let snapshot = null;
let connected = false;
let intervalMinutes = 30;
let fetchNumber = 0;
let olderEvents = [];
let nextBefore = null;
let stopRequestId = null;
let sendingStop = false;
let chartIndex = null;
let chartPlot = null;
let selectedUsageDate = null;
let failure = false;
let interactionNotice = '';
const deviceRequests = new Map();
const deviceFeedback = new Map();
const modes = { BAIDU: '设备调度', AMAP: '重点站点详情采集' };
const newRequestId = () => `web-${Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('')}`;

function message(id, value) {
  setText(id, value || '');
  $(id).hidden = !value;
}

async function request(path, { method = 'GET', body, providedKey = key, timeout } = {}) {
  const headers = providedKey ? { 'X-Collector-Monitor-Key': providedKey } : {};
  if (body) headers['Content-Type'] = 'application/json';
  const url = new URL(endpoint + path, location.origin);
  if (demoMode && method === 'GET') url.searchParams.set('demo', '1');
  const response = await fetch(url, {
    method, headers, body: body ? JSON.stringify(body) : undefined, cache: 'no-store',
    signal: AbortSignal.timeout(timeout ?? (method === 'POST' ? 22000 : 17000)),
  });
  const result = await response.json().catch(() => ({}));
  if (!response.ok) throw Object.assign(new Error(result.detail), { status: response.status });
  return result;
}

function eventParams(before = null) {
  const params = new URLSearchParams();
  params.set('log_days', $('days-filter').value);
  if ($('outcome-filter').value) params.set('outcome', $('outcome-filter').value);
  if ($('device-filter').value) params.set('device_id', $('device-filter').value);
  if (before != null) params.set('before', before);
  return `?${params}`;
}

function showAuth() {
  message('auth-error', '');
  if (!$('auth-dialog').open) $('auth-dialog').showModal();
  $('monitor-key').focus();
}

const txStates = { PENDING: '待领取', RUNNING: '采集中', COMPLETE: '已补齐', PARTIAL: '部分补回', FAILED: '未补回', COVERED: '其他端已补齐' };
const txFields = ['无', '分时电价', '电桩状态', '两项均缺'];
const txReasons = { GAP: '数据缺项', FAILED: '原任务失败', NO_MATCH: '未匹配' };
const txOutcomes = { NO_MATCH: '未匹配', SKIP_GENERIC: '站名过泛', RETRY_EXHAUSTED: '已重试', ERROR: '采集异常', OK: '未通过校验', PARTIAL: '数据不完整' };
let txPage = 1, txRequest = 0, txLoading = false;

function clearTencent(text) {
  txRequest++; txLoading = false;
  $('tx-body').replaceChildren(); $('tx-counts').replaceChildren();
  $('tx-filter').disabled = $('tx-rows').hidden = $('tx-counts').hidden = true;
  message('tx-note', text);
}

function showTencent(data) {
  const counts = $('tx-counts');
  counts.replaceChildren();
  for (const [status, label] of Object.entries(txStates)) {
    const item = element('div'); item.dataset.status = status;
    item.append(element('span', label), element('strong', digits(data.counts[status] || 0)));
    counts.append(item);
  }
  $('tx-filter').disabled = counts.hidden = false;
  $('tx-rows').hidden = !data.rows.length;
  const stale = data.scannedAt && data.now - data.scannedAt > 120;
  const notice = !data.scannedAt ? '等待正式批次首次检查' : stale ? `队列检查已延迟，上次检查 ${at(data.scannedAt, roundTime)}` : '';
  message('tx-note', notice || (!data.rows.length ? '当前没有符合条件的补采任务' : ''));
  const body = $('tx-body'); body.replaceChildren();
  for (const row of data.rows) {
    const tr = element('tr'); tr.dataset.status = row.status;
    const cell = (text, label) => {
      const td = element('td', text); td.dataset.label = label; tr.append(td); return td;
    };
    const name = cell(row.name, '任务站点');
    if (row.matchedName && row.matchedName !== row.name) name.append(element('small', `腾讯：${row.matchedName}`));
    const route = row.afterTencent ? '百度 → 腾讯 → 高德'
      : [row.platform, row.crossPlatform].filter(Boolean).map(key => platformNames[key]).concat('腾讯').join(' → ');
    cell(route, '来源').append(element('small', `批次 ${row.batch} / 第 ${row.roundNo} 轮`));
    const reason = row.crossPlatform && !row.afterTencent ? (row.reason === 'NO_MATCH' ? '跨端未匹配' :
      row.crossStatus === 4 ? '跨端失败' : '跨端未补齐') : txReasons[row.reason];
    cell(reason, '转入原因').append(element('small', txFields[row.missing]));
    const state = cell(txStates[row.status], '进度');
    if (row.status === 'FAILED') state.append(element('small', txOutcomes[row.outcome] || '无有效回传'));
    if (row.status === 'PARTIAL') state.append(element('small', `已补${txFields[row.filled]}`));
    const gap = cell(txFields[row.afterTencent && row.crossStatus === 3 ? 0 : row.remaining], '仍缺');
    if (row.afterTencent) gap.append(element('small', ['高德待领取', '高德已领取', '高德采集中', '高德已补齐', '高德未补齐'][row.crossStatus]));
    cell(row.device?.slice(-6) || '—', '设备尾号');
    cell(at(row.updatedAt, roundTime), '更新于'); body.append(tr);
  }
  txPage = data.page;
  setText('tx-page', `共 ${digits(data.total)} 个任务 · 第 ${txPage} / ${data.pages} 页 · 检查于 ${at(data.scannedAt)}`);
  $('tx-prev').disabled = txPage <= 1;
  $('tx-next').disabled = txPage >= data.pages;
}

async function loadTencent(page = txPage, automatic = false) {
  if (!connected || !snapshot || (automatic && txLoading)) return;
  const serial = ++txRequest;
  txLoading = true;
  try {
    const params = new URLSearchParams({ page, status: $('tx-filter').value });
    const data = await request(`/tencent?${params}`);
    if (serial === txRequest && connected) showTencent(data);
  } catch (error) {
    if (serial !== txRequest || !connected) return;
    clearTencent(error.message === 'TENCENT_DISABLED' || error.status === 404 ? '腾讯补采服务尚未启用' : '腾讯补采暂不可用，等待下次刷新');
  } finally {
    if (serial === txRequest) txLoading = false;
  }
}
$('tx-filter').addEventListener('change', () => loadTencent(1));
$('tx-prev').addEventListener('click', () => loadTencent(txPage - 1));
$('tx-next').addEventListener('click', () => loadTencent(txPage + 1));

function apply(result, automatic = false) {
  const lastCheck = snapshot?.operations?.checkedAt;
  const currentCheck = result.operations?.checkedAt;
  if ($('days-filter').value === '1' && at(lastCheck, date) !== at(currentCheck, date)) olderEvents = [];
  snapshot = result;
  connected = true;
  failure = false;
  render();
  loadTencent(txPage, true);
  if (isOutstandingPage()) loadOutstanding();
  if (isCompetitorPage()) loadCompetitors(automatic);
  checkSubmittedReview();
  if (stationList?.kind === 'changed' && stationList.page && !document.hidden) loadStationList(stationList.page, true);
}

async function refresh({ resetLogs = false, force = false, automatic = false } = {}) {
  if (!connected || ($('refresh').disabled && !force)) return;
  const number = ++fetchNumber;
  $('refresh').disabled = true;
  if (resetLogs) olderEvents = [];
  try {
    const result = await request(eventParams());
    if (number === fetchNumber) apply(result, automatic);
  } catch (error) {
    if (number !== fetchNumber) return;
    snapshot = null;
    failure = true;
    if (error.status === 401) {
      connected = false;
      key = '';
      clearReviewSession();
      showAuth();
    }
    render();
    if (connected) checkSubmittedReview();
  }
}

function drawTrend(ingestion) {
  const data = ingestion?.trend;
  const chart = $('trend');
  const available = Boolean(data?.length);
  $('trend-legend').hidden = !available;
  $('trend-empty').hidden = available;
  setText('trend-empty', connected ? '采集速度趋势暂不可用' : '登录后查看采集速度趋势');
  chart.hidden = !available;
  $('chart-readout').hidden = !available;
  chartPlot = null;
  if (!available) {
    chartIndex = null;
    return;
  }

  const binSeconds = trendBinMinutes * 60;
  const rates = data.map(bin => ({
    total: ratePerHour(bin.BAIDU + bin.AMAP, trendBinMinutes),
    BAIDU: ratePerHour(bin.BAIDU, trendBinMinutes),
    AMAP: ratePerHour(bin.AMAP, trendBinMinutes),
  }));
  if (chartIndex != null) chartIndex = Math.min(chartIndex, data.length - 1);
  const index = chartIndex ?? data.length - 1;
  setText('chart-time', `${at(data[index].endAt - binSeconds, minutes)}–${at(data[index].endAt, minutes)}`);
  setText('chart-total', digits(rates[index].total));
  setText('chart-baidu', digits(rates[index].BAIDU));
  setText('chart-amap', digits(rates[index].AMAP));

  const ratio = window.devicePixelRatio || 1;
  const { width, height } = chart.getBoundingClientRect();
  if (!width || !height) return;
  chart.width = Math.round(width * ratio);
  chart.height = Math.round(height * ratio);
  const ctx = chart.getContext('2d');
  ctx.scale(ratio, ratio);
  ctx.font = '12px "Public Sans", "Segoe UI", sans-serif';

  const colors = getComputedStyle(chart);
  const axis = colors.getPropertyValue('--muted');
  const maximum = Math.max(...rates.map(bin => bin.total), 12);
  const targetStep = maximum / 4;
  const magnitude = 10 ** Math.floor(Math.log10(targetStep));
  const step = [1, 2, 2.5, 5, 10].map(value => value * magnitude).find(value => value >= targetStep);
  const start = Math.ceil(ctx.measureText(digits(step * 4)).width) + 10;
  const end = width - 9;
  const top = 11;
  const bottom = height - 27;
  const span = (end - start) / data.length;
  chartPlot = { start, span };
  const x = i => start + (i + .5) * span;
  const y = value => bottom - (value / (step * 4)) * (bottom - top);

  ctx.lineWidth = 1;
  ctx.textAlign = 'right';
  ctx.textBaseline = 'middle';
  ctx.fillStyle = axis;
  ctx.strokeStyle = colors.getPropertyValue('--border');
  for (let i = 0; i <= 4; i++) {
    const lineY = Math.round(y(i * step)) + .5;
    ctx.beginPath(); ctx.moveTo(start, lineY); ctx.lineTo(end, lineY); ctx.stroke();
    ctx.fillText(digits(i * step), start - 7, lineY);
  }
  const tickCount = width < 450 ? 3 : 6;
  const trendStart = data[0].endAt - binSeconds;
  for (let i = 0; i <= tickCount; i++) {
    ctx.textAlign = i === 0 ? 'left' : i === tickCount ? 'right' : 'center';
    const offset = (i / tickCount) * data.length;
    ctx.fillText(at(trendStart + offset * binSeconds, minutes), start + offset * span, height - 11);
  }

  for (const series of trendSeries) {
    ctx.strokeStyle = colors.getPropertyValue(series.color);
    ctx.lineWidth = series.width;
    ctx.setLineDash(series.dash);
    ctx.beginPath();
    ctx.moveTo(start, y(rates[0][series.key]));
    rates.forEach((bin, i) => ctx.lineTo(x(i), y(bin[series.key])));
    ctx.lineTo(end, y(rates.at(-1)[series.key]));
    ctx.stroke();
  }
  if (chartIndex != null) {
    ctx.setLineDash([]);
    ctx.strokeStyle = axis;
    ctx.lineWidth = 1;
    ctx.beginPath(); ctx.moveTo(x(index), top); ctx.lineTo(x(index), bottom); ctx.stroke();
    for (const series of trendSeries) {
      ctx.fillStyle = colors.getPropertyValue(series.color);
      ctx.beginPath(); ctx.arc(x(index), y(rates[index][series.key]), 3, 0, Math.PI * 2); ctx.fill();
    }
  }
}

function duration(seconds) {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return '—';
  const totalMinutes = Math.floor(seconds / 60);
  if (totalMinutes < 1) return '不足 1 分钟';
  const days = Math.floor(totalMinutes / 1440);
  const hours = Math.floor(totalMinutes % 1440 / 60);
  const mins = totalMinutes % 60;
  return [days ? days + ' 天' : '', hours ? hours + ' 小时' : '', mins ? mins + ' 分钟' : ''].filter(Boolean).join(' ');
}

const queueExpanded = new Set();
function queueDetails(platform, report) {
  const details = element('details', null, 'queue-details');
  const labels = { LOW_SAMPLE: '近期完成样本不足', PAUSED: '该端已停采', OFFLINE: '设备离线', UNKNOWN: '设备状态待确认', RESTING: '设备轮休中', STALLED: '设备暂无进展', WAIT_ROUND: '等待开轮', DONE: '本轮主任务与重试已结束' };
  const summary = element('summary');
  const eta = report.estimate;
  summary.append(element('span', '本轮剩余 ' + digits(report.remaining) + ' 单'), element('span', eta ? '预计结束 ' + at(eta[0], roundTime) + '–' + at(eta[1], at(eta[0], date) === at(eta[1], date) ? minutes : roundTime) : labels[report.estimateState] || '暂无估时', 'queue-estimate'));
  details.append(summary);
  for (const [key, title] of [['main', '首次主任务'], ['retry', '本端重试']]) {
    const phase = report[key];
    details.append(element('p', title + ' · 待领取 ' + digits(phase.pending) + ' 单，执行中 ' + digits(phase.running) + ' 单 · 阶段用时 ' + duration(phase.elapsedSeconds), 'cell-note digits'));
  }
  details.append(element('p', '高德兜底 · 本轮剩 ' + digits(report.currentCross) + ' 单，前轮遗留 ' + digits(report.previousCross) + ' 单。主任务结束估时按近 30 / 60 分钟实际完成量计算。', 'cell-note digits'));
  details.open = queueExpanded.has(platform);
  summary.addEventListener('click', () => { if (details.open) queueExpanded.delete(platform); else queueExpanded.add(platform); });
  return details;
}

function renderOverview(ingestion) {
  const today = ingestion?.total?.today;
  setText('today-window', ingestion ? at(ingestion.dayStart, date) + ' · 00:00–' + at(ingestion.cutoff) : '北京时间 · 等待入库数据');
  for (const kind of ['tasks', 'archive']) {
    const count = ingestion?.catalogs?.[kind];
    setText('catalog-' + kind + '-count', digits(count));
    $('catalog-' + kind).disabled = count == null;
  }
  setText('formal-count', digits(today?.stationsInScope));
  setText('today-stations', digits(today?.stations));
  setText('scope-stations', digits(today?.stationsInScope));
  const quality = ingestion?.quality;
  setText('today-complete', digits(quality?.counts.COMPLETE));
  const diff = quality ? quality.counts.COMPLETE - quality.yesterdaySameTime : null;
  setText('quality-compare', quality ? '昨日同期 ' + digits(quality.yesterdaySameTime) + ' 站 · ' + (diff === 0 ? '持平' : (diff > 0 ? '增加 ' : '减少 ') + digits(Math.abs(diff)) + ' 站') : '等待同期数据');
  $('quality-link').setAttribute('aria-disabled', String(!quality));
  $('quality-link').tabIndex = quality ? 0 : -1;
  setText('today-outstanding', digits(today?.outstanding));
  setText('stale-count', digits(ingestion?.threeDayOutstandingCount));
  setText('today-snapshots', digits(today?.snapshots));
  setText('today-coverage', today ? '今日覆盖率 ' + (today.stationsInScope ? (100 * today.stations / today.stationsInScope).toFixed(1) : '0.0') + '%'
    : connected ? '今日入库统计暂不可用' : '登录后查看今日入库');
  $('day-progress').hidden = !today;
  $('day-progress').max = Math.max(1, today?.stationsInScope ?? 0);
  $('day-progress').value = today?.stations ?? 0;
  $('outstanding-link').setAttribute('aria-disabled', String(!today));
  $('outstanding-link').tabIndex = today ? 0 : -1;
  const platformBox = $('platform-overview');
  platformBox.replaceChildren();
  const dispatch = ingestion?.fixedDispatch;
  const primaryLabels = dispatch?.unified || !ingestion ? { BAIDU: '百度首采' }
    : { BAIDU: '原百度分区', AMAP: '原高德分区（百度接手）' };
  for (const [platform, name] of Object.entries(primaryLabels)) {
    const daily = ingestion?.platforms?.[platform]?.today;
    const coverage = ingestion?.roundCoverage?.platforms?.[platform];
    const times = ingestion?.rounds?.[platform];
    const current = times?.current;
    const previous = times?.lastCompleted;
    const row = element('section', null, 'platform-line');
    row.dataset.platform = platform;
    const owner = element('div', null, 'platform-name');
    owner.append(element('h3', name), element('span', digits(daily?.stationsInScope) + ' 个正式站点', 'quiet digits'));
    const day = element('div', null, 'platform-day');
    day.append(element('span', '今日入库', 'small-label'), element('strong', digits(daily?.stations) + ' 站', 'digits'));
    const missing = element('a', '尚缺 ' + digits(daily?.outstanding) + ' 站 →', 'text-link digits');
    missing.href = '#outstanding?platform=' + platform;
    missing.setAttribute('aria-label', name + '今日未入库站点名单');
    if (!daily) { missing.removeAttribute('href'); missing.setAttribute('aria-disabled', 'true'); }
    day.append(missing);
    const running = element('div', null, 'platform-round');
    const ordinal = current?.displayNumber != null ? '第 ' + digits(current.displayNumber) + ' 轮 · ' : '';
    const roundState = current?.finishedAt ? '本轮已结束' : current?.startedAt ? '本轮进行中' : '等待开轮';
    running.append(element('span', current ? ordinal + roundState : '当前轮次', 'small-label'));
    const elapsed = current?.elapsedSeconds ?? (coverage?.startedAt ? ingestion.cutoff - coverage.startedAt : null);
    running.append(element('strong', (current?.finishedAt ? '本轮用时 ' : '已用时 ') + duration(elapsed), 'digits'));
    running.append(element('span', coverage ? '主任务已入库 ' + digits(coverage.stations) + ' / ' + digits(coverage.stationsInScope) + ' 站' : '本轮入库统计暂不可用', 'cell-note digits'));
    const startAt = current?.startedAt ?? coverage?.startedAt;
    running.append(element('span', startAt ? at(startAt, roundTime) + ' 开始' : '开始时间待核实', 'cell-note digits'));
    const completed = element('div', null, 'platform-previous');
    completed.append(element('span', previous?.displayNumber != null ? '上一轮 · 第 ' + digits(previous.displayNumber) + ' 轮' : '上一轮主任务', 'small-label'));
    completed.append(element('strong', previous ? '用时 ' + duration(previous.elapsedSeconds) : times ? '暂无已结束轮次' : '耗时暂不可用', 'digits'));
    if (previous) completed.append(element('span', at(previous.startedAt, roundTime) + ' – ' + at(previous.finishedAt, roundTime), 'cell-note digits'));
    row.append(owner, day, running, completed);
    const queue = ingestion?.queues?.[platform];
    if (queue) row.append(queueDetails(platform, queue));
    platformBox.append(row);
  }
  const crossBox = $('cross-rows');
  crossBox.replaceChildren();
  {
    const platform = 'BAIDU';
    const actual = dispatch?.fallbackToday ?? ingestion?.supplement?.BAIDU?.today;
    const tasks = ingestion?.supplementTasks?.[platform];
    const row = element('div', null, 'cross-row');
    row.dataset.origin = platform;
    const direction = element('div', null, 'cross-direction');
    direction.append(element('strong', '腾讯 → 高德'), element('span', '仅补腾讯仍缺的电价或枪位', 'cell-note'));
    row.append(direction);
    for (const [label, value, unit] of [['今日补采入库', actual?.stations, '站'], ['待领取', tasks?.pending, '单'], ['采集中', tasks?.running, '单'], ['今日失败', tasks?.failedToday, '单']]) {
      const metric = element('div', null, 'cross-metric');
      metric.append(element('span', label, 'small-label'), element('strong', digits(value) + ' ' + unit, 'digits'));
      row.append(metric);
    }
    crossBox.append(row);
  }
  const yesterday = ingestion?.total?.yesterday;
  setText('yesterday-date', at(ingestion?.yesterdayStart, date));
  setText('yesterday-summary', yesterday ? digits(yesterday.stations) + ' 站有新数据 · ' + digits(yesterday.outstanding) + ' 站未入库 · ' + digits(yesterday.snapshots) + ' 条记录' : '昨日统计暂不可用');
  const breakdown = $('yesterday-breakdown');
  breakdown.replaceChildren();
  for (const [platform, name] of Object.entries(primaryLabels)) {
    const stats = ingestion?.platforms?.[platform]?.yesterday;
    breakdown.append(element('p', name + '：' + digits(stats?.stations) + ' / ' + digits(stats?.stationsInScope) + ' 站入库，' + digits(stats?.outstanding) + ' 站未入库，' + digits(stats?.snapshots) + ' 条记录', 'digits'));
  }
}

const currentRoute = () => (location.hash || '').split('?')[0];
const isOutstandingPage = () => currentRoute() === '#outstanding';
const isDevicesPage = () => currentRoute() === '#devices';
const isCompetitorPage = () => currentRoute() === '#high-frequency';
const hfNames = { BAIDU: '百度', TENCENT: '腾讯', AMAP: '高德' };
let hfCheckedMs = 0;
const competitorColumns = ['竞品站点', '距离', '空闲 / 总枪数', '分时电价', '采集端', '最近采集时间', '操作'];
let competitorData = null, competitorSelection = null, competitorError = '';
let competitorSerial = 0, competitorBusy = false, nextCompetitorCheck = 0;

let hfSelected = null, hfRowsKey = '', hfOptionsKey = '';
let hfReportSerial = 0, hfGenerating = false, hfReport = null;
const hfRound = () => hfSelected || competitorData?.round;
const hfId = round => `${round.number}:${round.startedAt}`;
const hfStamp = stamp => at(stamp, at(stamp, date) === at(competitorData.checkedAt, date) ? minutes : roundTime);
const hfMoney = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 6 });

function clearHfReport() {
  hfReportSerial++;
  hfGenerating = false;
  hfReport = null;
  $('hf-report').hidden = $('hf-report-body').hidden = $('hf-insights').hidden = true;
  $('hf-copy').hidden = $('hf-save').hidden = true;
  $('hf-pricing').hidden = $('hf-rates').hidden = true;
  $('hf-rate-rows').replaceChildren();
  for (const id of ['hf-price-summary', 'hf-pricing-title', 'hf-rates-label', 'hf-report-title', 'hf-report-meta', 'hf-statistics', 'hf-analysis', 'hf-report-note']) setText(id, '');
  message('hf-report-note', '');
}

function updateHfControls() {
  const round = hfRound();
  $('hf-controls').hidden = !round?.number;
  if (!round?.number) return;
  const history = competitorData.history || [];
  const pinned = hfSelected && !history.some(r => hfId(r) === hfId(hfSelected));
  const rounds = pinned ? [hfSelected, ...history] : history;
  const signature = [competitorData.round.number, ...rounds.map(hfId)].join('|');
  if (signature !== hfOptionsKey) {
    $('hf-select').replaceChildren(new Option(`实时 · 第 ${competitorData.round.number} 轮`, ''),
      ...rounds.map(r => new Option(`第 ${r.number} 轮 · ${at(r.startedAt, roundTime)}`, hfId(r))));
    hfOptionsKey = signature;
  }
  $('hf-select').value = hfSelected ? hfId(hfSelected) : '';
  $('hf-live').hidden = !hfSelected;
  const button = $('hf-generate');
  const preview = previewMode || Boolean(snapshot?.preview);
  button.disabled = hfGenerating || preview || Boolean(pinned) || !Object.keys(round.jobs).length;
  button.title = preview ? '只读预览不调用模型' : pinned ? '此轮已超出报告保留范围' : '仅发送匿名汇总和可比价差，不发送站名和设备信息';
  button.textContent = hfGenerating ? '正在生成…' : hfReport && hfId(hfReport) === hfId(round) ? '重新生成报告' : '生成总结报告';
}

const hfFee = amount => amount == null ? '未提供' : hfMoney.format(amount);
const hfRateColumns = ['竞品站点', '类型与来源', '适用时段', '电费', '服务费', '总价', '与上轮比'];
function hfRateCells(rate) {
  return [rate.station, `${rate.kind} · ${rate.source}`, rate.period, hfFee(rate.elecFee), hfFee(rate.serviceFee),
    hfFee(rate.totalPrice), [rate.issue, rate.change].filter(Boolean).join('；')];
}

function renderHfPrices(pricing) {
  if (!pricing) return;
  $('hf-pricing').hidden = false;
  setText('hf-pricing-title', `电价与服务费 · ${pricing.asOf}（本轮开始时）`);
  setText('hf-price-summary', pricing.summary);
  const rows = pricing.rows || [];
  if (!rows.length) return;
  setText('hf-rates-label', `分站价格明细（${rows.length} 条，元/度）`);
  $('hf-rates').hidden = false;
  $('hf-rates').open = rows.length <= 9;
  $('hf-rate-rows').replaceChildren(...rows.map(rate => {
    const tr = element('tr');
    hfRateCells(rate).forEach((text, index) => {
      const td = element('td', text, index >= 3 && index <= 5 ? 'number' : '');
      td.dataset.label = hfRateColumns[index];
      if (index === 6 && rate.issue) td.className = 'competitor-gap';
      tr.append(td);
    });
    return tr;
  }));
}

async function generateHfReport() {
  const round = hfRound();
  if (!connected || !isCompetitorPage() || !round?.number || $('hf-generate').disabled || hfGenerating) return;
  clearHfReport();
  const serial = hfReportSerial;
  hfGenerating = true;
  updateHfControls();
  $('hf-report').hidden = false;
  setText('hf-report-title', `第 ${round.number} 轮总结报告`);
  setText('hf-report-meta', '正在汇总本轮数据并请求 DeepSeek 解读…');
  try {
    const result = await request('/high-frequency/report', { method: 'POST', timeout: 40000,
      body: { number: round.number, startedAt: round.startedAt } });
    if (serial !== hfReportSerial) return;
    if (hfId(result) !== hfId(round) || !result.summary) throw new Error('Invalid round');
    hfReport = result;
    setText('hf-report-meta', `${result.status} · 生成于 ${at(result.asOf, roundTime)} · ${result.model || '本地统计'}`);
    setText('hf-statistics', result.summary);
    renderHfPrices(result.pricing);
    setText('hf-analysis', result.analysis || '');
    $('hf-insights').hidden = !result.analysis;
    $('hf-report-body').hidden = $('hf-copy').hidden = $('hf-save').hidden = false;
    message('hf-report-note', result.notice || '不计入页面上的历史参考值。价格按北京时间匹配价表，并非实际结算价。模型解读仅供参考。');
  } catch (error) {
    if (serial !== hfReportSerial) return;
    if (error.status === 401) { logout(); showAuth(); return; }
    setText('hf-report-meta', error.status === 409 ? '该轮已不在可用记录中，请刷新后选择其他轮次。' : '报告生成失败，请稍后重试。');
  } finally {
    if (serial === hfReportSerial) { hfGenerating = false; updateHfControls(); }
  }
}

function hfReportText() {
  const { pricing, summary, analysis, notice } = hfReport;
  const parts = [$('hf-report-title').textContent, $('hf-report-meta').textContent];
  if (pricing) parts.push($('hf-pricing-title').textContent + '，北京时间，按价表而非实际结算价\n' + pricing.summary);
  parts.push('采集与枪数\n' + summary, analysis ? 'DeepSeek 解读（仅供参考）\n' + analysis : notice);
  if (pricing?.rows?.length) {
    parts.push([$('hf-rates-label').textContent, hfRateColumns.join('\t'),
      ...pricing.rows.map(row => hfRateCells(row).join('\t'))].join('\n'));
  }
  return parts.filter(Boolean).join('\n\n');
}

$('hf-generate').addEventListener('click', generateHfReport);
$('hf-close').addEventListener('click', () => { clearHfReport(); updateHfControls(); $('hf-generate').focus(); });
$('hf-copy').addEventListener('click', async () => {
  const record = hfReport;
  if (!record) return;
  try {
    await navigator.clipboard.writeText(hfReportText());
    if (hfReport === record) message('hf-report-note', '已复制报告。');
  } catch {
    if (hfReport === record) message('hf-report-note', '浏览器未允许复制，请手动选择文字或下载文本。');
  }
});
$('hf-save').addEventListener('click', () => {
  if (!hfReport) return;
  const link = element('a');
  link.href = URL.createObjectURL(new Blob(['\ufeff', hfReportText()], { type: 'text/plain;charset=utf-8' }));
  link.download = `高频采集-第${hfReport.number}轮-${hfReport.asOf}.txt`;
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
});

function chooseHfRound(value) {
  if (!competitorData) return;
  hfSelected = (competitorData.history || []).find(r => hfId(r) === value) || null;
  clearHfReport();
  renderHfRows();
  renderCompetitorStatus();
}
$('hf-select').addEventListener('change', event => chooseHfRound(event.target.value));
$('hf-live').addEventListener('click', () => { chooseHfRound(''); $('hf-select').focus(); });

// A missing live field can refer back independently. These values never enter round.jobs.
function hfReference(poi, key) {
  if (hfSelected) return null;
  const found = competitorData.history?.find(r => r.number < competitorData.round.number && r.jobs[poi]?.[key]);
  return found ? { ...found.jobs[poi][key], round: found.number } : null;
}

function hfPrice(tariff) {
  if (tariff.low == null || tariff.high == null) return tariff.reused ? '当日复用' : '已采集';
  const low = hfMoney.format(tariff.low), high = hfMoney.format(tariff.high);
  return low === high ? low : `${low}–${high}`;
}

function hfCenters() {
  if (!hfSelected) return competitorData.centers;
  return competitorData.centers.map(c => ({ ...c, excluded: [],
    competitors: [...c.competitors, ...c.excluded].filter(s => {
      const job = hfSelected.jobs[s.poiId];
      return job && (!job.centerIds || job.centerIds.includes(c.id));
    }).sort((a, b) => a.distanceMeters - b.distanceMeters),
  })).filter(c => c.competitors.length);
}

function renderHfRows() {
  const round = hfRound(), data = competitorData, centers = hfCenters();
  // Keep focus and expanded lists intact when nothing displayed has changed.
  const signature = JSON.stringify([hfSelected?.number, round?.number, round?.jobs, data.history,
    data.historyAvailable, centers, at(data.checkedAt, date)]);
  if (signature === hfRowsKey) return;
  const list = $('competitor-list');
  const expanded = new Set([...list.querySelectorAll('section')].filter(g => g.querySelector('details')?.open).map(g => g.dataset.center));
  const groups = centers.map(center => competitorGroup(center, data.historyAvailable, round));
  for (const group of groups) {
    const details = group.querySelector('details');
    if (details && expanded.has(group.dataset.center)) details.open = true;
  }
  if (!groups.length && hfSelected) groups.push(element('p', '此轮没有可显示的站点记录。', 'panel panel-foot'));
  list.replaceChildren(...groups);
  hfRowsKey = signature;
}

function clearCompetitors() {
  clearHfReport();
  hfSelected = null;
  hfRowsKey = hfOptionsKey = '';
  $('hf-select').replaceChildren();
  setText('hf-context', '');
  competitorSerial++;
  competitorBusy = false;
  competitorData = competitorSelection = null;
  competitorError = '';
  nextCompetitorCheck = 0;
  if ($('competitor-dialog').open) $('competitor-dialog').close();
  setText('competitor-description', '');
  $('hf-round').hidden = true;
  intervalDirty = intervalSaving = false;
  setText('hf-interval-status', '');
  for (const id of ['hf-progress', 'hf-timer', 'hf-workers']) setText(id, '');
  $('competitor-list').replaceChildren();
  $('competitor-list').inert = false;
  message('competitor-status', '');
}

function competitorAction(center, station, remove) {
  const label = remove ? '删除' : '恢复';
  const button = element('button', label, remove ? 'competitor-remove' : 'competitor-restore');
  button.type = 'button';
  button.setAttribute('aria-label', `${label}「${center.name}」名单中的「${station.name}」`);
  button.disabled = previewMode || Boolean(snapshot?.preview);
  if (button.disabled) button.title = '只读预览';
  const change = { centerId: center.id, poiId: station.poiId, excluded: remove };
  button.addEventListener('click', () => {
    if (!remove) return changeCompetitor(change);
    competitorSelection = change;
    setText('competitor-description', `将「${station.name}」从「${center.name}」的竞品名单中删除？`);
    $('competitor-dialog').showModal();
  });
  return button;
}

function competitorRow(center, station, available, round) {
  const row = element('tr');
  const sample = station.snapshot;
  const live = Boolean(round?.number);
  const job = round?.jobs?.[station.poiId];
  const cell = (value, className = '') => {
    const td = element('td', value, className);
    const index = row.children.length;
    td.dataset.label = (live && { 3: '分时总价 (元/度)', 4: '本轮进度', 5: '最近有效时间' }[index]) || competitorColumns[index];
    row.append(td);
    return td;
  };
  const name = cell(station.name);
  if (station.review) name.append(element('small', '待核实：' + station.review));
  cell((station.distanceMeters / 1000).toFixed(2) + ' km', 'number');
  if (live) {
    const { piles, tariff, stage, status, attempts = [] } = job || {};
    const endedGap = status === 'FAILED' || status === 'PARTIAL';
    const empty = endedGap ? '未采到' : status === 'STOPPED' ? '已停止' : !job ? '下轮加入'
      : round.archivedOnly ? '未见记录' : status === 'RUNNING' ? '采集中' : stage === 'BAIDU' ? '待首采' : '待补采';
    const shownPiles = piles || hfReference(station.poiId, 'piles');
    const shownPrice = tariff || hfReference(station.poiId, 'tariff');
    const filled = (field, numeric) => {
      const style = field?.round ? 'hf-reference' : !field ? endedGap ? 'competitor-gap' : 'hf-muted' : '';
      const label = field && (numeric ? `${digits(field.idle)} / ${digits(field.total)}` : hfPrice(field));
      const td = cell(label || empty, numeric ? `number ${style}` : style);
      if (!field) return;
      if (field.rates) {
        td.title = Object.entries(field.rates).map(([kind, rate]) =>
          `${kind} ${rate.period} · 电费 ${hfFee(rate.elecFee)} · 服务费 ${hfFee(rate.serviceFee)} · 总价 ${hfFee(rate.totalPrice)} 元/度`
        ).join('\n');
      }
      const source = `${hfNames[field.platform]} ${hfStamp(field.at)}`;
      const reused = field.reused && field.low != null ? '复用 · ' : '';
      td.append(element('small', (field.round ? `第${field.round}轮 · ` : '') + reused + source, 'hf-source'));
    };
    filled(shownPiles, true);
    filled(shownPrice, false);
    const terminal = { COMPLETE: '两项齐全', PARTIAL: piles ? '仍缺电价' : '仍缺枪数', FAILED: '两项均缺', STOPPED: '已停止', RECORDED: '仅留单项记录' };
    const action = stage === 'BAIDU' ? '首采' : stage === 'TENCENT' ? '补采' : '兜底';
    const progress = stage ? `${status === 'PENDING' ? '待' : ''}${hfNames[stage]}${action}` : terminal[status] || '下轮加入';
    const td = cell(progress, status === 'COMPLETE' ? 'hf-good' : endedGap ? 'competitor-gap' : '');
    const reasons = { OFFLINE: '未响应', TIMEOUT: '超时', RELEASE: '归还', FAIL: '失败' };
    const route = attempts.map(a => hfNames[a.platform] + (reasons[a.outcome] || ''));
    if (route.length) td.append(element('small', route.join(' → '), 'hf-source'));
    const last = Math.max(0, shownPiles?.at || 0, shownPrice?.at || 0);
    const fromHistory = last > Math.max(piles?.at || 0, tariff?.at || 0);
    const updated = cell(last ? at(last, roundTime) : '暂无记录', fromHistory || !last ? 'hf-muted' : '');
    if (fromHistory) updated.append(element('small', '历史参考', 'hf-source'));
    const before = competitorData.history?.find(r => r.number === round.number - 1)?.jobs[station.poiId]?.piles;
    if (piles && before && before.total === piles.total) {
      const diff = piles.idle - before.idle;
      updated.append(element('small', diff ? `空闲比上轮${diff > 0 ? '多' : '少'} ${Math.abs(diff)} 把` : '空闲与上轮持平', 'hf-source'));
    }
    if (!hfSelected) cell().append(competitorAction(center, station, true));
    return row;
  }
  const missing = sample ? '缺失' : '—';
  cell(sample?.total ? `${digits(sample.idle)} / ${digits(sample.total)}` : missing,
    sample && !sample.total ? 'number competitor-gap' : 'number');
  cell(sample?.hasTariff ? '有记录' : missing, sample && !sample.hasTariff ? 'competitor-gap' : '');
  const source = sample?.platform === 'TENCENT' ? '腾讯' : platformNames[sample?.platform];
  cell(sample ? source || '未识别' : '—');
  cell(sample ? `${at(sample.capturedAt, date)} ${at(sample.capturedAt, minutes)}` : available ? '暂无记录' : '暂不可用');
  cell().append(competitorAction(center, station, true));
  return row;
}

function competitorGroup(center, available, round) {
  const group = element('section', null, 'panel');
  group.dataset.center = center.id;
  const heading = element('div', null, 'panel-head');
  const stations = center.competitors;
  const complete = stations.filter(s => round?.number ? round.jobs[s.poiId]?.status === 'COMPLETE' : s.snapshot?.hasTariff && s.snapshot.total).length;
  let summary = `竞品 ${digits(stations.length)} 站`;
  if (available && stations.length) summary += ` · 两项齐全 ${digits(complete)} 站`;
  heading.append(element('h2', center.name), element('span', summary, 'quiet digits'));
  group.append(heading);
  if (stations.length) {
    const table = element('table', null, 'competitor-table digits');
    table.setAttribute('aria-label', center.name + '周边竞品站点');
    const head = element('thead');
    const labels = element('tr');
    const columns = round?.number ? [...competitorColumns.slice(0, 3), '分时总价 (元/度)', '本轮进度', '最近有效时间', '操作'] : competitorColumns;
    if (hfSelected) { columns.pop(); table.className += ' hf-readonly'; }
    columns.forEach((label, i) => labels.append(element('th', label, i === 1 || i === 2 ? 'number' : '')));
    head.append(labels);
    const body = element('tbody');
    for (const station of stations) body.append(competitorRow(center, station, available, round));
    table.append(head, body);
    group.append(table);
  } else group.append(element('p', '名单中暂无竞品站点。', 'panel-foot'));
  if (center.excluded.length) {
    const removed = element('details', null, 'panel-foot');
    removed.append(element('summary', `已删除 ${digits(center.excluded.length)} 站`));
    for (const station of center.excluded) {
      const line = element('div', null, 'competitor-excluded');
      line.append(element('span', station.name), competitorAction(center, station, false));
      removed.append(line);
    }
    group.append(removed);
  }
  return group;
}

function updateRoundTimer() {
  const round = competitorData?.round;
  if (!round || !isCompetitorPage()) return;
  if (hfSelected) {
    const end = hfSelected.finishedAt ? ` 至 ${hfStamp(hfSelected.finishedAt)}` : ' 开始';
    setText('hf-timer', at(hfSelected.startedAt, roundTime) + end + (hfSelected.stopped ? ' · 已停止' : ''));
    return;
  }
  let text = '在百度采集端点击「高频采集」开启首轮';
  if (round.stopped) text = '已停止，等待百度端手动开启';
  else if (round.number) {
    const now = competitorData.checkedAt + Math.floor((Date.now() - hfCheckedMs) / 1000);
    const target = round.nextAt || round.startedAt + round.intervalSeconds;
    const left = Math.max(0, target - now);
    const remaining = `${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`;
    text = `${at(round.startedAt)} 开始 · ` + (round.finishedAt
      ? left ? `距下一轮 ${remaining}` : round.online.BAIDU ? '已到时间，等待百度领取' : '已到时间，请检查百度端高频采集是否开启'
      : left ? `最早 ${at(target)} 开始下一轮` : '本轮结束后立即开始下一轮');
  }
  setText('hf-timer', text);
}

let intervalDirty = false, intervalSaving = false;
function renderInterval() {
  const round = competitorData?.round;
  const readonly = !connected || demoMode || previewMode || snapshot?.preview;
  $('hf-interval-form').hidden = !round || Boolean(hfSelected);
  if (!round) return;
  const input = $('hf-interval');
  if (!intervalDirty) input.value = String(round.intervalSeconds / 60);
  input.disabled = Boolean(readonly || intervalSaving);
  $('hf-interval-save').disabled = input.disabled || !intervalDirty;
}
$('hf-interval').addEventListener('input', () => {
  intervalDirty = true;
  setText('hf-interval-status', '');
  renderInterval();
});
$('hf-interval-form').addEventListener('submit', async event => {
  event.preventDefault();
  if ($('hf-interval-save').disabled || !isCompetitorPage() || hfSelected || $('competitor-list').inert) return;
  const minutes = Number($('hf-interval').value);
  if (!Number.isInteger(minutes) || minutes < 1 || minutes > 1440) {
    setText('hf-interval-status', '请输入 1–1440 之间的整数。');
    return;
  }
  const serial = ++competitorSerial;
  intervalSaving = competitorBusy = true;
  renderInterval();
  setText('hf-interval-status', '保存中…');
  try {
    const saved = await request('/high-frequency/interval', { method: 'POST', body: { minutes } });
    if (serial !== competitorSerial) return;
    Object.assign(competitorData.round, saved);
    intervalDirty = false;
    setText('hf-interval-status', '已保存');
    renderCompetitorStatus();
    nextCompetitorCheck = 0;
  } catch (error) {
    if (serial !== competitorSerial) return;
    if (error.status === 401) { logout(); showAuth(); return; }
    setText('hf-interval-status', '保存未确认，请刷新核对或重试。');
  } finally {
    if (serial === competitorSerial) {
      intervalSaving = competitorBusy = false;
      renderInterval();
    }
  }
});

function renderRound(round) {
  renderInterval();
  $('hf-round').hidden = !round;
  if (!round) return;
  updateHfControls();
  const jobs = Object.values(round.jobs);
  const finished = jobs.filter(j => !j.stage && j.status !== 'STOPPED').length;
  const good = jobs.filter(j => j.status === 'COMPLETE').length;
  const piles = jobs.map(j => j.piles).filter(Boolean);
  const sum = field => digits(piles.reduce((total, p) => total + p[field], 0));
  const coverage = round.archivedOnly ? `有记录 ${jobs.length} 站` : `已处理 ${finished} / ${jobs.length} 站`;
  setText('hf-progress', round.number
    ? `第 ${round.number} 轮 · ${coverage} · 两项齐全 ${good} 站` : '尚未开始首轮');
  const workers = hfSelected ? [element('span', '历史回看 · 只读', 'hf-historical')] : Object.entries(hfNames).map(([key, label]) => {
    if (key === 'TENCENT' && round.tencentWorker) {
      const { phase, at: last } = round.tencentWorker;
      const states = { WAITING: '在线 · 等待补采', COLLECTING: '在线 · 采集中', RETRYING: '回传重试中',
        HUMAN: '异常 · 需人工处理', ERROR: '异常 · 已暂停', STOPPED: '已停止', OFFLINE: '离线' };
      if (Object.hasOwn(states, phase)) {
        const good = phase === 'WAITING' || phase === 'COLLECTING';
        const worker = element('span', `腾讯 ${states[phase]}`, good ? 'hf-good' : phase === 'STOPPED' ? '' : 'competitor-gap');
        if (last) worker.title = `最近状态：${at(last)} · 北京时间`;
        return worker;
      }
    }
    const online = round.online[key];
    return element('span', `${label} ${online ? '在线' : '未连接'}`, online ? 'hf-good' : '');
  });
  if (round.pendingWrites) workers.push(element('span', `${digits(round.pendingWrites)} 条回传待入库`, 'competitor-gap'));
  if (piles.length) workers.push(element('span', `空闲 ${sum('idle')} / ${sum('total')} 把（${piles.length} 站）`));
  if (jobs.length) workers.push(element('span', `有效电价 ${jobs.filter(j => j.tariff).length} 站`));
  $('hf-workers').replaceChildren(...workers);
  const usingHistory = !hfSelected && competitorData.centers.some(center => center.competitors.some(({ poiId }) => {
    const job = round.jobs[poiId];
    return !job?.piles && hfReference(poiId, 'piles') || !job?.tariff && hfReference(poiId, 'tariff');
  }));
  setText('hf-context', hfSelected ? (round.archivedOnly ? '仅显示当时已入库的记录，无法推断整轮缺项。' : '仅显示该轮结果，不补入其他轮次的数据。')
    : usingHistory ? '标有轮次的数值为历史参考，不计入本轮统计。' : '');
  updateRoundTimer();
}

function renderCompetitorStatus() {
  const data = competitorData;
  const centers = data ? hfCenters() : [];
  const count = new Set(centers.flatMap(center => center.competitors.map(s => s.poiId))).size;
  renderRound(hfRound());
  const explanation = hfSelected ? '正在回看历史记录，名单操作仅在实时视图可用。'
    : data?.round?.number ? `每 ${data.round.intervalSeconds / 60} 分钟一轮，百度首采，腾讯补缺，高德兜底。` : '首轮前显示最近入库记录。';
  setText('finding', data ? `${digits(centers.length)} 个自营站，${data.radiusMeters / 1000} 公里内共 ${digits(count)} 个竞品站。${explanation}`
    : '查看自营站周边 5 公里内的重卡竞品站点及采集情况。');
  if (!connected || failure) return;
  setText('sync-state', data ? `查询时间 ${at(data.checkedAt)} · 北京时间` : competitorError ? '读取失败' : '正在读取名单…');
  $('sync-state').dataset.tone = competitorError || (data && !data.historyAvailable) ? 'warn' : data ? 'good' : 'neutral';
  message('competitor-status', $('competitor-list').inert ? '正在保存名单…' : competitorError || (data && !data.historyAvailable
    ? demoMode ? '演示模式仅展示竞品名单，不读取采集记录。' : '采集记录暂不可用，当前仅显示竞品名单。'
    : data?.archiveAvailable === false ? '早期入库记录暂不可用，已保留本轮和可用的历史轮次。' : ''));
}

async function loadCompetitors(automatic = false) {
  if (!connected || !isCompetitorPage() || competitorBusy || (automatic && Date.now() < nextCompetitorCheck)) return;
  const serial = ++competitorSerial;
  competitorBusy = true;
  try {
    const data = await request('/high-frequency');
    if (serial !== competitorSerial) return;
    hfCheckedMs = Date.now();
    competitorData = data;
    if (hfSelected) hfSelected = data.history?.find(r => hfId(r) === hfId(hfSelected)) || hfSelected;
    renderHfRows();
    competitorError = '';
    nextCompetitorCheck = Date.now() + (data.round ? 5000 : 25000);
  } catch (error) {
    if (serial !== competitorSerial) return;
    if (error.status === 401) { logout(); showAuth(); return; }
    competitorError = competitorData ? '刷新失败，保留上次查询结果，请留意查询时间。' : '竞品名单读取失败，请刷新重试。';
  } finally {
    if (serial === competitorSerial) competitorBusy = $('competitor-list').inert = false;
    if (isCompetitorPage()) renderCompetitorStatus();
  }
}

async function changeCompetitor(change) {
  const list = $('competitor-list');
  if (!change || intervalSaving || hfSelected || list.inert || !connected || !isCompetitorPage() || previewMode || snapshot?.preview) return;
  const serial = ++competitorSerial; // An earlier GET must not put a removed row back.
  competitorBusy = list.inert = true;
  message('competitor-status', '正在保存名单…');
  try {
    await request('/high-frequency/exclusion', { method: 'POST', body: change });
  } catch (error) {
    if (serial !== competitorSerial) return;
    competitorBusy = list.inert = false;
    if (error.status === 401) { logout(); showAuth(); return; }
    competitorError = '未能确认保存结果，请刷新核对名单。';
    renderCompetitorStatus();
    return;
  }
  if (serial !== competitorSerial) return;
  competitorBusy = false;
  await loadCompetitors();
}

$('competitor-cancel').addEventListener('click', () => $('competitor-dialog').close());
$('competitor-dialog').addEventListener('close', () => { competitorSelection = null; });
$('competitor-confirm').addEventListener('click', () => {
  const change = competitorSelection;
  $('competitor-dialog').close();
  return changeCompetitor(change);
});

let outstandingSnapshot = null;
let outstandingLoading = false;
let outstandingError = '';
let outstandingFetchNumber = 0;
let outstandingParams = new URLSearchParams((location.hash || '').split('?')[1] || '');

const threeDayList = () => isOutstandingPage() && outstandingParams.get('days') === '3';
const qualityList = () => !threeDayList() && isOutstandingPage() && outstandingParams.has('quality');
const reviewLabels = { CHANGED: '已改名', UNCHANGED: '原名一致', REVIEW: '待人工核实', ERROR: '查询失败', SKIPPED: '已跳过' };
let review = null;
let reviewPage = 1;
let reviewReadError = false;
let reviewSending = false;
let reviewMessage = '';
let confirmation = null;
let unacknowledged = null;
const reviewStorageKey = 'collector-monitor.pending-name-review';
let awaitedReview = null;
try {
  const saved = sessionStorage.getItem(reviewStorageKey);
  if (/^[0-9a-f]{32}$/.test(saved)) awaitedReview = saved;
} catch { /* Storage is optional. */ }
let checkingReview = null;
let stationList = null;
let listRequestNumber = 0;
const listTitles = { tasks: '原始任务站点', archive: '全库站点档案', changed: '成功更名站点' };

function rememberReview(id) {
  awaitedReview = id;
  try {
    if (id) sessionStorage.setItem(reviewStorageKey, id);
    else sessionStorage.removeItem(reviewStorageKey);
  } catch { /* Polling still works until the page is reloaded. */ }
}

function presentStationList(data) {
  const { kind, query } = stationList;
  const changed = kind === 'changed';
  const count = changed ? data.matched : data.total;
  stationList.page = data.page;
  stationList.loaded = true;
  const summary = changed
    ? (data.interrupted ? '核名中断' : '核名完成') + ' · 本次名单 ' + digits(data.total) + ' 站，成功更名 ' + digits(count) + ' 站'
    : (query ? '符合搜索条件 ' : '共 ') + digits(count) + (kind === 'archive' ? ' 份档案' : ' 个站点');
  setText('station-list-summary', summary);
  const items = $('station-list-items');
  items.replaceChildren(...data.items.map(item => {
    const li = element('li');
    if (changed) {
      li.append(element('span', item.before), element('span', ' => ', 'rename-arrow'), element('strong', item.mapName),
        element('span', '（归属' + platformNames[item.platform] + '任务）', 'rename-owner'));
      if (item.effect) li.append(element('span', effectNames[item.effect] + (item.firstRecoveredAt ? ' · 首次恢复 ' + at(item.firstRecoveredAt, date) + ' ' + at(item.firstRecoveredAt) : ''), 'cell-note rename-effect ' + (item.effect === 'RECOVERED' ? 'state good' : '')));
    } else {
      li.append(element('strong', item.name || '未登记站名'),
        element('span', [item.city, item.district, item.address].filter(Boolean).join(' · ') || '暂无地址', 'cell-note'));
    }
    return li;
  }));
  items.scrollTop = 0;
  items.hidden = count === 0;
  message('station-list-empty', count ? '' : changed ? '本次没有成功更名的站点。' : '没有符合条件的站点。');
  setText('station-list-page', '第 ' + digits(data.page) + ' / ' + digits(data.pages) + ' 页 · 每页 ' + data.pageSize + ' 条');
  $('station-list-prev').disabled = data.page <= 1;
  $('station-list-next').disabled = data.page >= data.pages;
}

async function loadStationList(page = 1, background = false) {
  if (!stationList || (background && (stationList.loading || !stationList.loaded))) return;
  const list = stationList;
  list.loading = true;
  const number = ++listRequestNumber;
  const { kind, jobId, query } = stationList;
  const changed = kind === 'changed';
  const params = new URLSearchParams(changed ? { jobId, changedOnly: 'true', page } : { catalog: kind, q: query, page });
  if (!background) {
    setText('station-list-summary', '正在读取名单…');
    $('station-list-items').replaceChildren();
    message('station-list-empty', '');
    setText('station-list-page', '');
    list.requestedPage = page;
    list.loaded = false;
    $('station-list-retry').hidden = true;
    $('station-list-prev').disabled = $('station-list-next').disabled = true;
  }
  try {
    const response = await request((changed ? '/name-review?' : '/station-catalog?') + params);
    if (number !== listRequestNumber || !stationList || !connected) return;
    const scroll = $('station-list-items').scrollTop;
    presentStationList(changed ? response.review : response);
    if (background) $('station-list-items').scrollTop = scroll;
  } catch (error) {
    if (number !== listRequestNumber || !stationList || !connected) return;
    if (error.status === 401) {
      connected = false; key = ''; snapshot = null; clearReviewSession(); showAuth(); render();
      return;
    }
    if (!background) {
      setText('station-list-summary', '名单读取失败，请重新读取。');
      $('station-list-retry').hidden = false;
    }
  } finally {
    if (number === listRequestNumber) list.loading = false;
  }
}

function openStationList(kind, jobId = null, firstPage = null) {
  if (!connected) return;
  stationList = { kind, jobId, page: 1, query: '' };
  setText('station-list-title', listTitles[kind]);
  $('station-list-query').value = '';
  $('station-list-filter').hidden = kind === 'changed';
  $('station-list-retry').hidden = true;
  $('station-list-dialog').showModal();
  if (firstPage) presentStationList(firstPage);
  else loadStationList();
}

async function checkSubmittedReview() {
  const id = awaitedReview || unacknowledged?.requestId;
  if (!id || checkingReview === id || !connected || reviewSending || previewMode || snapshot?.preview) return;
  checkingReview = id;
  try {
    const { review: job } = await request('/name-review?jobId=' + id + '&changedOnly=true');
    if (!connected || job?.jobId !== id || id !== (awaitedReview || unacknowledged?.requestId)) return;
    if (unacknowledged?.requestId === id) {
      unacknowledged = null;
      rememberReview(id);
      reviewMessage = '';
    }
    if (job.running || document.hidden || document.querySelectorAll('dialog[open]').length) return;
    openStationList('changed', id, job);
    rememberReview(null);
  } catch (error) {
    if (error.status === 404 && awaitedReview === id) rememberReview(null);
    // A transient read failure is retried on the next refresh.
  } finally {
    if (checkingReview === id) checkingReview = null;
  }
}

function clearReviewSession() {
  rememberReview(null);
  unacknowledged = null;
  if ($('station-list-dialog').open) $('station-list-dialog').close();
}

function renderReview(data) {
  const visible = threeDayList();
  $('review-tools').hidden = !visible;
  if (!visible) return;
  const readOnly = previewMode || Boolean(snapshot?.preview);
  const missing = (data?.missingMapKeys || []).map(p => platformNames[p]);
  const locked = !connected || !data?.listVersion || !data.total || readOnly || missing.length || review?.running || awaitedReview || reviewSending || reviewReadError;
  $('review-start').disabled = Boolean(locked);
  setText('review-note', readOnly ? '本机预览仅供查看' : missing.length ? '请在采集服务配置' + missing.join('、') + '地图 Key' : '按任务归属查询百度或高德地图');
  message('review-feedback', connected ? reviewMessage || (reviewReadError ? '核名记录读取失败，请刷新。' : '') : '');
  $('review-results').hidden = !connected || !review;
  $('review-changed').hidden = !connected || !review || review.running;
  if (!connected || !review) return;
  const completed = review.total - (review.counts.PENDING || 0);
  const state = review.running ? '核对中' : review.interrupted ? '核对中断' : '核对完成';
  setText('review-progress', at(review.startedAt, roundTime) + ' · ' + state + ' ' + digits(completed) + ' / ' + digits(review.total) + ' 站');
  setText('review-counts', Object.entries(reviewLabels).map(([key, label]) => label + ' ' + digits(review.counts[key] || 0)).join(' · '));
  const rows = review.items.map(item => {
    const row = element('li');
    const name = item.status === 'CHANGED' ? item.before + ' → ' + item.mapName
      : item.status === 'REVIEW' && item.mapName ? item.before + '（地图候选：' + item.mapName + '）' : item.before;
    row.append(element('strong', reviewLabels[item.status] || '待核对'), element('span', name),
      element('span', [platformNames[item.platform], item.reason].filter(Boolean).join(' · '), 'quiet'));
    return row;
  });
  $('review-items').replaceChildren(...rows);
  setText('review-page', '核名明细 · 第 ' + digits(review.page) + ' / ' + digits(review.pages) + ' 页');
  $('review-prev').disabled = outstandingLoading || review.page <= 1;
  $('review-next').disabled = outstandingLoading || review.page >= review.pages;
}

function renderBreakdown(data, quality) {
  const box = $('list-breakdown');
  box.hidden = !data || threeDayList();
  if (box.hidden) return;
  const field = quality ? 'quality' : 'reason';
  const counts = (quality ? data.qualityCounts : data.reasonCounts) || {};
  const selected = outstandingParams.get(field) || 'ALL';
  const options = { ALL: '全部', ...(quality ? qualityNames : reasonNames) };
  const all = outstandingParams.get('platform') ? data.platforms[outstandingParams.get('platform')] : data.total;
  const signature = JSON.stringify([outstandingParams.toString(), counts, all]);
  if (box.dataset.signature === signature) return;
  box.dataset.signature = signature;
  box.replaceChildren(...Object.entries(options).map(([key, label]) => {
    const params = new URLSearchParams(outstandingParams);
    params.delete('page');
    if (key !== 'ALL' || quality) params.set(field, key); else params.delete(field);
    const link = element('a', null, 'breakdown-link');
    link.href = '#outstanding' + (params.size ? '?' + params : '');
    if (key === selected) link.setAttribute('aria-current', 'true');
    link.append(element('span', label), element('strong', digits(key === 'ALL' ? all : counts[key]), 'digits'));
    return link;
  }));
}

function renderOutstanding() {
  const active = isOutstandingPage();
  $('outstanding-view').hidden = !active;
  const threeDays = threeDayList();
  const quality = qualityList();
  const title = quality ? '今日入库完整度' : threeDays ? '近三天未入库站点' : '今日未入库站点';
  if (!active) return;
  setText('page-title', title);
  const data = outstandingSnapshot;
  const available = data && connected;
  setText('outstanding-title', quality ? '完整与缺项名单' : threeDays ? '近三天未入库名单' : '今日未入库名单');
  $('outstanding-table').setAttribute('aria-label', title);
  const range = available ? (threeDays ? at(data.windowStart, date) + ' 至 ' : '') + at(data.dayStart, date) : '';
  setText('finding', available ? range + ' 有 ' + digits(data.total) + (quality ? ' 个正式站点已有新数据。' : ' 个正式站点没有新数据。') : '按实际入库记录核对正式站点名单。');
  setText('outstanding-foot', quality ? '按站点去重。同一条入库记录同时有有效分时或统一电价、桩状态，计为完整。' : (threeDays ? '按北京时间今天及前两个自然日统计。' : '按北京时间今日统计。') + '主任务或跨端补采一旦有新数据入库，站点就会在名单刷新时移出。');
  renderBreakdown(available ? data : null, quality);
  renderReview(available ? data : null);
  setText('outstanding-summary', available ? '合计 ' + digits(data.total) + ' 站 · 百度 ' + digits(data.platforms.BAIDU) + ' 站 · 高德 ' + digits(data.platforms.AMAP) + ' 站' : '站点名单暂不可用');
  setText('outstanding-cutoff', available ? at(data.dayStart, date) + ' · 截止 ' + at(data.cutoff) : '');
  setText('outstanding-status', !connected ? '登录后查看站点名单' : outstandingError || (outstandingLoading ? '正在更新名单…' : available ? '符合筛选 ' + digits(data.matched) + ' 站' : '等待入库数据'));
  $('outstanding-table').setAttribute('aria-busy', String(outstandingLoading));
  const body = $('outstanding-table').tBodies[0];
  body.replaceChildren();
  for (const [index, item] of (available ? data.items : []).entries()) {
    const row = body.insertRow();
    row.append(element('td', digits((data.page - 1) * data.pageSize + index + 1), 'number digits'));
    const station = element('td', null, 'station-cell');
    station.append(element('strong', item.name), element('span', [item.city, item.address].filter(Boolean).join(' · ') || '暂无地址', 'cell-note'));
    const status = element('td', platformNames[item.platform] || '待核实', 'station-owner');
    const category = quality ? qualityNames[item.quality] : reasonNames[item.reason];
    if (category && !threeDays) status.append(element('strong', category, 'station-state'));
    if (!quality && !threeDays) {
      if (item.lastPlatform) station.append(element('span', '最近领取 · ' + platformNames[item.lastPlatform] + (item.lastClaimAt ? ' ' + at(item.lastClaimAt, roundTime) : ''), 'cell-note'));
      if (item.lastFailure) station.append(element('span', '最近失败 · ' + (platformNames[item.failurePlatform] || '') + ' ' + item.lastFailure, 'cell-note failure-note'));
    }
    row.append(station, status, element('td', item.latestAt ? at(item.latestAt, date) + ' ' + at(item.latestAt, minutes) : '未查到历史入库', 'station-latest digits'));
  }
  if (!body.rows.length) {
    const row = body.insertRow();
    const cell = element('td', outstandingLoading ? '正在读取…' : outstandingError || (!connected ? '登录后查看站点名单' : available ? data.total === 0 ? (quality ? '今日暂无入库站点' : threeDays ? '近三天全部正式站点均有新数据' : '今日全部正式站点已有新数据') : '没有符合筛选条件的站点' : '等待入库数据'), 'table-empty');
    cell.colSpan = 4;
    row.append(cell);
  }
  for (const suffix of ['', '-top']) {
    setText('outstanding-page' + suffix, available ? '第 ' + digits(data.page) + ' / ' + digits(data.pages) + ' 页 · 每页 ' + data.pageSize + ' 站' : '');
    $('outstanding-prev' + suffix).disabled = !available || outstandingLoading || data.page <= 1;
    $('outstanding-next' + suffix).disabled = !available || outstandingLoading || data.page >= data.pages;
  }
}

async function loadOutstanding() {
  if (!connected || !isOutstandingPage() || outstandingLoading) return;
  const number = ++outstandingFetchNumber;
  outstandingLoading = true;
  outstandingError = '';
  renderOutstanding();
  try {
    const fetchReview = threeDayList() && (!previewMode || demoMode) && (!snapshot?.preview || demoMode);
    const [list, job] = await Promise.allSettled([request('/outstanding-stations?' + outstandingParams),
      fetchReview ? request('/name-review?page=' + reviewPage) : Promise.resolve({ review: null })]);
    if (number !== outstandingFetchNumber || !connected || !isOutstandingPage()) return;
    if (list.status === 'rejected') throw list.reason;
    outstandingSnapshot = list.value;
    reviewReadError = job.status === 'rejected';
    review = reviewReadError ? null : job.value.review;
    if (review) reviewPage = review.page;
  } catch (error) {
    if (number !== outstandingFetchNumber) return;
    outstandingSnapshot = null;
    outstandingError = '名单读取失败，请点击刷新重试。';
    if (error.status === 401) { connected = false; key = ''; snapshot = null; clearReviewSession(); showAuth(); render(); }
  } finally {
    if (number === outstandingFetchNumber) { outstandingLoading = false; renderOutstanding(); }
  }
}

function navigateOutstanding(params) {
  if (threeDayList()) params.set('days', '3');
  if (qualityList() && !params.has('quality')) params.set('quality', 'ALL');
  const next = '#outstanding' + (params.size ? '?' + params : '');
  if (location.hash === next) { loadOutstanding(); return; }
  location.hash = next;
}

function routeChanged() {
  clearCompetitors();
  if ($('review-dialog').open) $('review-dialog').close();
  confirmation = null;
  review = null;
  reviewPage = 1;
  reviewReadError = false;
  reviewMessage = '';
  outstandingFetchNumber++;
  outstandingSnapshot = null;
  outstandingLoading = false;
  outstandingError = '';
  outstandingParams = new URLSearchParams((location.hash || '').split('?')[1] || '');
  $('outstanding-platform').value = outstandingParams.get('platform') || '';
  $('outstanding-search').value = outstandingParams.get('q') || '';
  render();
  if (location.hash === '#ai') {
    $('ai').focus({ preventScroll: true });
    $('ai').scrollIntoView();
  } else {
    window.scrollTo(0, 0);
  }
  if (isOutstandingPage()) loadOutstanding();
  if (isCompetitorPage()) loadCompetitors();
}

function heartbeatSeconds(value) {
  const stamp = value ? Date.parse(value) / 1000 : NaN;
  return Number.isFinite(stamp) ? stamp : null;
}

function isOnline(device) {
  const heartbeat = heartbeatSeconds(device?.heartbeatAt);
  return heartbeat != null && Date.now() / 1000 - heartbeat <= 90;
}

function statusOf(device) {
  if (!device) return ['无设备登记', 'neutral'];
  if (!isOnline(device)) return ['心跳超时', 'warn'];
  if (device.stopRequired) return device.stopAcknowledged ? ['已停止', 'neutral'] : ['等待停采回执', 'warn'];
  if (device.runRequested === false) return ['已停止', 'neutral'];
  if (device.diagnostic?.state === 'STALLED') return ['在线 · 进度停滞', 'warn'];
  if (device.diagnostic?.state === 'RESTING') return ['计划休息中', 'neutral'];
  if (device.collectionMode === 'HIGH_FREQUENCY' && device.runRequested === true) {
    return [device.currentTaskId ? '高频采集中' : '高频采集 · 待命', 'good'];
  }
  if (device.currentTaskId) return ['正在执行任务', 'good'];
  if (device.runRequested === true) return ['采集中 · 等待任务', 'good'];
  return ({ RUNNING: ['采集中', 'good'], IDLE: ['空闲', 'neutral'], PAUSED: ['已暂停', 'warn'],
    STOPPING: ['停止中', 'warn'], STOPPED: ['已停止', 'neutral'], ERROR: ['异常', 'danger'] })[device.status] || ['心跳在线', 'good'];
}

function shortDeviceId(id = '') {
  return id.length > 16 ? id.slice(0, 12) + '…' : id;
}

function commandDescription(command) {
  if (!command || command.status === 'CANCELLED') return '';
  if (command.switching) {
    if (command.status === 'FAILED') return `切换失败：${command.error || '请检查手机权限'}`;
    const source = command.action === 'STOP';
    if (command.status === 'QUEUED') return command.switchExpired ? '切换已超时，请检查设备连接' : source
      ? '切换中，等待原端归还任务并关闭地图' : '切换中，等待目标地图进入前台';
    return source ? '原端已停止，已发出目标端启动指令' : `已切换并启动采集 · ${at(heartbeatSeconds(command.acknowledgedAt))}`;
  }
  const action = { START: '启动', STOP: '停止', RESTART: '重新启动' }[command.action] || command.action;
  return ({ QUEUED: `${action}指令已发送，等待设备执行`, APPLIED: `${action}已执行 · ${at(heartbeatSeconds(command.acknowledgedAt))}`,
    FAILED: `${action}失败：${command.error || '请查看手机端日志'}` })[command.status] || '';
}

function updateHeartbeatAges() {
  for (const node of document.querySelectorAll('[data-heartbeat]')) {
    const age = Math.max(0, Math.floor(Date.now() / 1000 - Number(node.dataset.heartbeat)));
    node.textContent = age < 60 ? `${age} 秒前` : age < 3600 ? `${Math.floor(age / 60)} 分 ${age % 60} 秒前` : `${Math.floor(age / 3600)} 小时 ${Math.floor(age % 3600 / 60)} 分前`;
    node.className = `heartbeat-age state ${age <= 90 ? 'good' : 'warn'}`;
  }
}

let healthId = null, imageUrl = null, imageRequest = 0, showResolved = false;
const deviceById = id => snapshot?.operations?.devices?.find(d => d.id === id);
const healthReadOnly = () => !connected || previewMode || snapshot?.preview || snapshot?.stopDisabled;
const temperature = h => h.tempTenths == null ? '—' : `${(h.tempTenths / 10).toFixed(1)} °C`;
const battery = h => h.battery == null ? '—' : `${h.battery}%${h.charging ? ' 充电中' : h.plugged ? ' 已接电' : ''}`;
const healthName = d => `${d.name} · ${platformNames[d.platform] || d.deviceCode || ''}`;
const captureLabels = { FAILED: '截图失败', PENDING: '等待手机', TIMEOUT: '已超时', READY: '查看截图' };

function renderAlerts(ops) {
  const alerts = ops?.alerts || [];
  const active = alerts.filter(a => !a.closed).length;
  const resolved = alerts.length - active;
  message('alert-count', active ? String(active) : '');
  setText('alert-summary', !ops?.alerts ? '暂无巡检数据' : `${active ? `${active} 项待处理` : '暂无待处理异常'} · 24 小时内解除 ${resolved} 项 · ${ops.wechat ? '已配置企业微信' : '仅站内通知'}`);
  $('alert-toggle').hidden = !resolved;
  $('alert-toggle').setAttribute('aria-expanded', String(showResolved));
  setText('alert-toggle', showResolved ? '隐藏已解除' : '显示已解除');
  $('alert-log').replaceChildren();
  for (const a of alerts) {
    if (a.closed && !showResolved) continue;
    const d = deviceById(a.deviceId);
    const row = element('div', null, 'alert-entry');
    row.append(element('span', a.closed ? '已解除' : '待处理', a.closed ? 'state neutral' : 'state warn'),
      element('strong', a.title), element('span', d ? healthName(d) : a.deviceId),
      element('time', at(a.closed || a.opened, roundTime), 'digits'));
    if (a.notify) row.append(element('span', { PENDING: '待推送', SENT: '已推送', FAILED: '推送失败' }[a.notify], 'quiet'));
    if (a.captureId) row.append(captureButton(a.captureId, a.captureStatus, ''));
    $('alert-log').append(row);
  }
}

function captureButton(id, status, prefix) {
  const button = element('button', prefix + (captureLabels[status] || '暂无图片'));
  button.type = 'button'; button.disabled = status !== 'READY' || Boolean(healthReadOnly());
  button.addEventListener('click', () => showCapture(id));
  return button;
}

function restartText(r) {
  if (r.recoveredAt) return `已恢复入库 · 用时 ${r.recoveredAt - r.startedAt} 秒`;
  if (r.status === 'FAILED') return `失败 · ${r.error || '请检查手机'}`;
  if (r.status === 'CANCELLED') return '已取消';
  if (r.status !== 'APPLIED') return r.releaseComplete ? '等待手机执行' : '正在释放任务';
  return r.claimedAt ? `已领任务 ${at(r.claimedAt)} · 等待首次入库` : '手机已执行 · 等待领任务';
}

function renderHealth(d, initial = false) {
  if (!d) return;
  const h = d.health || {};
  setText('health-title', healthName(d));
  setText('health-time', `${isOnline(d) ? '最近心跳' : '已离线，最后心跳'} ${at(heartbeatSeconds(d.heartbeatAt), roundTime)} · ${d.deviceCode || d.id}`);
  $('health-metrics').replaceChildren();
  const metrics = [ ['电量', battery(h)], ['电池温度', temperature(h)], ['电压', h.voltageMv == null ? '—' : `${h.voltageMv} mV`],
    ['剩余存储', h.freeMb == null ? '—' : `${(h.freeMb / 1024).toFixed(1)} GB`],
    ['网络', { WIFI: 'Wi-Fi', MOBILE: '移动网络', ETHERNET: '有线网络', NONE: '无网络', OTHER: '其他' }[h.network]],
    ['屏幕', h.screenOn == null ? '—' : !h.screenOn ? '息屏' : h.locked ? '已锁定' : '已解锁'],
    ['无障碍', d.accessibilityConnected == null ? '—' : d.accessibilityConnected ? '已连接' : '未连接'],
    ['Shizuku', { READY: '已授权', MISSING: '未安装', STOPPED: '未启动', NEEDS_PERMISSION: '未授权', OUTDATED: '版本过低' }[h.shizuku]],
    ['地图版本', h.mapVersion] ];
  for (const [name, value] of metrics) {
    const field = element('div'); field.append(element('dt', name), element('dd', value || '—')); $('health-metrics').append(field);
  }
  const blocked = !isOnline(d) ? '手机离线' : !h.version ? '请升级手机采集端' : h.capture !== 'READY'
    ? ({ DISABLED: '手机未授权地图截图', HTTPS_REQUIRED: '手机需使用 HTTPS 服务地址', UNSUPPORTED: '需要 Android 14 或更高版本' }[h.capture] || '截图不可用')
    : !d.accessibilityConnected ? '无障碍未连接' : h.locked || !h.screenOn ? '请先解锁手机' : !h.mapForeground ? '地图不在前台' : '';
  setText('capture-note', blocked || '地图在前台，已获手机授权');
  $('capture-now').disabled = Boolean(blocked || healthReadOnly());
  $('capture-history').replaceChildren();
  for (const c of d.captures || []) $('capture-history').append(captureButton(c.id, c.status, `${at(c.requested)} ${c.reason === 'MANUAL' ? '手动' : '异常'} · `));
  $('restart-history').replaceChildren();
  if (!d.restarts?.length) $('restart-history').append(element('p', '暂无重启记录'));
  for (const r of d.restarts || []) $('restart-history').append(element('p', `${at(r.startedAt, roundTime)} ${r.automatic ? '自动' : '手动'} · 释放 ${r.releasedTaskCount} 项 · ${restartText(r)}`));
  if (initial) {
    $('auto-restart').checked = Boolean(d.policy?.autoRestart);
    $('auto-capture').checked = Boolean(d.policy?.autoCapture);
    setText('policy-note', '');
    for (const id of ['auto-restart', 'auto-capture', 'policy-save']) $(id).disabled = Boolean(healthReadOnly() || !h.version);
  }
}

function clearCapture() {
  ++imageRequest;
  $('capture-image').hidden = true; $('capture-image').removeAttribute('src');
  if (imageUrl) URL.revokeObjectURL(imageUrl);
  imageUrl = null;
}

async function showCapture(id = null) {
  if (healthReadOnly()) return;
  clearCapture();
  const token = imageRequest;
  $('capture-dialog').showModal();
  setText('capture-status', id ? '正在读取截图…' : '等待手机截取地图窗口…');
  try {
    if (!id) id = (await request(`/devices/${encodeURIComponent(healthId)}/map-capture`, { method: 'POST' })).id;
    const deadline = Date.now() + 32000;
    while (token === imageRequest && connected && Date.now() < deadline) {
      const response = await fetch(`${endpoint}/map-captures/${encodeURIComponent(id)}`, {
        headers: { 'X-Collector-Monitor-Key': key }, cache: 'no-store', signal: AbortSignal.timeout(8000),
      });
      if (response.status === 202) { await new Promise(resolve => setTimeout(resolve, 1500)); continue; }
      if (!response.ok || response.headers.get('content-type') !== 'image/jpeg') break;
      const blob = await response.blob();
      if (token !== imageRequest || !connected) return;
      imageUrl = URL.createObjectURL(blob);
      $('capture-image').src = imageUrl; $('capture-image').hidden = false;
      setText('capture-status', ''); return;
    }
  } catch { /* Keep errors inside the image dialog. */ }
  if (token === imageRequest) setText('capture-status', '截图未取得或已过期。请检查手机授权、网络和地图前台状态。');
}

$('capture-now').addEventListener('click', () => showCapture());
$('capture-close').addEventListener('click', () => $('capture-dialog').close());
$('capture-dialog').addEventListener('close', clearCapture);
$('health-close').addEventListener('click', () => $('health-dialog').close());
$('health-dialog').addEventListener('close', () => { healthId = null; });
$('alert-toggle').addEventListener('click', () => { showResolved = !showResolved; renderAlerts(snapshot?.operations); });
$('policy-save').addEventListener('click', async () => {
  if (!healthId || healthReadOnly()) return;
  const id = healthId;
  $('policy-save').disabled = true;
  try {
    await request(`/devices/${encodeURIComponent(id)}/policy`, { method: 'POST', body: {
      autoRestart: $('auto-restart').checked, autoCapture: $('auto-capture').checked,
    } });
    if (id === healthId) setText('policy-note', '设置已保存');
    await refresh({ force: true });
  } catch { if (id === healthId) setText('policy-note', '保存失败，请重试'); }
  finally { if (id === healthId) $('policy-save').disabled = false; }
});

function renderDevices(view, ingestion, operations) {
  if (!connected) {
    if ($('capture-dialog').open) $('capture-dialog').close();
    if ($('health-dialog').open) $('health-dialog').close();
  }
  renderAlerts(operations);
  if (healthId) renderHealth(deviceById(healthId));
  const table = $('device-table');
  const lanes = [...(view?.phones ?? []).flatMap(phone => Object.values(phone.apps)), ...(view?.unassigned ?? [])];
  const visibleIds = new Set(lanes.flatMap(lane => lane.registrationIds));
  const registered = new Map((operations?.devices ?? []).filter(device => !view || visibleIds.has(device.id)).map(device => [device.id, device]));
  const focused = document.activeElement?.closest('tr[data-device]');
  const focusId = focused?.dataset.device;
  const focusAction = focused ? document.activeElement.dataset.action : null;
  const identities = new Map();
  const missing = [];
  const history = [];
  for (const phone of view?.phones ?? []) {
    for (const lane of Object.values(phone.apps)) {
      for (const id of lane.registrationIds) identities.set(id, phone);
      for (const id of lane.clientIds.filter(id => !registered.has(id))) history.push({ id, platform: lane.platform, phone });
      if (lane.expected && !lane.clientIds.length) missing.push({ platform: lane.platform, phone });
    }
  }
  for (const lane of view?.unassigned ?? []) {
    for (const id of lane.clientIds.filter(id => !registered.has(id))) history.push({ id, platform: lane.platform, phone: null });
  }
  const devices = [...registered.values()].sort((a, b) => Number(isOnline(b)) - Number(isOnline(a)) || a.name.localeCompare(b.name));
  const online = devices.filter(isOnline).length;
  const pending = devices.filter(d => d.command?.status === 'QUEUED').length;
  setText('device-summary', operations ? `${devices.length} 个采集客户端 · ${online} 个心跳在线 · ${pending} 个指令待回执` : '等待设备数据');
  setText('device-window', `近 ${intervalMinutes} 分钟速度`);
  setText('device-foot', '固定采集：百度首采，腾讯补缺，高德兜底。心跳超过 90 秒标记超时；速度按正式站点的实际入库快照折算（站次/小时）。'
    + (view?.inventoryError ? ' 手机名单读取失败。' : ''));
  for (const body of [...table.tBodies]) body.remove();
  const body = table.createTBody();

  function addRow(id, platform, phone, device = null) {
    if (!Object.hasOwn(platformNames, platform)) platform = 'UNCLASSIFIED';
    const row = body.insertRow();
    row.dataset.appRow = '';
    if (device) row.dataset.device = id;
    const name = element('th', null, 'device-name'); name.scope = 'row';
    name.append(element('strong', phone?.name || device?.name || '手机归属待核实'));
    const code = element('span', device?.deviceCode || shortDeviceId(id) || '尚未登记', 'cell-note digits');
    code.title = [id, phone?.id].filter(Boolean).join(' · '); name.append(code); row.append(name);
    const app = row.insertCell();
    const label = element('span', null, 'device-app-label');
    label.append(element('i', null, `platform-dot ${platform.toLowerCase()}`), element('strong', platformNames[platform] || '待核实'));
    app.append(label, element('span', modes[platform] || '模式待核实', 'cell-note'));
    if (device?.appVersion) app.append(element('span', `v${device.appVersion}`, 'cell-note digits'));

    const state = row.insertCell();
    const [text, tone] = statusOf(device);
    state.append(element('span', device ? text : id ? '仅有入库记录' : text, `state ${tone}`));
    if (device?.diagnostic) {
      const d = device.diagnostic;
      const steps = { AFTER_REST: '百度轮休结束后仍未领取', WAIT_CLAIM: '有任务可领，仍在等领', CLAIMED: '领取后等待开始', EXECUTING: '执行中未见新进展', SAVING: '保存入库', RETURNING: '返回搜索页', ...stageNames };
      const note = d.state === 'RESTING' ? '预计 ' + at(d.until, minutes) + ' 结束休息' : (steps[d.step] || '任务未见新进展') + ' · ' + duration(d.seconds);
      state.append(element('span', note, 'cell-note ' + (d.state === 'STALLED' ? 'stall-note' : '')));
    }
    if (device?.currentTaskId) {
      const task = element('span', shortDeviceId(device.currentTaskId), 'cell-note digits');
      task.title = `在途任务：${device.currentTaskId}`; state.append(task);
    }
    if (device?.accessibilityConnected === false) state.append(element('span', '请在手机上开启无障碍', 'cell-note state warn'));
    const reading = ingestion?.devices?.[id];
    const windows = platform === 'UNCLASSIFIED' ? reading?.unclassified : reading?.windows?.[platform];
    const count = ingestion?.total ? windows?.[intervalMinutes]?.snapshots ?? 0 : null;
    const quantity = row.insertCell(); quantity.className = 'number digits';
    quantity.append(element('strong', digits(ratePerHour(count, intervalMinutes))));
    quantity.append(element('span', '站次/小时', 'cell-note'));
    quantity.append(element('span', count == null ? '入库数据不可用' : `${digits(count)} 条快照`, 'cell-note'));
    const heartbeat = row.insertCell(); heartbeat.className = 'digits heartbeat';
    const stamp = heartbeatSeconds(device?.heartbeatAt);
    if (stamp != null) {
      const age = element('span', '', 'heartbeat-age'); age.dataset.heartbeat = stamp;
      heartbeat.append(age, element('span', at(stamp), 'cell-note'));
      heartbeat.title = `${at(stamp, date)} ${at(stamp)}（北京时间）`;
    } else heartbeat.append(element('span', device ? '尚无心跳' : '无登记心跳', 'state neutral'));
    if (device?.health?.version) heartbeat.append(element('span', `${battery(device.health)} · ${temperature(device.health)}`, 'cell-note'));
    const last = reading?.latestByPlatform?.[platform];
    const latest = row.insertCell(); latest.className = 'digits';
    latest.append(element('span', last ? at(last) : ingestion ? '未查到' : '—'));
    if (last && at(last, date) !== at(ingestion?.cutoff, date)) latest.append(element('span', at(last, date), 'cell-note'));
    const controls = row.insertCell(); controls.className = 'device-controls';
    const request = deviceRequests.get(id);
    if (request && device?.command?.requestId === request.requestId && device.command.releaseComplete !== false && !request.sending) {
      deviceRequests.delete(id); deviceFeedback.delete(id);
    }
    const current = deviceRequests.get(id);
    const actions = element('div', null, 'device-actions');
    const unsupported = !device?.remoteControlSupported || !modes[platform];
    const destination = platform === 'AMAP' ? '百度' : '高德';
    const switchProblem = device?.switchProblem ?? '请先更新调度服务和两端采集程序';
    for (const action of ['START', 'STOP', 'RESTART', 'SWITCH']) {
      const retry = current?.unknown && current.action === action;
      const label = { START: '开始', STOP: '停止', RESTART: '重新启动', SWITCH: `切到${destination}` }[action];
      const button = element('button', retry ? `重试${label}` : label, action === 'STOP' ? 'device-stop' : action === 'RESTART' ? 'device-restart' : 'device-start');
      button.type = 'button'; button.dataset.action = action;
      button.disabled = !connected || previewMode || snapshot?.stopDisabled || unsupported || sendingStop || Boolean(current?.sending)
        || Boolean(current?.unknown && current.action !== action) || snapshot?.operations?.fleet?.releaseComplete === false
        || action === 'RESTART' && !device?.restartSupported;
      button.setAttribute('aria-label', `${label}${phone?.name || device?.name || ''}的${platformNames[platform] || ''}采集`);
      button.title = previewMode ? '预览模式，不能控制设备' : unsupported ? '请先升级手机端 App' : action === 'START' ? `开始${modes[platform]}${isOnline(device) ? '' : '，等待设备联网后执行'}` : '仅停止此采集客户端并释放它的在途任务';
      if (action === 'RESTART') button.title = !device?.restartSupported ? '请先升级手机端 App 以支持重新启动' : '释放当前任务，通过 Shizuku 关闭并重新打开地图，保留当前采集模式继续采集';
      if (action === 'SWITCH') {
        button.className = 'device-switch';
        button.disabled ||= !retry && (Boolean(switchProblem) || !isOnline(device) || device?.command?.status === 'QUEUED');
        button.title = retry ? '重试同一条切换请求' : switchProblem || `归还当前任务并关闭地图，再启动本机${destination}采集`;
        button.setAttribute('aria-label', `${phone?.name || device?.name || ''}切换到${destination}采集`);
      }
      button.addEventListener('click', () => sendDeviceCommand(id, action));
      actions.append(button);
    }
    controls.append(actions);
    if (device?.health?.version || device?.restarts?.length) {
      const detail = element('button', '健康与截图', 'health-link');
      detail.type = 'button'; detail.dataset.action = 'HEALTH';
      detail.addEventListener('click', () => { healthId = id; renderHealth(device, true); $('health-dialog').showModal(); });
      controls.append(detail);
      if (device.policy?.autoRestart) controls.append(element('span', ' · 智能重启已开', 'quiet'));
      if (device.command?.action === 'RESTART' && device.restarts?.length) controls.append(element('span', restartText(device.restarts[0]), 'cell-note command-note'));
    }
    const feedback = current?.sending ? '正在提交指令…' : current?.unknown ? '提交结果待确认，请重试同一指令'
      : deviceFeedback.get(id) || (device?.command?.action === 'RESTART' && device.restarts?.length ? '' : commandDescription(device?.command)) || (unsupported ? (device ? '升级 App 后可远程启停' : '无可控制的客户端') : !isOnline(device) ? '设备离线，指令会等待接收' : '');
    for (const [index, cell] of [...row.cells].entries()) cell.dataset.label = ['设备 / 客户端', '采集模式', '运行状态', `近 ${intervalMinutes} 分钟速度`, '设备心跳', '最近入库', '设备操作'][index];
    if (feedback) controls.append(element('span', feedback, `command-note cell-note ${device?.command?.status === 'FAILED' || current?.unknown ? 'state warn' : ''}`));
  }
  for (const device of devices) addRow(device.id, device.platform, identities.get(device.id), device);
  const seen = new Set();
  for (const entry of history) {
    const key = entry.id + '/' + entry.platform;
    if (seen.has(key)) continue;
    seen.add(key); addRow(entry.id, entry.platform, entry.phone);
  }
  for (const entry of missing) addRow('', entry.platform, entry.phone);
  if (!body.rows.length) {
    const empty = body.insertRow().insertCell(); empty.colSpan = 7; empty.className = 'table-empty';
    empty.textContent = connected ? '暂无设备登记，开启手机端无障碍后自动上报' : '登录后查看设备列表';
  }
  updateHeartbeatAges();
  if (focusId && focusAction) {
    const focusedRow = [...body.rows].find(row => row.dataset.device === focusId);
    focusedRow?.querySelector(`[data-action="${focusAction}"]:not(:disabled)`)?.focus({ preventScroll: true });
  }
}

async function sendDeviceCommand(id, action) {
  if (previewMode || !connected || snapshot?.stopDisabled) return;
  const old = deviceRequests.get(id);
  if (old?.sending || old?.unknown && old.action !== action) return;
  const pending = { requestId: old?.requestId || newRequestId(), action, sending: true, unknown: false };
  deviceRequests.set(id, pending); deviceFeedback.delete(id);
  renderDevices(snapshot?.deviceView, snapshot?.ingestion, snapshot?.operations);
  try {
    await request(`/devices/${encodeURIComponent(id)}/command`, { method: 'POST', body: { requestId: pending.requestId, action } });
    deviceRequests.delete(id);
    deviceFeedback.delete(id);
  } catch (error) {
    pending.sending = false;
    if (!error.status || error.status >= 500) pending.unknown = true;
    else {
      deviceRequests.delete(id);
      const errors = { SWITCH_PEER_BUSY: '同机另一端正在采集或执行指令，请从运行端切换', SWITCH_STOPPED: '设备已停采，请手动开始',
        DEVICE_APP_UPGRADE_REQUIRED: '请先升级手机端 App', DEVICE_RESTART_UPGRADE_REQUIRED: '请先升级手机端 App 以支持重新启动', STOP_RELEASE_IN_PROGRESS: '正在释放全停任务，请稍后重试',
        DEVICE_RELEASE_IN_PROGRESS_RETRY_PREVIOUS_REQUEST: '上一条指令仍在释放任务，请重试原指令', REQUEST_ID_CONFLICT: '指令编号冲突，请刷新',
        UNKNOWN_DEVICE_PLATFORM: '设备平台尚未识别，暂不能启停' };
      deviceFeedback.set(id, error.status === 401 ? '登录已失效，请重新登录' : errors[error.message] || (action === 'SWITCH' && error.status === 409 ? error.message : '指令提交失败，请刷新后重试'));
    }
  }
  await refresh({ force: true });
}

function makeUsageDay() {
  const button = element('button', null, 'usage-day');
  button.type = 'button';
  for (const series of ['calls', 'tokens']) {
    const measure = element('span', null, `usage-measure usage-${series}`);
    const plot = element('span', null, 'usage-plot');
    plot.append(element('i', null, 'usage-bar'));
    measure.append(element('span', null, 'usage-label digits'), plot);
    button.append(measure);
  }
  button.append(element('span', null, 'usage-date digits'));
  button.addEventListener('click', () => {
    selectedUsageDate = button.dataset.date;
    renderRecoveryUsage(snapshot?.operations?.recovery, true);
  });
  return button;
}

function updateUsageBar(button, series, count, maximum, partial = false) {
  const measure = button.querySelector(`.usage-${series}`);
  measure.dataset.state = count == null ? 'missing' : count === 0 ? 'zero' : 'value';
  measure.dataset.partial = String(partial);
  measure.querySelector('.usage-label').textContent = count >= 10_000 ? compactUsage.format(count) : count ?? '—';
  measure.style.setProperty('--bar-height', `${count > 0 ? count / maximum * 100 : 0}%`);
}

function renderRecoveryUsage(recovery, visible) {
  const days = visible ? recovery?.daily ?? [] : [];
  const today = days.at(-1);
  const todayValue = $('ai-tokens');
  todayValue.textContent = today?.calls && today.totalTokens == null ? '未上报' : digits(today?.totalTokens);
  todayValue.dataset.missing = String(today?.totalTokens == null);
  const isPartial = today && today.usageReported > 0 && today.usageReported < today.calls;
  message('ai-usage-coverage', isPartial ? `${digits(today.usageReported)} / ${digits(today.calls)} 次调用已上报用量` : '');
  $('usage-chart').hidden = $('usage-readout').hidden = !today;
  $('usage-empty').hidden = Boolean(today);
  if (!today) {
    setText('usage-empty', !connected ? '登录后查看调用与消耗'
      : !recovery ? '调用与消耗暂不可用'
        : visible ? '暂无每日用量统计' : '等待百度客户端上报');
    return;
  }

  const selected = days.find(day => day.date === selectedUsageDate) ?? today;
  const callsMax = Math.max(1, ...days.map(day => day.calls));
  const tokensMax = Math.max(1, ...days.map(day => day.totalTokens ?? 0));
  const container = $('usage-days');
  if (container.children.length !== days.length) container.replaceChildren(...days.map(makeUsageDay));
  for (const [index, day] of days.entries()) {
    const button = container.children[index];
    const report = day.totalTokens == null ? 'Token 用量未上报' : `${digits(day.totalTokens)} Token`;
    const partial = day.usageReported > 0 && day.usageReported < day.calls;
    const label = `${day.date}，${digits(day.calls)} 次调用，${report}`
      + (partial ? `，已上报 ${digits(day.usageReported)} / ${digits(day.calls)} 次用量` : '');
    button.dataset.date = day.date;
    button.setAttribute('aria-pressed', String(day === selected));
    button.setAttribute('aria-label', label);
    button.title = label;
    button.querySelector('.usage-date').textContent = day.date.slice(5).replace('-', '/');
    updateUsageBar(button, 'calls', day.calls, callsMax);
    updateUsageBar(button, 'tokens', day.totalTokens, tokensMax, partial);
  }
  const total = `${selected.date.slice(5).replace('-', '/')} · ${digits(selected.calls)} 次调用 · `
    + (selected.totalTokens == null ? 'Token 用量未上报' : `${digits(selected.totalTokens)} Token`);
  const parts = selected.totalTokens == null ? '已上报 0 / ' + digits(selected.calls) + ' 次用量'
    : `输入 ${digits(selected.promptTokens)} · 输出 ${digits(selected.completionTokens)}`
      + (selected.usageReported < selected.calls ? ` · 已上报 ${digits(selected.usageReported)} / ${digits(selected.calls)} 次` : '');
  if ($('usage-readout-total').textContent !== total) setText('usage-readout-total', total);
  if ($('usage-readout-detail').textContent !== parts) setText('usage-readout-detail', parts);
}

function renderRecovery(operations, { appended = false } = {}) {
  const recovery = operations?.recovery;
  const supported = operations?.devices.filter(d => d.recoveryTelemetry) ?? [];
  const visible = Boolean(recovery && (recovery.since || supported.length));
  setText('ai-calls', digits(visible ? recovery.todayCalls : null));
  setText('ai-resumed', digits(visible ? recovery.todayOutcomes.RESUMED ?? 0 : null));
  setText('ai-review', digits(visible ? recovery.todayAttention : null));
  renderRecoveryUsage(recovery, visible);
  setText('ai-note', !connected ? 'deepseek-v4-flash · 百度采集'
    : !recovery ? '恢复日志服务暂不可用'
      : !visible ? '百度客户端尚未接入遥测 · 高德未接入模型'
        : `${recovery.model} · ${supported.length} 个百度客户端支持上报 · ${supported.filter(d => d.recoveryEnabled === true).length} 个已启用`);
  const filter = $('device-filter');
  const selected = filter.value;
  const candidates = operations?.devices.filter(d => d.platform === 'BAIDU') ?? [];
  const phoneLabels = new Map();
  for (const phone of snapshot?.deviceView?.phones ?? []) {
    for (const id of phone.apps.BAIDU?.registrationIds ?? []) {
      phoneLabels.set(id, `${phone.name} · ${shortDeviceId(phone.id)}`);
    }
  }
  filter.replaceChildren(new Option('全部客户端', ''),
    ...candidates.map(d => new Option(phoneLabels.get(d.id) || d.name || d.id, d.id)));
  if (candidates.some(d => d.id === selected)) filter.value = selected;
  filter.disabled = !visible;
  $('outcome-filter').disabled = !visible;
  $('days-filter').disabled = !visible;
  const logs = $('logs');
  const open = new Set([...logs.querySelectorAll('details[open]')].map(node => node.dataset.event));
  const preservedScroll = logs.scrollTop;
  logs.replaceChildren();
  const rows = [...new Map([...olderEvents, ...(recovery?.events ?? [])].map(event => [event.event_id, event])).values()].sort((a, b) => b.event_id - a.event_id);
  for (const event of rows) {
    const details = element('details');
    details.dataset.event = event.event_id;
    details.open = open.has(String(event.event_id));
    const summary = element('summary');
    const callFailed = event.outcome === 'NO_ACTION' && modelErrors.has(event.model_status);
    const outcome = callFailed ? modelNames[event.model_status] : outcomeNames[event.outcome] || '未知结果';
    const tone = event.outcome === 'RESUMED' ? 'good' : (callFailed || ['NEEDS_REVIEW', 'REJECTED'].includes(event.outcome)) ? 'warn' : 'neutral';
    const stamp = $('days-filter').value === '7' ? `${at(event.received_at, date).slice(5)} ${at(event.received_at, minutes)}` : at(event.received_at);
    summary.append(element('time', stamp, 'log-time digits'),
      element('span', `${phoneLabels.get(event.device_id) || event.device_name || event.device_id} · ${causeNames[event.cause] || '恢复触发'}`, 'log-main'),
      element('span', outcome, `state ${tone}`));
    const detail = element('div', null, 'log-detail');
    const http = event.http_status == null ? '' : ` · HTTP ${event.http_status}`;
    const elapsed = event.model_ms == null ? '' : ` · ${digits(event.model_ms)} 毫秒`;
    detail.append(element('p', `${stageNames[event.stage] || event.stage} · ${modelNames[event.model_status] || event.model_status}${http}${elapsed}`),
      element('p', `建议动作 ${actionNames[event.action] || '—'} · 已执行 ${digits(event.applied_actions)} 步`));
    detail.append(element('p', event.total_tokens == null ? 'Token 用量未上报'
      : `Token 合计 ${digits(event.total_tokens)} · 输入 ${digits(event.prompt_tokens)} · 输出 ${digits(event.completion_tokens)}`, 'digits'));
    if (event.outcome === 'RESUMED') detail.append(element('p', '已确认回到百度地图首页，采集继续。'));
    if (event.outcome === 'NEEDS_REVIEW') detail.append(element('p', '未确认回到百度地图首页，等待设备端处理。'));
    details.append(summary, detail);
    logs.append(details);
  }
  if (!rows.length) logs.append(element('div', visible ? '所选时间内没有符合条件的上报日志' : '等待客户端上报恢复事件', 'empty small'));
  logs.scrollTop = preservedScroll;
  if (!appended && !olderEvents.length) nextBefore = recovery?.nextBefore ?? null;
  $('more-wrap').hidden = nextBefore == null || !rows.length;
}

function stopReady(fleet) {
  return Boolean(fleet && (!fleet.releaseComplete || stopRequestId || fleet.generation === 0 || fleet.allowedDevices > 0));
}

function render() {
  if (!connected) clearCompetitors();
  if (!snapshot) {
    clearTencent(connected ? '等待监控刷新' : '登录后查看腾讯补采任务');
    if (!connected) { txPage = 1; $('tx-filter').value = ''; }
  }
  const ingestion = snapshot?.ingestion;
  const operations = snapshot?.operations;
  const fleet = operations?.fleet;
  const preview = snapshot?.preview;
  $('preview-banner').hidden = !preview;
  setText('preview-note', preview || '');
  message('notice', interactionNotice || (failure ? isCompetitorPage() && competitorData ? '刷新失败，当前显示上次查询结果。' : '刷新失败，当前数据暂不可用。' : isCompetitorPage() ? ''
    : connected && !ingestion ? '暂未取得真实入库数据，速度和覆盖率显示为 —。'
      : connected && !operations ? '暂未取得设备与恢复日志，停采按钮暂不可用。' : ''));
  if (failure) setText('sync-state', '刷新失败');
  else if (ingestion) setText('sync-state', `数据截止 ${at(ingestion.cutoff)} · 北京时间`);
  else setText('sync-state', connected ? '等待读取入库' : '等待登录');
  $('sync-state').dataset.tone = failure || (connected && (!ingestion || !operations)) ? 'warn' : ingestion ? 'good' : 'neutral';
  $('operator').textContent = preview ? '本机预览' : connected ? '退出监控' : '监控登录';
  $('operator').disabled = Boolean(preview);
  $('refresh').disabled = !connected;
  if (fleet?.releaseComplete && stopRequestId === fleet.requestId) stopRequestId = null;
  if (fleet?.generation > 0) {
    message('fleet', fleet.releaseComplete
      ? `停采指令 #${fleet.generation} · 已处理 ${digits(fleet.releasedTasks)} 个在途任务 · ${digits(fleet.acknowledged)} 个客户端已回执 / ${digits(fleet.pending)} 个待回执`
      : `停采指令 #${fleet.generation} · 已暂停派发，等待服务端处理在途任务`);
    if (fleet.retryRequestId) stopRequestId = fleet.retryRequestId;
  } else message('fleet', '');
  $('stop').disabled = !stopReady(fleet) || sendingStop || Boolean(snapshot?.stopDisabled);
  $('stop').title = snapshot?.stopDisabled ? '本机只读预览' : '';
  setText('stop-label', sendingStop ? '发送中…' : stopRequestId ? '重试停采指令' : '停止全部采集');
  const metricValues = { total: ingestion?.speed?.total, ...ingestion?.speed?.platforms };
  setText('speed-window', ingestion
    ? `近 ${intervalMinutes} 分钟 · ${at(ingestion.cutoff - intervalMinutes * 60)}–${at(ingestion.cutoff)}`
    : `近 ${intervalMinutes} 分钟 · 实际采集端`);
  for (const el of document.querySelectorAll('[data-metric]')) {
    const period = measure(metricValues[el.dataset.metric], intervalMinutes);
    const last = metricValues[el.dataset.metric]?.latestAt;
    el.querySelector('.rate').textContent = digits(ratePerHour(period?.snapshots, intervalMinutes));
    el.querySelector('.metric-detail').textContent = period
      ? period.snapshots === 0 && el.dataset.metric !== 'total'
        ? `最近入库 ${last ? `${at(last, date)} ${at(last)}` : '未查到'}`
        : `${digits(period.snapshots)} 条快照 · 涉及 ${digits(period.stations)} 站`
      : ingestion?.speed ? '该时段数据暂不可用' : ingestion ? '正式名单待核实' : '等待入库数据';
  }
  const today = ingestion?.total?.today;
  const devicesPage = isDevicesPage();
  const competitorPage = isCompetitorPage();
  const overviewPage = !devicesPage && !isOutstandingPage() && !competitorPage;
  $('overview-view').hidden = !overviewPage;
  $('devices-view').hidden = !devicesPage;
  $('high-frequency-view').hidden = !competitorPage;
  $('nav-overview').setAttribute('aria-current', overviewPage ? 'page' : 'false');
  $('nav-devices').setAttribute('aria-current', devicesPage ? 'page' : 'false');
  $('nav-high-frequency').setAttribute('aria-current', competitorPage ? 'page' : 'false');
  setText('page-title', competitorPage ? '高频采集' : devicesPage ? '采集设备' : '采集监控台');
  setText('finding', devicesPage ? '查看设备速度、心跳与运行状态，逐台启停采集。'
    : today ? `今日 ${digits(today.stations)} 个站点已有新数据，${digits(today.outstanding)} 个站点尚未入库。`
      : '固定站点由百度首采，腾讯补缺，高德兜底。');
  renderOverview(ingestion);
  renderOutstanding();
  drawTrend(ingestion);
  renderDevices(snapshot?.deviceView, ingestion, operations);
  if (!operations) olderEvents = [];
  renderRecovery(operations);
  let note = '今日覆盖按站点去重，速度按执行采集的 App 统计；同站多次入库计入站次。';
  const dispatch = ingestion?.fixedDispatch;
  if (dispatch) note += ` 今日补采入库 · 腾讯 ${digits(dispatch.tencentToday.stations)} 站 · 高德 ${digits(dispatch.fallbackToday?.stations)} 站。速度图仅统计百度与高德。`;
  const unclassified = measure(ingestion?.speed?.unclassified, intervalMinutes);
  if (unclassified?.snapshots) note += ` 另有 ${digits(unclassified.snapshots)} 条正式站点快照的采集端待核实。`;
  const outside = measure(ingestion?.outside, intervalMinutes);
  if (outside) {
    note += ` 名单外快照近 ${intervalMinutes} 分钟 ${digits(outside.snapshots)} 条 / ${digits(outside.stations)} 站，今日 ${digits(ingestion.outside.today.snapshots)} 条 / ${digits(ingestion.outside.today.stations)} 站。`;
  }
  if (ingestion?.unassignedStations) note += ` ${digits(ingestion.unassignedStations)} 个站点归属待核实，今日收到 ${digits(ingestion.unassigned.today.snapshots)} 条快照。`;
  if (ingestion && !ingestion.total) note += ' 未能核实固定站点名单和活动批次。';
  if (competitorPage) {
    renderCompetitorStatus();
    note = '可回看最近 12 轮。枪数每轮重采，分时电价可复用当日有效记录，展示各时段的总价范围。在线表示近 3 分钟内连接过高频队列。';
  }
  setText('data-note', note);
}

window.addEventListener('hashchange', routeChanged);
$('quality-link').addEventListener('click', event => { if (!snapshot?.ingestion?.quality) event.preventDefault(); });
$('outstanding-link').addEventListener('click', event => { if (!snapshot?.ingestion?.total?.today) event.preventDefault(); });
$('outstanding-filters').addEventListener('submit', event => {
  event.preventDefault();
  const params = new URLSearchParams(outstandingParams);
  for (const field of ['page', 'platform', 'q']) params.delete(field);
  if ($('outstanding-platform').value) params.set('platform', $('outstanding-platform').value);
  if ($('outstanding-search').value.trim()) params.set('q', $('outstanding-search').value.trim());
  navigateOutstanding(params);
});
$('outstanding-platform').addEventListener('change', () => {
  const params = new URLSearchParams(outstandingParams);
  params.delete('page');
  if ($('outstanding-platform').value) params.set('platform', $('outstanding-platform').value); else params.delete('platform');
  navigateOutstanding(params);
});
$('outstanding-clear').addEventListener('click', () => {
  $('outstanding-search').value = '';
  $('outstanding-platform').value = '';
  navigateOutstanding(new URLSearchParams());
});
for (const suffix of ['', '-top']) {
  for (const [id, change] of [['outstanding-prev', -1], ['outstanding-next', 1]]) {
    $(id + suffix).addEventListener('click', () => {
      if (!outstandingSnapshot) return;
      const params = new URLSearchParams(outstandingParams);
      params.set('page', outstandingSnapshot.page + change);
      navigateOutstanding(params);
    });
  }
}

$('auth-form').addEventListener('submit', async event => {
  event.preventDefault();
  const providedKey = $('monitor-key').value.trim();
  $('auth-submit').disabled = true;
  message('auth-error', '');
  try {
    const result = await request('', { providedKey });
    key = providedKey;
    $('auth-dialog').close();
    apply(result);
  } catch (error) {
    message('auth-error', error.message === 'COLLECTOR_MONITOR_KEY_NOT_CONFIGURED' ? '采集服务尚未配置登录密码。'
      : error.status === 401 ? '登录密码不正确。' : '连接失败，请稍后重试。');
  } finally {
    $('auth-submit').disabled = false;
  }
});
$('auth-dialog').addEventListener('close', () => { $('monitor-key').value = ''; });
$('auth-cancel').addEventListener('click', () => $('auth-dialog').close());
function logout() {
  fetchNumber++;
  clearReviewSession();
  key = '';
  snapshot = null;
  olderEvents = [];
  connected = false;
  outstandingFetchNumber++;
  outstandingSnapshot = null;
  outstandingLoading = false;
  confirmation = null;
  unacknowledged = null;
  review = null;
  reviewMessage = '';
  failure = false;
  interactionNotice = '';
  stopRequestId = null;
  render();
}
$('operator').addEventListener('click', () => connected ? logout() : showAuth());
$('refresh').addEventListener('click', () => refresh());
$('review-start').addEventListener('click', () => {
  if ($('review-start').disabled || !outstandingSnapshot) return;
  const { listVersion, total, platforms } = outstandingSnapshot;
  confirmation = unacknowledged?.listVersion === listVersion ? unacknowledged : { listVersion, requestId: newRequestId().slice(4) };
  setText('review-description', '本次核对整份名单，共 ' + digits(total) + ' 站（百度 ' + digits(platforms.BAIDU) + '、高德 ' + digits(platforms.AMAP) + '），包含所有分页和筛选外的站点。');
  $('review-dialog').showModal();
});
$('review-cancel').addEventListener('click', () => $('review-dialog').close());
$('review-confirm').addEventListener('click', async () => {
  if (!confirmation || reviewSending || !connected || !threeDayList() || previewMode || snapshot?.preview) return;
  const body = confirmation;
  confirmation = null;
  $('review-dialog').close();
  reviewSending = true;
  unacknowledged = body;
  reviewMessage = '正在提交核名…';
  renderOutstanding();
  try {
    const job = await request('/name-review', { method: 'POST', body });
    if (!connected || unacknowledged !== body) return;
    rememberReview(job.jobId);
    unacknowledged = null;
    reviewMessage = '';
    reviewPage = 1;
    $('review-results').open = true;
  } catch (error) {
    if (!connected || unacknowledged !== body) return;
    if (error.status === 409) unacknowledged = null;
    if (error.message === 'NAME_REVIEW_LIST_CHANGED') reviewMessage = '名单已变化，请查看刷新后的名单再确认。';
    else if (error.message === 'NAME_REVIEW_BUSY') reviewMessage = '已有核名在运行，进度会自动更新。';
    else if (error.message.startsWith('NAME_REVIEW_KEY_MISSING')) reviewMessage = '采集服务缺少所需地图 Key，请检查配置。';
    else reviewMessage = '提交结果待确认。刷新可查看进度，再次提交会复用本次请求。';
  } finally {
    reviewSending = false;
    checkSubmittedReview();
    outstandingFetchNumber++;
    outstandingLoading = false;
    await loadOutstanding();
  }
});
for (const kind of ['tasks', 'archive']) {
  $('catalog-' + kind).addEventListener('click', () => openStationList(kind));
}
$('review-changed').addEventListener('click', () => {
  if (!review || review.running) return;
  if (awaitedReview === review.jobId) rememberReview(null);
  openStationList('changed', review.jobId);
});
$('station-list-filter').addEventListener('submit', event => {
  event.preventDefault();
  if (!stationList || stationList.kind === 'changed') return;
  stationList.query = $('station-list-query').value.trim();
  loadStationList();
});
$('station-list-prev').addEventListener('click', () => loadStationList(stationList.page - 1));
$('station-list-next').addEventListener('click', () => loadStationList(stationList.page + 1));
$('station-list-retry').addEventListener('click', () => loadStationList(stationList.requestedPage));
$('station-list-close').addEventListener('click', () => $('station-list-dialog').close());
$('station-list-dialog').addEventListener('close', () => {
  if ($('station-list-dialog').open) return;
  listRequestNumber++;
  stationList = null;
  $('station-list-items').replaceChildren();
  if (threeDayList()) renderReview(outstandingSnapshot);
});
for (const [id, delta] of [['review-prev', -1], ['review-next', 1]]) {
  $(id).addEventListener('click', () => { if (review && !outstandingLoading) { reviewPage = review.page + delta; loadOutstanding(); } });
}
const speedControls = [$('window-picker'), $('device-window-picker')].flatMap(picker => [...picker.querySelectorAll('button')]);
for (const control of speedControls) {
  control.addEventListener('click', () => {
    intervalMinutes = Number(control.dataset.window);
    for (const button of speedControls) button.setAttribute('aria-pressed', String(Number(button.dataset.window) === intervalMinutes));
    render();
  });
}
for (const id of ['days-filter', 'device-filter', 'outcome-filter']) {
  $(id).addEventListener('change', () => {
    // Invalidate any poll that began before the filter changed.
    fetchNumber++;
    $('refresh').disabled = false;
    refresh({ resetLogs: true });
  });
}
$('load-more').addEventListener('click', async () => {
  const query = eventParams();
  $('load-more').disabled = true;
  try {
    const result = await request(eventParams(nextBefore));
    if (query !== eventParams() || !connected || !result.operations) return;
    olderEvents.push(...result.operations.recovery.events);
    nextBefore = result.operations.recovery.nextBefore;
    renderRecovery(snapshot.operations, { appended: true });
  } catch {
    message('notice', '加载较早的日志失败，请刷新后重试。');
  } finally {
    $('load-more').disabled = false;
  }
});
$('stop').addEventListener('click', () => $('stop-dialog').showModal());
$('stop-cancel').addEventListener('click', () => $('stop-dialog').close());
$('stop-confirm').addEventListener('click', async () => {
  if (sendingStop || !connected || snapshot?.stopDisabled || !stopReady(snapshot?.operations?.fleet)) return;
  $('stop-dialog').close();
  sendingStop = true;
  interactionNotice = '';
  // Preserve the same ID across network retries. The server exposes a pending ID after a partial release.
  stopRequestId ||= `web-${Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('')}`;
  render();
  try {
    const result = await request('/stop-all', { method: 'POST', body: { requestId: stopRequestId } });
    stopRequestId = null;
    await refresh({ force: true });
    if (snapshot?.operations?.fleet?.generation < result.stopGeneration || !snapshot?.operations) {
      interactionNotice = `停采指令 #${result.stopGeneration} 已提交，服务端已处理 ${digits(result.releasedTaskCount)} 个在途任务。请刷新读取设备回执。`;
    }
  } catch (error) {
    await refresh({ force: true });
    if (stopRequestId) {
      interactionNotice = error.status === 401 ? '登录已失效，请重新登录。' : '停采结果待确认。再次提交将沿用同一条指令。';
    }
  } finally {
    sendingStop = false;
    render();
  }
});

const chart = $('trend');
function selectTrend(event) {
  const length = snapshot?.ingestion?.trend?.length ?? 0;
  if (!length || !chartPlot) return;
  const { start, span } = chartPlot;
  const index = Math.max(0, Math.min(length - 1, Math.floor((event.offsetX - start) / span)));
  if (index === chartIndex) return;
  chartIndex = index;
  drawTrend(snapshot.ingestion);
}
function clearTrendSelection() {
  if (chartIndex == null) return;
  chartIndex = null;
  drawTrend(snapshot?.ingestion);
}
chart.addEventListener('pointermove', selectTrend);
chart.addEventListener('pointerdown', selectTrend);
chart.addEventListener('pointerleave', event => { if (event.pointerType !== 'touch') clearTrendSelection(); });
chart.addEventListener('pointercancel', clearTrendSelection);
chart.addEventListener('blur', clearTrendSelection);
chart.addEventListener('keydown', event => {
  if (!['ArrowLeft', 'ArrowRight'].includes(event.key)) return;
  const length = snapshot?.ingestion?.trend?.length ?? 0;
  if (!length) return;
  event.preventDefault();
  chartIndex = Math.max(0, Math.min(length - 1, (chartIndex ?? length - 1) + (event.key === 'ArrowLeft' ? -1 : 1)));
  drawTrend(snapshot.ingestion);
});
new ResizeObserver(() => drawTrend(snapshot?.ingestion)).observe(chart.parentElement);
document.fonts.ready.then(() => drawTrend(snapshot?.ingestion));
$('outstanding-platform').value = outstandingParams.get('platform') || '';
$('outstanding-search').value = outstandingParams.get('q') || '';
render();
if (previewMode) request('').then(apply).catch(() => {
  failure = true;
  render();
});
setInterval(updateHeartbeatAges, 1_000);
setInterval(updateRoundTimer, 1_000);
setInterval(() => { if (!document.hidden) refresh({ automatic: true }); }, 5_000);
if (!previewMode) showAuth();
