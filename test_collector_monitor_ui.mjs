// Run: node --test test_collector_monitor_ui.mjs (Node.js 20+; no external dependencies).
// Set MONITOR_JS_PATH to an older script to verify the regression fails there.
// The minimal DOM covers controls/table rendering; it does not replace browser/layout acceptance.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { webcrypto } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';
import test from 'node:test';

const scriptPath = process.env.MONITOR_JS_PATH || fileURLToPath(new URL('./collector-monitor/monitor.js', import.meta.url));
const source = readFileSync(scriptPath, 'utf8');
const html = readFileSync(new URL('./collector-monitor/index.html', import.meta.url), 'utf8');
const deviceId = 'offline-test-client';
const testMonitorKey = 'offline-test-monitor-key';

// Execute the complete shipped script with DOM events and a strictly offline API.
// Do not replace render(), request(), or any command/state management function.
function createHarness({ firstStop = 'success', restartSupported = true, switchProblem = '', platform = 'BAIDU', unclassifiedSnapshots = null, hash = '', extraRoute, health, alerts, tencent } = {}) {
  let document;
  class Element {
    constructor(tag = 'div') {
      this.tagName = tag.toLowerCase(); this.children = []; this.dataset = {};
      this.listeners = new Map(); this.attributes = {}; this.className = '';
      this.disabled = false; this.hidden = false; this.value = ''; this._text = '';
    }
    set textContent(value) { this._text = String(value ?? ''); this.replaceChildren(); }
    get textContent() { return this._text + this.children.map(node => node.textContent).join(''); }
    append(...nodes) { for (const node of nodes) { node.parentElement = this; this.children.push(node); } }
    replaceChildren(...nodes) { for (const node of this.children) node.parentElement = null; this.children = []; this.append(...nodes); }
    remove() { if (this.parentElement) this.parentElement.children = this.parentElement.children.filter(node => node !== this); this.parentElement = null; }
    setAttribute(name, value) { this.attributes[name] = String(value); }
    removeAttribute(name) { delete this.attributes[name]; }
    addEventListener(name, listener) { if (!this.listeners.has(name)) this.listeners.set(name, []); this.listeners.get(name).push(listener); }
    async dispatch(name) {
      if (name === 'click' && this.disabled) throw new Error(`Clicked a disabled control: ${this.textContent}`);
      await Promise.all((this.listeners.get(name) ?? []).map(listener => listener({ preventDefault() {}, target: this })));
    }
    matches(selector) {
      if (selector.endsWith(':not(:disabled)')) return !this.disabled && this.matches(selector.slice(0, -':not(:disabled)'.length));
      if (selector.startsWith('.')) return this.className.split(/\s+/).includes(selector.slice(1));
      const match = selector.match(/^([a-z]+)?(?:\[([\w-]+)(?:="([^"]*)")?\])?$/);
      if (!match || match[1] && match[1] !== this.tagName) return false;
      if (!match[2]) return true;
      const name = match[2];
      const value = name.startsWith('data-') ? this.dataset[name.slice(5).replace(/-([a-z])/g, (_, letter) => letter.toUpperCase())]
        : name === 'open' ? this.open ? '' : undefined : this.attributes[name];
      return value !== undefined && (match[3] === undefined || value === match[3]);
    }
    querySelectorAll(selector) { return this.children.flatMap(node => [...(node.matches(selector) ? [node] : []), ...node.querySelectorAll(selector)]); }
    querySelector(selector) { return this.querySelectorAll(selector)[0] ?? null; }
    closest(selector) { return this.matches(selector) ? this : this.parentElement?.closest(selector); }
    focus() { document.activeElement = this; }
    showModal() { this.open = true; }
    close() { this.open = false; for (const listener of this.listeners.get('close') ?? []) listener({}); }
    get tBodies() { return this.children.filter(node => node.tagName === 'tbody'); }
    get rows() { return this.children.filter(node => node.tagName === 'tr'); }
    get cells() { return this.children.filter(node => ['td', 'th'].includes(node.tagName)); }
    createTBody() { const body = new Element('tbody'); this.append(body); return body; }
    insertRow() { const row = new Element('tr'); this.append(row); return row; }
    insertCell() { const cell = new Element('td'); this.append(cell); return cell; }
  }
  const root = new Element('body');
  const ids = new Map([...html.matchAll(/<([a-z][\w-]*)\b[^>]*\bid="([^"]+)"/gi)].map(([, tag, id]) => {
    const node = new Element(tag); root.append(node); return [id, node];
  }));
  // The list table ships with a static tbody in the real page.
  ids.get('outstanding-table').createTBody();
  document = { hidden: false, activeElement: null, fonts: { ready: Promise.resolve() },
    getElementById: id => { assert.ok(ids.has(id), `Missing real page element ${id}`); return ids.get(id); },
    createElement: tag => new Element(tag), querySelectorAll: selector => root.querySelectorAll(selector) };
  ids.get('days-filter').value = '1';
  for (const interval of [10, 30, 60]) { const button = new Element('button'); button.dataset.window = String(interval); ids.get('window-picker').append(button); }
  const posts = [], gets = [];
  let command = null;
  const snapshot = () => ({ ingestion: unclassifiedSnapshots == null ? null : {
    cutoff: Math.floor(Date.now() / 1000), total: {},
    devices: { [deviceId]: { unclassified: { 30: { snapshots: unclassifiedSnapshots } } } },
  }, deviceView: null, operations: {
    checkedAt: Math.floor(Date.now() / 1000), recovery: null,
    fleet: { generation: 0, releaseComplete: true, allowedDevices: 1, pending: 0, acknowledged: 0 },
    alerts, devices: [{ id: deviceId, name: 'Offline phone', platform, appVersion: '0.1.75', health,
      heartbeatAt: new Date().toISOString(), status: 'IDLE', remoteControlSupported: true, restartSupported, switchProblem,
      stopRequired: command?.action === 'STOP', stopAcknowledged: command?.status === 'APPLIED',
      command: command ? { ...command } : null }],
  } });
  const response = (status, body) => ({ ok: status >= 200 && status < 300, status, async json() { return structuredClone(body); } });
  const fetch = async (url, options) => {
    const target = new URL(url);
    assert.equal(target.origin, 'https://offline.invalid');
    assert.equal(options.headers['X-Collector-Monitor-Key'], testMonitorKey);
    if (target.pathname === '/api/v1/collector-monitor/tencent') {
      assert.equal(options.method, 'GET');
      return tencent ? tencent(target, response) : response(503, { detail: 'TENCENT_DISABLED' });
    }
    if (extraRoute && target.pathname !== '/api/v1/collector-monitor') {
      return extraRoute(target, options, response);
    }
    if (options.method === 'GET') {
      assert.equal(target.pathname, '/api/v1/collector-monitor'); gets.push(target.href); return response(200, snapshot());
    }
    assert.equal(options.method, 'POST');
    assert.equal(target.pathname, `/api/v1/collector-monitor/devices/${deviceId}/command`);
    const body = JSON.parse(options.body); posts.push(body);
    if (command && !command.releaseComplete) {
      assert.equal(body.requestId, command.requestId, 'Partial STOP must be retried with the durable original ID');
      assert.equal(body.action, 'STOP'); command.releaseComplete = true;
      return response(200, { command });
    }
    command = { commandId: posts.length, ...body, status: 'QUEUED', releaseComplete: true,
      mode: 'DEVICE_DISPATCH', acknowledgedAt: '', error: '' };
    if (body.action === 'SWITCH') Object.assign(command, {action: 'STOP', switching: true});
    if (body.action === 'STOP' && posts.length === 1 && firstStop !== 'success') {
      command.releaseComplete = firstStop === 'completed-before-refresh';
      return response(503, { detail: 'COMMAND_RESULT_UNKNOWN_RETRY_SAME_REQUEST' });
    }
    return response(200, { command });
  };
  const context = vm.createContext({ document, location: { search: '', hash, origin: 'https://offline.invalid' },
    window: { devicePixelRatio: 1, addEventListener() {}, scrollTo() {} }, URL, URLSearchParams, Intl, Date, crypto: webcrypto, fetch,
    AbortSignal: { timeout() { return {}; } }, Option: class extends Element { constructor(text, value) { super('option'); this.textContent = text; this.value = value; } },
    ResizeObserver: class { observe() {} }, setInterval() {}, console });
  vm.runInContext(source, context, { filename: scriptPath });
  return {
    posts, gets, ids,
    async login() { ids.get('monitor-key').value = testMonitorKey; await ids.get('auth-form').dispatch('submit'); },
    row() { return ids.get('device-table').tBodies[0].rows.find(row => row.dataset.device === deviceId); },
    button(action) { return this.row().querySelector(`[data-action="${action}"]`); },
    async click(action) { await this.button(action).dispatch('click'); },
    async refresh() { await ids.get('refresh').dispatch('click'); },
    acknowledge() { command.status = 'APPLIED'; command.acknowledgedAt = new Date().toISOString(); },
  };
}

