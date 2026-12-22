"""Regression checks for per-station evidence, cross-round work and genuine device progress."""
import sqlite3
import unittest
from datetime import datetime, timezone

import collector_diagnostics as diag
import collector_monitor as monitor


NOW = monitor.midnight(1_800_000_000) + 3600
BAIDU, AMAP = monitor.SCOPES
UNIFORM = {'priceTrendTitle': '全时段统一电价', 'currentPrice': '￥0.80/度'}


def task(status='PENDING', attempt=0, *, cross=False, **fields):
    row = dict(source_key='s', owner='BAIDU', executor='AMAP' if cross else 'BAIDU',
               target_scope_key=AMAP if cross else None, round_status='RUNNING', current_round=True,
               status=status, attempt=attempt, max_attempts=1 if cross else 2, started=0, finished=0,
               available=NOW-900, progress={})
    return {**row, **fields}


class StationEvidence(unittest.TestCase):
    def test_same_receipt_required_and_unknown_status_excluded(self):
        def receipt(key, **values):
            return dict(source_key=key, received_at=NOW-1, **values)
        price = {'fastPrices': [{'time': '07:00–19:00', 'elecFee': '0.50', 'serviceFee': 0}]}
        rows = [receipt('a', price_json=UNIFORM, pile_items=1, pile_statuses='["占用"]'),
                receipt('b', price_json=price), receipt('b', pile_idle=1),
                receipt('c', price_json=price, pile_busy=1, pile_items=1, pile_statuses='[""]'),
                receipt('d', price_json={'currentPrice': '0.8'}, pile_busy=3),
                receipt('e', price_json={'fastPrices': [{'time': '08:61-24:00', 'totalPrice':'0.8'}]}, pile_total=4)]
        self.assertEqual(dict(a='COMPLETE', b='SEPARATE', c='NO_PILES', d='NO_TARIFF', e='NEITHER'),
                         diag.quality_by_station(rows, NOW-5, NOW))
        self.assertEqual(0, diag.snapshot_flags({'price_json': {'priceTrendTitle':'非统一电价','currentPrice':'0.5'}}))
        self.assertEqual(0, diag.snapshot_flags({'price_json': {'slowPrices': [{'time':'当前时段','totalPrice':'0.8'}]}}))
        self.assertEqual(1, diag.snapshot_flags({'price_json': {'slowPrices': [{'time':'00:00-24:00','totalPrice':0}]}}))

    def test_shanghai_same_time_quality_and_paged_lists(self):
        members = [dict(batch_id=i, scope_key=sc, source_key=k, station_name=k) for i,sc,k in
                   [(1, BAIDU, 'baidu'), (1, BAIDU, 'late'), (2, AMAP, 'amap')]]
        def r(key, stamp):
            return dict(source_key=key, collector_scope=AMAP, received_at=stamp, device_id='d',
                        supplement_batch=1, price_json=UNIFORM, pile_idle=1)
        rows = [r('baidu', NOW-10), r('baidu', NOW-20), r('amap', NOW-86400-1), r('late', NOW-86400)]
        data = monitor.summarize_ingestion(NOW, members, rows, rows, True, tasks=[])
        self.assertEqual((1,1), (data['quality']['counts']['COMPLETE'], data['quality']['yesterdaySameTime']))
        st = monitor.list_outstanding(data, quality='COMPLETE', platform='BAIDU')
        self.assertEqual((1, 'baidu'), (st['matched'], st['items'][0]['sourceKey']))
        miss = monitor.list_outstanding(data, page=2, page_size=1, reason='UNCLAIMED')
        self.assertEqual((2, 2, 1), (sum(miss['reasonCounts'].values()),miss['page'],len(miss['items'])))
        for invalid in [dict(reason='ENDED',quality='ALL'),dict(days=3, quality='ALL'),dict(days=3,reason='ENDED')]:
            with self.assertRaisesRegex(ValueError, 'INVALID_STATION_LIST_FILTERS'):
                monitor.list_outstanding(data, **invalid)
        self.assertNotIn('qualityRows', monitor.public_ingestion(data))

    def test_missing_reasons_keep_open_previous_cross_and_real_executor(self):
        start = NOW-3600
        old = task('FAILED', 1, started=start+5, finished=start+10, current_round=False, last_error='NO_MATCH')
        cross = task(cross=True, current_round=False, round_status='COMPLETED', origin_reason='NO_MATCH', updated=start+15)
        cases = [('UNCLAIMED', [task()]), ('ENDED',[task(),old]), ('RETRY',[task(attempt=1)]),
                 ('CROSS_WAIT',[task(),old,cross]), ('PRIMARY',[cross,task('LEASED',1,started=start-60)]),
                 ('CROSS_RUN',[task('RUNNING',2),{**cross,'status':'RUNNING','attempt':1,'started':NOW-60}])]
        for code, rows in cases:
            with self.subTest(code=code):
                self.assertEqual(code, diag.missing_reason(rows,start,NOW)['reason'])
        wait = diag.missing_reason([old,cross],start,NOW)
        self.assertEqual(('BAIDU', 'BAIDU', '搜索结果未匹配站点'), (wait['lastPlatform'],wait['failurePlatform'],wait['lastFailure']))
        self.assertEqual('AMAP',diag.missing_reason(cases[-1][1],start,NOW)['lastPlatform'])

    def test_queue_separates_stages_previous_work_and_requires_recent_completions(self):
        done = [task('COMPLETED',1,started=NOW-1000,finished=NOW-delta) for delta in (100,200,600,800,1200)]
        remaining = [task(), task('RUNNING',2,started=NOW-900,progress={'_monitorFirstEnd':NOW-600,'_monitorRetryAt':NOW-40})]
        done += [task('FAILED',2,started=NOW-1000,finished=NOW-delta,progress={'_monitorFirstEnd':NOW-800}) for delta in (100,500,700)]
        cross = [task(cross=True, current_round=False, round_status='COMPLETED'),task('LEASED',1,cross=True)]
        _, queues, ready = diag.summarize_tasks(done+remaining+cross, monitor.SCOPES, NOW)
        q = queues['BAIDU']
        self.assertEqual((2,1,1,1,1), (q['remaining'],q['main']['pending'],q['retry']['running'],q['currentCross'],q['previousCross']))
        self.assertEqual(40, q['retry']['elapsedSeconds'])
        self.assertLessEqual(NOW+60, q['estimate'][0]); self.assertLessEqual(q['estimate'][0],q['estimate'][1])
        self.assertEqual(NOW-900, ready['AMAP'])
        self.assertIsNone(diag.phase_report(remaining, NOW)['estimate'])
        self.assertIsNone(diag.phase_report(done+remaining, NOW+2000)['estimate'])
        _, _, ready = diag.summarize_tasks([task(cross=True,attempt=1,max_attempts=2), task(available=NOW+5)], monitor.SCOPES, NOW)
        self.assertEqual({'AMAP':None,'BAIDU':None},ready)
        legacy = diag.phase_report([task('COMPLETED',2,started=NOW-300,finished=NOW-10)], NOW)
        self.assertIsNone(legacy['main']['elapsedSeconds'])