test('health, alert lifecycle and policy editing survive a refresh without issuing a command', async () => {
  const sent = [];
  const app = createHarness({ health: { version: 1, capture: 'DISABLED', tempTenths: 357, battery: 60 },
    alerts: [{ title: '电量不足', deviceId }, { title: '采集端离线', deviceId, closed: 500 }],
    extraRoute(target, options, response) {
      assert.equal(target.pathname, `/api/v1/collector-monitor/devices/${deviceId}/policy`);
      sent.push(JSON.parse(options.body)); return response(200, {});
    } });
  await app.login();
  assert.equal(app.ids.get('alert-count').textContent, '1');
  assert.doesNotMatch(app.ids.get('alert-log').textContent, /离线/);
  await app.ids.get('alert-toggle').dispatch('click');
  assert.match(app.ids.get('alert-log').textContent, /离线/);
  await app.click('HEALTH');
  assert.match(app.ids.get('health-metrics').textContent, /35.7 °C/);
  assert.equal(app.ids.get('capture-now').disabled, true);
  app.ids.get('auto-restart').checked = true;
  await app.refresh(); await app.ids.get('policy-save').dispatch('click');
  assert.deepEqual(sent, [{ autoRestart: true, autoCapture: false }]);
  assert.equal(app.posts.length, 0);
});

test('partial STOP: 503, GET of unfinished release, same-ID retry, real ACK, then fresh operation', async () => {
  const app = createHarness({ firstStop: 'partial' });
  await app.login(); await app.click('STOP');
  assert.equal(app.posts.length, 1); assert.equal(app.gets.length, 2);
  const originalId = app.posts[0].requestId;
  assert.equal(app.button('STOP').textContent, '重试停止');
  assert.equal(app.button('STOP').disabled, false);
  assert.equal(app.button('START').disabled, true, 'Opposite action must stay blocked while the STOP outcome is unknown');
  await app.refresh();
  assert.equal(app.button('STOP').textContent, '重试停止', 'Repeated polling must retain the pending request');
  await app.click('STOP');
  assert.equal(app.posts[1].requestId, originalId);
  assert.equal(app.button('STOP').textContent, '停止');
  assert.equal(app.button('START').disabled, false);
  assert.match(app.row().textContent, /停止指令已发送，等待设备执行/);
  app.acknowledge(); await app.refresh();
  assert.match(app.row().textContent, /停止已执行/);
  await app.click('STOP');
  assert.notEqual(app.posts[2].requestId, originalId, 'A new operation after success must use a new ID');
});

test('lost STOP response whose release already completed: GET clears retry state normally', async () => {
  const app = createHarness({ firstStop: 'completed-before-refresh' });
  await app.login(); await app.click('STOP');
  assert.equal(app.button('STOP').textContent, '停止');
  assert.equal(app.button('START').disabled, false);
  app.acknowledge(); await app.refresh();
  assert.match(app.row().textContent, /停止已执行/);
  await app.click('STOP');
  assert.notEqual(app.posts[1].requestId, app.posts[0].requestId);
});

test('normal START success and later APPLIED receipt retain normal cleanup and new request IDs', async () => {
  const app = createHarness();
  await app.login(); await app.click('START');
  assert.equal(app.button('START').textContent, '开始');
  assert.equal(app.button('STOP').disabled, false);
  assert.match(app.row().textContent, /启动指令已发送，等待设备执行/);
  app.acknowledge(); await app.refresh();
  assert.match(app.row().textContent, /启动已执行/);
  await app.click('START');
  assert.notEqual(app.posts[1].requestId, app.posts[0].requestId);
});