class DeviceProgress(unittest.TestCase):
    def setUp(self):
        self.conn = sqlite3.connect(':memory:'); self.addCleanup(self.conn.close)
        self.conn.row_factory = sqlite3.Row
        monitor.init_schema(self.conn)
        self.heartbeat(NOW-1500)

    def heartbeat(self, stamp, **caps):
        last = datetime.fromtimestamp(stamp-15, timezone.utc).isoformat()
        monitor.record_heartbeat(self.conn,'d',{'collectionRunning':True, **caps},last,stamp)

    def track(self):
        return dict(self.conn.execute('SELECT * FROM collector_monitor_progress').fetchone())

    def device(self, **fields):
        return dict({'id':'d','platform':'BAIDU','online':True,'stopRequired':False,'runRequested':True,
                     'currentTaskId':'','_track':self.track()}, **fields)

    def ingestion(self, now=NOW, ready=NOW-1500):
        return {'cutoff':now,'claimableSince':{'BAIDU':ready},'devices':{}}

    def test_rest_deadline_survives_heartbeats_and_honors_work_availability(self):
        self.heartbeat(NOW-360, plannedRestKind='BAIDU_REST', plannedRestSeconds=300)
        self.heartbeat(NOW-300, plannedRestKind='BAIDU_REST', plannedRestSeconds=240)
        self.assertEqual(NOW-60, self.track()['rest_until'])
        def state(now, ready=NOW-1500):
            return monitor.device_diagnostic(self.device(), self.ingestion(now, ready), now)
        self.assertEqual('RESTING', state(NOW-70)['state'])
        self.assertIsNone(state(NOW+59)); self.assertIsNone(state(NOW+60, ready=None))
        self.assertEqual(('AFTER_REST',120), (state(NOW+60)['step'],state(NOW+60)['seconds']))
        self.heartbeat(NOW+90, collectionRunning=False)
        self.assertIsNone(state(NOW+600))

    def test_lease_polls_do_not_move_progress_and_receipt_resets_timer(self):
        monitor.record_task_step(self.conn,'d','t','SEARCH',NOW-600)
        monitor.record_task_step(self.conn,'d','t','SEARCH',NOW-2)
        monitor.record_task_step(self.conn,'d','t',None,NOW-1)
        data = self.ingestion(); device=lambda **kw: self.device(currentTaskId='t', **kw)
        self.assertEqual(600, monitor.device_diagnostic(device(), data, NOW)['seconds'])
        data['devices']={'d':{'latestByPlatform':{'BAIDU':NOW-60}}}
        self.assertIsNone(monitor.device_diagnostic(device(),data,NOW))
        self.assertIsNone(monitor.device_diagnostic(device(stopRequired=True),self.ingestion(),NOW))
        self.assertIsNone(monitor.device_diagnostic(device(online=False),self.ingestion(),NOW))
        self.assertIsNone(monitor.device_diagnostic(device(), self.ingestion(now=NOW-95), NOW))
        monitor.record_task_step(self.conn,'d','t','PRICE',NOW-1)
        self.assertIsNone(monitor.device_diagnostic(device(),self.ingestion(),NOW))

    def test_high_frequency_standby_does_not_trigger_formal_stall_or_restart(self):
        d = self.device(collectionMode='HIGH_FREQUENCY')
        data = {**self.ingestion(), 'queues': {'BAIDU': {'remaining': 3, 'estimate': 4}}}
        monitor.attach_diagnostics(data, {'devices': [d], 'checkedAt': NOW})
        self.assertIsNone(d['diagnostic'])
        self.assertEqual('UNKNOWN', data['queues']['BAIDU']['estimateState'])

    def test_waiting_needs_eight_minutes_and_unavailable_devices_suppress_eta(self):
        self.assertIsNone(monitor.device_diagnostic(self.device(),self.ingestion(ready=NOW-479),NOW))
        self.assertEqual('WAIT_CLAIM',monitor.device_diagnostic(self.device(),self.ingestion(ready=NOW-480),NOW)['step'])
        for devices, expected in [([], 'UNKNOWN'), ([self.device(runRequested=False)], 'PAUSED'),
                                  ([self.device(online=False)],'OFFLINE'), ([self.device()], 'STALLED')]:
            source={'remaining':1,'estimate':[NOW+60,NOW+300],'estimateState':'ESTIMATE'}
            data={**self.ingestion(),'queues':{'BAIDU':source}}
            monitor.attach_diagnostics(data,{'devices':devices,'checkedAt':NOW})
            self.assertEqual(expected,data['queues']['BAIDU']['estimateState'])
            self.assertIsNone(data['queues']['BAIDU']['estimate']); self.assertIsNotNone(source['estimate'])