for (const platform of [null, 'LEGACY_DIAGNOSTIC']) {
  test(`historical platform ${JSON.stringify(platform)} renders as unclassified with disabled remote controls`, async () => {
    const app = createHarness({ platform, unclassifiedSnapshots: 7 });
    await app.login();
    assert.equal(app.ids.get('auth-error').textContent, '', 'Login rendering must not throw');
    assert.match(app.row().textContent, /待核实/);
    assert.match(app.row().textContent, /模式待核实/);
    assert.ok(app.row().querySelector('.unclassified'), 'Unknown platform must use the neutral unclassified marker');
    assert.equal(app.button('START').disabled, true);
    assert.equal(app.button('STOP').disabled, true);
    assert.equal(app.row().cells[3].textContent, '14站次/小时7 条快照', 'Unclassified speed must use its real nonzero receipts');
    await app.refresh();
    assert.notEqual(app.ids.get('sync-state').textContent, '刷新失败');
    assert.ok(app.row(), 'Historical registration must remain visible after polling');
    assert.equal(app.posts.length, 0, 'Rendering and polling must not send device commands');
  });
}

test('completion dialog follows the submitted job even when another review is latest, and opens just once', async () => {
  let ownId;
  let running = true;
  const otherId = 'f'.repeat(32);
  const checked = [];
  const app = createHarness({ hash: '#outstanding?days=3', extraRoute(url, options, respond) {
    if (url.pathname.endsWith('/outstanding-stations')) {
      return respond(200, { total: 2, platforms: { AMAP: 1, BAIDU: 1 }, listVersion: 'b'.repeat(64), items: [], page: 1, pages: 1, pageSize: 50 });
    }
    assert(url.pathname.endsWith('/name-review'));
    if (options.method === 'POST') {
      ownId = JSON.parse(options.body).requestId;
      return respond(202, { jobId: ownId });
    }
    const id = url.searchParams.get('jobId');
    if (id) {
      assert.equal(id, ownId);
      assert.equal(url.searchParams.get('changedOnly'), 'true');
      checked.push(id);
    }
    return respond(200, { review: { jobId: id || otherId, running: Boolean(id && running),
      total: 2, matched: 1, counts: { CHANGED: 1, UNCHANGED: 1 }, page: 1, pages: 1, pageSize: 50,
      items: [{ before: id ? '甲站' : '别人的旧站', mapName: '乙站', platform: 'AMAP', status: 'CHANGED' }] } });
  } });
  const flush = () => new Promise(resolve => setImmediate(resolve));
  await app.login(); await flush();
  assert.equal(app.ids.get('review-start').disabled, false);
  await app.ids.get('review-start').dispatch('click');
  await app.ids.get('review-confirm').dispatch('click'); await flush();
  assert(!app.ids.get('station-list-dialog').open);
  running = false;
  await app.refresh(); await flush();
  assert.equal(app.ids.get('station-list-dialog').open, true);
  assert.equal(app.ids.get('station-list-items').textContent, '甲站 => 乙站（归属高德任务）');
  assert.match(app.ids.get('review-items').textContent, /别人的旧站/);
  await app.ids.get('station-list-close').dispatch('click');
  const callsAtClose = checked.length;
  await app.refresh(); await flush();
  assert.equal(app.ids.get('station-list-dialog').open, false);
  assert.equal(checked.length, callsAtClose);
});


test('SWITCH labels both directions and waits for the source receipt', async () => {
  for (const [platform, label] of [['AMAP', '切到百度'], ['BAIDU', '切到高德']]) {
    const app = createHarness({ platform });
    await app.login();
    assert.equal(app.button('SWITCH').textContent, label);
    assert.equal(app.button('SWITCH').disabled, false);
    await app.click('SWITCH');
    assert.equal(app.posts[0].action, 'SWITCH');
    assert.match(app.row().textContent, /等待原端归还任务/);
    assert.equal(app.button('SWITCH').disabled, true);
    app.acknowledge(); await app.refresh();
    assert.match(app.row().textContent, /已发出目标端启动指令/);
  }
  const app = createHarness({ switchProblem: '同机百度端离线' });
  await app.login();
  assert.equal(app.button('SWITCH').disabled, true);
  assert.equal(app.button('SWITCH').title, '同机百度端离线');
});

test('RESTART sends a dedicated command and waits for a real device receipt', async () => {
  const app = createHarness();
  await app.login();
  assert.equal(app.button('RESTART').textContent, '重新启动');
  await app.click('RESTART');
  assert.equal(app.posts[0].action, 'RESTART');
  assert.match(app.row().textContent, /重新启动指令已发送，等待设备执行/);
  app.acknowledge(); await app.refresh();
  assert.match(app.row().textContent, /重新启动已执行/);
});

test('RESTART stays disabled on an old client while START and STOP remain available', async () => {
  const app = createHarness({ restartSupported: false });
  await app.login();
  assert.equal(app.button('RESTART').disabled, true);
  assert.equal(app.button('START').disabled, false);
  assert.equal(app.button('STOP').disabled, false);
  assert.equal(app.posts.length, 0);
});

test('formal fallback rows show the new order and no remaining gap after AMap succeeds', async () => {
  const app = createHarness({ tencent(target, response) {
    return response(200, { counts: { PARTIAL: 1 }, page: 1, pages: 1, total: 1, scannedAt: 123, now: 130,
      rows: [{ name: '甲站', platform: 'BAIDU', crossPlatform: 'AMAP', afterTencent: true, crossStatus: 3,
        batch: 6, roundNo: 1, reason: 'GAP', missing: 3, remaining: 2, filled: 1, status: 'PARTIAL', updatedAt: 129 }] });
  }});
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  assert.match(app.ids.get('tx-body').textContent, /百度 → 腾讯 → 高德.*部分补回已补分时电价无高德已补齐/);
});

test('Tencent recovery shows distinct names, missing fields, filters and clears on logout', async () => {
  const filters = [];
  const app = createHarness({ tencent(target, response) {
    filters.push(target.searchParams.get('status'));
    return response(200, { counts: { COMPLETE: 1 }, page: 1, pages: 1, total: 1, scannedAt: 123, now: 130,
      rows: [{ name: '测试站甲', matchedName: '测试站乙', platform: 'AMAP', crossPlatform: 'BAIDU', crossStatus: 3, batch: 5, roundNo: 2, reason: 'GAP',
        missing: 1, remaining: 0, filled: 1, status: 'COMPLETE', updatedAt: 120 }] });
  }});
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  const body = app.ids.get('tx-body');
  assert.match(body.textContent, /测试站甲腾讯：测试站乙高德 → 百度.*跨端未补齐分时电价已补齐无/);
  const filter = app.ids.get('tx-filter'); filter.value = 'COMPLETE'; await filter.dispatch('change');
  assert.deepEqual(filters, ['', 'COMPLETE']);
  await app.ids.get('operator').dispatch('click');
  assert.equal(body.textContent, ''); assert.equal(filter.disabled, true);
});

test('high-frequency list: confirm the specific pair, exclude and restore, with no device commands', async () => {
  const changes = [];
  const station = { name: '重卡站乙', poiId: 'poi-b', distanceMeters: 910, review: '可能同站',
    snapshot: { capturedAt: 1800000000, idle: 0, total: 16, platform: 'TENCENT', hasTariff: false } };
  const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
    if (options.method === 'POST') {
      assert.equal(target.pathname, '/api/v1/collector-monitor/high-frequency/exclusion');
      changes.push(JSON.parse(options.body));
      return response(200, changes.at(-1));
    }
    assert.equal(target.pathname, '/api/v1/collector-monitor/high-frequency');
    const excluded = changes.at(-1)?.excluded;
    return response(200, { radiusMeters: 5000, historyAvailable: true, checkedAt: 1800000001,
      centers: [{ id: 'center-a', name: '自营站甲', competitors: excluded ? [] : [station], excluded: excluded ? [station] : [] }] });
  } });
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  const list = app.ids.get('competitor-list');
  const remove = () => list.querySelector('.competitor-remove');
  assert.equal(app.ids.get('overview-view').hidden, true);
  assert.equal(app.ids.get('high-frequency-view').hidden, false);
  assert.match(list.textContent, /自营站甲.*重卡站乙.*待核实.*0\.91 km.*0 \/ 16.*缺失.*腾讯/);
  const firstButton = remove();
  await app.refresh(); await new Promise(resolve => setImmediate(resolve));
  assert.equal(remove(), firstButton, 'Unchanged polls keep the focusable row');
  await remove().dispatch('click');
  assert.match(app.ids.get('competitor-description').textContent, /重卡站乙.*自营站甲/);
  await app.ids.get('competitor-cancel').dispatch('click');
  assert.equal(changes.length, 0);
  await remove().dispatch('click');
  await app.ids.get('competitor-confirm').dispatch('click');
  assert.equal(remove(), null);
  assert.match(list.textContent, /暂无竞品站点.*已删除 1 站/);
  await list.querySelector('.competitor-restore').dispatch('click');
  assert.deepEqual(changes, [true, false].map(excluded => ({ centerId: 'center-a', poiId: 'poi-b', excluded })));
  assert.ok(remove());
  await remove().dispatch('click');
  await app.ids.get('operator').dispatch('click');
  assert.equal(app.ids.get('competitor-dialog').open, false);
  assert.equal(list.textContent, '');
  assert.equal(app.posts.length, 0);
});

test('high-frequency list: expired login clears the roster and reopens login', async () => {
  let expired = false;
  const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
    return expired ? response(401, {}) : response(200, { radiusMeters: 5000, historyAvailable: false,
      centers: [{ id: 'center-a', name: '自营站甲', competitors: [], excluded: [] }] });
  } });
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  assert.match(app.ids.get('competitor-status').textContent, /采集记录暂不可用/);
  expired = true;
  await app.refresh(); await new Promise(resolve => setImmediate(resolve));
  assert.equal(app.ids.get('auth-dialog').open, true);
  assert.equal(app.ids.get('competitor-list').textContent, '');
  assert.equal(app.ids.get('refresh').disabled, true);
});

test('Tencent high-frequency status uses a fixed vocabulary, never raw errors', async () => {
  for (const [phase, label] of Object.entries({ WAITING: '在线 · 等待补采', COLLECTING: '在线 · 采集中', RETRYING: '回传重试中',
    HUMAN: '异常 · 需人工处理', ERROR: '异常 · 已暂停', STOPPED: '已停止', OFFLINE: '离线', privateDetails: '未连接' })) {
    const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
      return response(200, { checkedAt: 1800000000, radiusMeters: 5000, historyAvailable: true, centers: [],
        round: { number: 0, intervalSeconds: 1800, jobs: {}, online: { TENCENT: false }, tencentWorker: { phase, at: 1799999999 } } });
    } });
    await app.login(); await new Promise(resolve => setImmediate(resolve));
    const text = app.ids.get('hf-workers').textContent;
    assert.ok(text.includes(`腾讯 ${label}`), text);
    assert.doesNotMatch(text, /privateDetails/);
  }
});

test('high-frequency round: per-field sources, active handoff, timer, and no previous pile count', async () => {
  const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
    const checkedAt = 1800000000;
    return response(200, { checkedAt, radiusMeters: 5000, historyAvailable: true,
      centers: [{ id: 'base', name: '自营站', excluded: [], competitors: [
        { poiId: 'a', name: '第一站', distanceMeters: 700 },
        { poiId: 'b', name: '第二站', distanceMeters: 800, snapshot: { idle: 91, total: 92 } },
      ] }], round: { number: 6, startedAt: checkedAt - 600, nextAt: null, intervalSeconds: 1800,
        online: { BAIDU: true, TENCENT: false, AMAP: true }, pendingWrites: 2,
        jobs: { a: { status: 'COMPLETE', stage: null, piles: { idle: 0, total: 16, platform: 'TENCENT', at: checkedAt },
          tariff: { reused: true, platform: 'BAIDU', at: checkedAt - 1000 },
          attempts: [{ platform: 'BAIDU', at: checkedAt }, { platform: 'TENCENT', at: checkedAt }] },
          b: { status: 'PENDING', stage: 'AMAP', attempts: [{ platform: 'TENCENT', outcome: 'OFFLINE', at: checkedAt }] } } } });
  } });
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  assert.match(app.ids.get('hf-progress').textContent, /第 6 轮.*已处理 1 \/ 2 站.*两项齐全 1 站/);
  assert.match(app.ids.get('hf-workers').textContent, /百度 在线.*腾讯 未连接.*2 条回传待入库/);
  assert.match(app.ids.get('hf-timer').textContent, /最早.*开始下一轮/);
  const table = app.ids.get('competitor-list').textContent;
  assert.match(table, /0 \/ 16.*腾讯.*当日复用.*百度.*两项齐全.*第二站.*待高德兜底.*腾讯未响应/);
  assert.doesNotMatch(table, /91 \/ 92/);
  await app.ids.get('operator').dispatch('click');
  assert.equal(app.ids.get('hf-round').hidden, true);
  assert.equal(app.ids.get('hf-progress').textContent, '');
});

function hfFixture(number = 13) {
  const start = 1800000000;
  const a = { poiId: 'a', name: '站甲', distanceMeters: 710 };
  const b = { poiId: 'b', name: '站乙', distanceMeters: 810 };
  return { checkedAt: start + 200, radiusMeters: 5000, historyAvailable: true,
    centers: [{ id: 'base', name: '中心站', competitors: [a, b], excluded: [] }],
    round: { number, startedAt: start, intervalSeconds: 1800, online: { BAIDU: true }, jobs: {
      a: { status: 'RUNNING', stage: 'TENCENT', attempts: [{ platform: 'BAIDU', at: start + 120, outcome: 'TIMEOUT' }] },
      b: { status: 'PENDING', stage: 'BAIDU' },
    } }, history: [
      { number: 12, startedAt: start - 1800, finishedAt: start - 1600, jobs: {
        a: { status: 'PARTIAL', piles: { platform: 'AMAP', at: start - 1720, idle: 0, total: 12 } },
      } },
      { number: 11, startedAt: start - 3600, finishedAt: start - 3000, jobs: {
        a: { status: 'COMPLETE', piles: { platform: 'TENCENT', at: start - 3410, idle: 7, total: 12 },
          tariff: { platform: 'BAIDU', at: start - 3410, low: 0.6, high: 0.95 } },
      } },
    ] };
}

test('HF: independent historical fields never inflate live coverage; a pinned round survives polling and failures', async () => {
  let data = hfFixture(), offline = false;
  const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
    assert.equal(options.method, 'GET');
    return offline ? response(503, {}) : response(200, data);
  } });
  const get = name => app.ids.get(name);
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  const list = get('competitor-list');
  assert.match(list.textContent, /0 \/ 12.*第12轮 · 高德.*0\.60–0\.95.*第11轮 · 百度.*腾讯补采.*站乙.*待首采/);
  assert.doesNotMatch(list.textContent, /缺失|7 \/ 12/);
  assert.match(get('hf-progress').textContent, /已处理 0 \/ 2 站.*两项齐全 0 站/);
  assert.doesNotMatch(get('hf-workers').textContent, /空闲/);
  assert.match(get('hf-context').textContent, /不计入本轮/);
  get('hf-select').value = '12:1799998200';
  await get('hf-select').dispatch('change');
  assert.match(list.textContent, /站甲.*0 \/ 12.*未采到.*仍缺电价/);
  assert.doesNotMatch(list.textContent, /0\.60|站乙|删除|补采/);
  assert.equal(list.querySelector('.competitor-remove'), null);
  assert.match(get('hf-workers').textContent, /历史回看.*空闲 0 \/ 12/);
  data = hfFixture(14);
  await app.refresh(); await new Promise(resolve => setImmediate(resolve));
  assert.match(get('hf-progress').textContent, /第 12 轮/);
  offline = true;
  await app.refresh(); await new Promise(resolve => setImmediate(resolve));
  assert.match(list.textContent, /站甲/);
  assert.match(get('competitor-status').textContent, /保留上次/);
  await get('hf-live').dispatch('click');
  assert.match(get('hf-progress').textContent, /第 14 轮/);
  assert.ok(list.querySelector('.competitor-remove'));
  assert.equal(app.posts.length, 0);
});

test('HF: generating a report is explicit, pinned to the chosen round, text-only, and cleared on logout', async () => {
  const sent = [];
  let release;
  const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
    if (options.method === 'GET') return response(200, hfFixture());
    assert.equal(target.pathname, '/api/v1/collector-monitor/high-frequency/report');
    const body = JSON.parse(options.body); sent.push(body);
    const reply = response(200, { ...body, asOf: 1800000000, status: '已结束', summary: '仅本轮有效枪数',
      pricing: { asOf: '12/23 09:00', summary: '电费持平，服务费上涨', rows: [
        { station: '<a>站乙</a>', kind: '快充', source: '百度', period: '全天', elecFee: 0.4, serviceFee: 0,
          totalPrice: 0.4, change: '服务费低 0.02' },
      ] }, analysis: '<b>模型解读</b>', model: 'deepseek-v4.1-flash-1017' });
    return sent.length === 1 ? reply : new Promise(resolve => { release = () => resolve(reply); });
  } });
  const get = name => app.ids.get(name);
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(sent, []);
  get('hf-select').value = '12:1799998200';
  await get('hf-select').dispatch('change');
  await get('hf-generate').dispatch('click');
  assert.deepEqual(sent, [{ number: 12, startedAt: 1799998200 }]);
  assert.equal(get('hf-report').hidden, false);
  assert.match(get('hf-report-title').textContent, /第 12 轮/);
  assert.equal(get('hf-analysis').textContent, '<b>模型解读</b>');
  assert.equal(get('hf-analysis').children.length, 0);
  assert.match(get('hf-price-summary').textContent, /服务费上涨/);
  assert.match(get('hf-rate-rows').textContent, /<a>站乙<\/a>.*快充.*百度.*0\.400\.000\.40.*服务费低 0\.02/);
  assert.equal(get('hf-rate-rows').querySelector('a'), null);
  assert.match(get('hf-report-meta').textContent, /deepseek-v4.1-flash-1017/);
  await app.refresh(); await new Promise(resolve => setImmediate(resolve));
  assert.equal(sent.length, 1);
  await get('hf-live').dispatch('click');
  assert.equal(get('hf-report').hidden, true);
  const waiting = get('hf-generate').dispatch('click');
  assert.equal(get('hf-generate').disabled, true);
  await get('operator').dispatch('click');
  release(); await waiting;
  assert.equal(get('hf-report').hidden, true);
  assert.equal(get('hf-statistics').textContent, '');
  assert.equal(get('hf-price-summary').textContent, '');
  assert.equal(get('hf-rate-rows').textContent, '');
  assert.equal(get('hf-select').textContent, '');
  assert.equal(app.posts.length, 0);
});

test('HF: interval survives refresh and cannot be edited in history', async () => {
  const ids = [...html.matchAll(/\sid="([^"]+)"/g)].map(m => m[1]);
  assert.equal(new Set(ids).size, ids.length);
  const data = hfFixture(), sent = [];
  data.round.intervalSeconds = 600;
  const app = createHarness({ hash: '#high-frequency', extraRoute(target, options, response) {
    if (options.method === 'GET') return response(200, data);
    assert.equal(target.pathname, '/api/v1/collector-monitor/high-frequency/interval');
    const body = JSON.parse(options.body);
    sent.push(body);
    data.round.intervalSeconds = body.minutes * 60;
    return response(200, { intervalSeconds: data.round.intervalSeconds, nextAt: null });
  } });
  const get = name => app.ids.get(name);
  await app.login(); await new Promise(resolve => setImmediate(resolve));
  const input = get('hf-interval'), form = get('hf-interval-form');
  assert.equal(input.value, '10');
  input.value = '1.5'; await input.dispatch('input'); await form.dispatch('submit');
  assert.equal(sent.length, 0);
  input.value = '17'; await input.dispatch('input'); await app.refresh();
  assert.equal(input.value, '17');
  await form.dispatch('submit');
  assert.deepEqual(sent, [{ minutes: 17 }]);
  assert.equal(get('hf-interval-save').disabled, true);
  assert.equal(get('hf-interval-status').textContent, '已保存');
  get('hf-select').value = '12:1799998200'; await get('hf-select').dispatch('change');
  assert.equal(form.hidden, true);
  await form.dispatch('submit'); assert.equal(sent.length, 1);
});
