"""Unit tests and opt-in integration tests against a scratch, loopback MySQL."""
import json
import os
import tempfile
import time
import unittest
import uuid
from unittest.mock import patch

import pymysql
from fastapi import HTTPException

import monitor_scheduler as scheduler
import tencent_recovery as tx
from site_exploration_bridge import SiteExplorationBridge, station_source_key

NOW = 1797840000
DEVICE = 'tx-' + '1'*32
FEES = {'快充价格': [{'start': '00:00', 'end': '24:00', 'price': '0.90', 'electricity': '0.70', 'service': '0.20'}]}
GUNS = [{'display_id': 'A01', 'type': '快充', 'status': '空闲'}]
PRIMARY_FEE = {'fastPrices': [{'time': '00:00-24:00', 'totalPrice': '1.23'}], 'priceSchedulePlatform': 'BAIDU'}
BUSY = {'fastAvailable': '0', 'fastTotal': '8'}


class Validation(unittest.TestCase):
    def test_missing_and_validity(self):
        self.assertEqual(tx.observed({'current_price': '1.2', 'pile_total': 3, 'pile_unknown': 3}), 0)
        self.assertEqual(tx.observed({'price_json': PRIMARY_FEE, 'pile_total': 2, 'pile_busy': 2}), 3)
        self.assertEqual(tx.observed({'price_json': {'uniformPriceConfirmed': True, 'currentPrice': '1.2'}}), 1)
        self.assertFalse(tx.pile_fields(GUNS*2, 2))
        self.assertFalse(tx.pile_fields(GUNS, 3))
        self.assertFalse(tx.pile_fields([dict(GUNS[0], status='未知')], 1))
        self.assertFalse(tx.tariff_fields({'快充价格': [dict(FEES['快充价格'][0], end='01:00')]}, NOW))
        self.assertFalse(tx.tariff_fields({'快充价格': [dict(FEES['快充价格'][0], price='2.1')]}, NOW))

    def test_token(self):
        for token, code in [('', 503), ('a'*32, 401)]:
            with patch.dict(os.environ, TENCENT_COLLECTOR_TOKEN=token), self.assertRaises(HTTPException) as error:
                tx.authorize('Bearer bad')
            self.assertEqual(error.exception.status_code, code)
        with patch.dict(os.environ, TENCENT_COLLECTOR_TOKEN='a'*32):
            tx.authorize('Bearer ' + 'a'*32)


@unittest.skipUnless(os.getenv('TENCENT_TEST_MYSQL_PORT'), 'set TENCENT_TEST_MYSQL_PORT for isolated MySQL 8')
class Recovery(unittest.TestCase):
    def setUp(self):
        port = int(os.environ['TENCENT_TEST_MYSQL_PORT'])
        self.assertTrue(1024 < port < 65536 and port != 3306)
        config = dict(host='127.0.0.1', user='root', port=port, charset='utf8mb4')
        db = 'tx_test_' + uuid.uuid4().hex
        admin = pymysql.connect(**config)
        self.addCleanup(admin.close)
        admin.cursor().execute(f'CREATE DATABASE `{db}` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci')
        self.addCleanup(admin.cursor().execute, f'DROP DATABASE `{db}`')
        config['database'] = db
        scheduler.init_tables(config)
        self.bridge = SiteExplorationBridge(config, True)
        self.bridge.ensure_result_table()
        tx.initialize(self.bridge)
        for i, scope in enumerate([*tx.SCOPES, 'NONFORMAL'], 1):
            self.sql('''INSERT INTO station_monitor_batch (id,batch_code,scope_key,current_round,status,created_at,updated_at)
                        VALUES (%s,%s,%s,1,'ACTIVE',NOW(),NOW())''', (i, str(i), scope))
            self.sql('''INSERT INTO station_monitor_round(id,batch_id,round_no,created_at,updated_at)
                        VALUES(%s,%s,1,NOW(),NOW())''', (i, i))

    def sql(self, query, args=()):
        with tx.transaction(self.bridge) as (_, cur):
            cur.execute(query, args)
            return cur.fetchall()

    def primary(self, i, batch=1, status='COMPLETED', station=None, reason='', round_no=1):
        poi = station or str(i)
        self.sql('''INSERT INTO station_monitor_task (id,task_key,local_task_id,batch_id,round_id,round_no,source_key,
                  amap_poi_id,station_name,status,last_error,available_at,created_at,updated_at)
                  VALUES(%s,%s,%s,%s,%s,%s,%s,%s,'测试站',%s,%s,NOW(),'2026-12-21 00:00:00',NOW())''',
                 (i, str(i), f'T-{i}', batch, batch if round_no == 1 else 4, round_no,
                  station_source_key(poi), poi, status, reason))

    def upload(self, i, payload, when=NOW):
        task = scheduler.get_task(self.bridge.db_config, f'T-{i}')
        self.bridge.upsert_result(task, 'obs'+str(i), task['source_station_id'], 'source',
                                  dict(payload, stationName='原站名', address='原地址'), when, when)

    def claim(self, now=NOW, device=DEVICE):
        return tx.claim(self.bridge, tx.Request(deviceId=device), now)['task']

    def submit(self, task, now=NOW, **changes):
        values = dict(deviceId=DEVICE, taskId=task['id'], leaseToken=task['leaseToken'], outcome='OK',
                      matchedName='腾讯别名', capturedAt=now, guns=GUNS, gunTotal=1, prices=FEES)
        return tx.action(self.bridge, tx.Request(**{**values, **changes}), 'result', now)

    def latest(self, station='1'):
        row = self.sql(f'SELECT * FROM {self.bridge.result_table} WHERE source_key=%s', (station_source_key(station),))[0]
        return row, json.loads(row['result_payload'])

    def test_drain_both_partitions_and_read_unified_monitor(self):
        import collector_monitor
        import collector_name_review
        scopes = scheduler.priority_station_scopes
        cfg = self.bridge.db_config
        self.primary(1, status='PENDING')
        self.sql("UPDATE station_monitor_task SET available_at='2020-01-01'")
        task, _ = scheduler.claim(cfg, {'id': 'bd'}, scopes.BAIDU)
        self.assertEqual('T-1', task['id'])
        self.assertIsNone(scheduler.claim(cfg, {'id': 'am'}, scopes.AMAP)[0])
        self.assertIsNone(scheduler.claim(cfg, {'id': 'bd2'}, scopes.BAIDU)[0])
        self.sql("UPDATE station_monitor_task SET status='FAILED'")
        with self.assertRaisesRegex(RuntimeError, 'PRIORITY_STATION_RESULTS_MISSING'):
            scheduler.claim(cfg, {'id': 'bd'}, scopes.BAIDU)
        self.assertEqual(2, len(self.sql("SELECT * FROM station_monitor_batch WHERE id IN (1,2) AND status='ACTIVE'")))
        stations = [(r['source_key'], r['source_station_id'], r['source_key'])
                    for group in scopes.load_scopes().values() for r in group['stations']]
        with tx.transaction(self.bridge) as (_, cur):
            cur.executemany(f'INSERT INTO {self.bridge.result_table} (source_key,source_station_id,observation_id) '
                            'VALUES (%s,%s,%s)', stations)
        task, _ = scheduler.claim(cfg, {'id': 'bd'}, scopes.BAIDU)
        self.assertIsNotNone(task)
        self.assertEqual(2, len(self.sql("SELECT * FROM station_monitor_batch WHERE id IN (1,2) AND status='DRAINED'")))
        active = self.sql("SELECT scope_key,station_count FROM station_monitor_batch WHERE id>3 AND status='ACTIVE'")
        self.assertEqual([dict(scope_key=scopes.BAIDU, station_count=1218)], active)
        stats = collector_monitor.read_ingestion(lambda: scheduler._conn(cfg), self.bridge.dynamic_history_table)
        self.assertTrue(stats['fixedDispatch']['unified'])
        self.assertEqual(1218, stats['roundCoverage']['total']['stationsInScope'])
        with tx.transaction(self.bridge) as (_, cur):
            rows, version = collector_name_review.eligible_list(cur, self.bridge.dynamic_history_table)
        self.assertEqual(1218, len(rows))
        self.assertEqual(version, collector_monitor.list_outstanding(stats, days=3)['listVersion'])

    def test_first_save_counts_then_only_prices_same_second(self):
        self.primary(1, status='RUNNING')
        self.upload(1, BUSY)
        tx.scan(self.bridge, NOW)
        self.assertIsNone(self.claim())
        self.assertEqual(self.latest()[0]['fast_available'], '0')
        self.sql("UPDATE station_monitor_task SET status='COMPLETED'")
        tx.scan(self.bridge, NOW+20)
        task = self.claim(NOW+20)
        self.assertEqual(task['missing'], 1)
        result = self.submit(task, NOW+20, capturedAt=NOW)
        self.assertEqual(result, {'status': 'COMPLETE', 'filled': 1, 'remaining': 0})
        self.assertEqual(self.submit(task, NOW+21), result)
        row, payload = self.latest()
        self.assertEqual((row['fast_available'], row['fast_total'], row['matched_station_name'], row['collected_address']),
                         ('0', '8', '原站名', '原地址'))
        self.assertEqual(payload['fastPrices'][0]['totalPrice'], '0.90')
        receipts = self.sql(f'SELECT * FROM {self.bridge.dynamic_history_table} ORDER BY id')
        self.assertEqual([tx.observed(r) for r in receipts], [2, 1])
        self.assertEqual(tx.report(self.bridge, NOW+21)['rows'][0]['matchedName'], '腾讯别名')

    def test_baidu_prices_saved_before_piles(self):
        self.primary(1, 2)
        self.upload(1, PRIMARY_FEE)
        self.assertEqual(self.latest()[1]['fastPrices'], PRIMARY_FEE['fastPrices'])
        tx.scan(self.bridge, NOW)
        task = self.claim()
        self.assertEqual((task['platform'], task['missing']), ('BAIDU', 2))
        self.assertEqual(self.submit(task)['filled'], 2)
        row, payload = self.latest()
        self.assertEqual((row['fast_available'], row['fast_total']), ('1', '1'))
        self.assertEqual(payload['fastPrices'], PRIMARY_FEE['fastPrices'])
        self.assertEqual(payload['priceSchedulePlatform'], 'BAIDU')

    def test_no_match_failure_empty_complete_and_exclusions(self):
        self.primary(1, reason='NO_MATCH: missing')
        self.primary(2, status='FAILED')
        self.primary(3)
        self.primary(4)
        self.upload(4, {**BUSY, **PRIMARY_FEE})
        self.primary(5, 3)
        self.primary(6, status='PENDING')
        tx.scan(self.bridge, NOW)
        tx.scan(self.bridge, NOW+30)
        report = tx.report(self.bridge, NOW+30)
        self.assertEqual(report['counts'], {'PENDING': 3})
        self.assertEqual({r['reason'] for r in report['rows']}, {'NO_MATCH', 'FAILED', 'GAP'})
        self.assertEqual(self.submit(self.claim(), outcome='NO_MATCH')['status'], 'FAILED')
        self.assertEqual(self.submit(self.claim(), gunTotal=2)['status'], 'PARTIAL')
        self.assertEqual(self.submit(self.claim())['filled'], 3)
        self.assertIsNone(self.claim())

    def test_newer_primary_wins_before_submit_and_before_claim(self):
        self.primary(1)
        self.upload(1, BUSY)
        tx.scan(self.bridge, NOW)
        task = self.claim()
        self.primary(2, 2, station='1')
        self.upload(2, PRIMARY_FEE, NOW+1)
        self.assertEqual(self.submit(task, NOW+2)['status'], 'COVERED')
        self.assertEqual(self.latest()[1]['fastPrices'], PRIMARY_FEE['fastPrices'])
        self.primary(3)
        tx.scan(self.bridge, NOW+25)
        self.upload(3, {**BUSY, **PRIMARY_FEE}, NOW+26)
        self.assertIsNone(self.claim(NOW+27))

    def test_atomic_upload_and_result_rollback(self):
        self.primary(1)
        with patch.object(self.bridge, '_append_dynamic_snapshot', side_effect=RuntimeError('test')):
            with self.assertRaises(RuntimeError):
                self.upload(1, PRIMARY_FEE)
        self.assertFalse(self.sql(f'SELECT * FROM {self.bridge.result_table}'))
        self.upload(1, PRIMARY_FEE)
        tx.scan(self.bridge, NOW)
        task = self.claim()
        with patch.object(self.bridge, '_append_dynamic_snapshot', side_effect=RuntimeError('test')):
            with self.assertRaises(RuntimeError):
                self.submit(task)
        self.assertEqual(self.latest()[0]['fast_total'], '')
        self.assertEqual(self.claim(), task)
        self.assertEqual(self.submit(task, gunTotal=2)['status'], 'FAILED')
        self.assertEqual(self.latest()[1]['fastPrices'], PRIMARY_FEE['fastPrices'])

    def test_expire_stop_and_round_rollover(self):
        self.primary(1)
        tx.scan(self.bridge, NOW)
        task = self.claim()
        self.assertIsNone(self.claim(device='tx-'+'2'*32))
        self.assertEqual(tx.release_all(self.bridge, NOW+1), 1)
        with self.assertRaises(HTTPException):
            self.submit(task, NOW+2)
        task = self.claim(NOW+3)
        self.sql('UPDATE station_monitor_batch SET current_round=2 WHERE id=1')
        self.sql('INSERT INTO station_monitor_round(id,batch_id,round_no,created_at,updated_at) VALUES(4,1,2,NOW(),NOW())')
        self.primary(2, station='1', round_no=2)
        tx.scan(self.bridge, NOW+30)
        self.assertEqual(tx.report(self.bridge, NOW+30)['total'], 1)
        with self.assertRaises(HTTPException):
            self.submit(task, NOW+304)
        tx.scan(self.bridge, NOW+310)
        self.assertEqual(self.claim(NOW+311)['id'], 2)

    def enqueue_cross(self, i, status=0):
        with tx.transaction(self.bridge) as (_, cur):
            row = scheduler._locked_row(cur, f'T-{i}')
            scheduler._finish_primary(cur, row, scheduler._now(), 'FAILED', {}, 'NO_VALID_RESULT', 'NO_VALID_RESULT')
            # Reproduce pre-upgrade cross-end rows, including their original direction.
            cross_id = tx.cross.enqueue(cur, row, 'TX_GAP_3', NOW, after_tencent=True)
            target = 'BAIDU_MIN240_499' if row['batch_id'] == 1 else 'AMAP_MIN240_647'
            cur.execute("""UPDATE station_monitor_supplement_task SET status=%s,attempt=%s,
                           lease_expires_at=%s,target_scope_key=%s,reason='NO_VALID_RESULT' WHERE local_task_id=%s""",
                        (status, int(status != 0), NOW+3600, target, cross_id))
        return scheduler.get_task(self.bridge.db_config, cross_id)

    def cross_upload(self, task, payload, when=NOW):
        self.bridge.upsert_result(task, task['id'], task['source_station_id'], 'cross', payload, when, when)

    def test_real_retry_then_tencent_no_match_then_amap_once(self):
        self.primary(1, status='RUNNING')
        self.sql("""UPDATE station_monitor_task SET attempt=1,max_attempts=2,lease_device_id='phone',
                    lease_token='primary',lease_expires_at=UTC_TIMESTAMP()+INTERVAL 1 HOUR""")
        with patch.object(scheduler, '_advance_round'):
            scheduler.complete(self.bridge.db_config, 'T-1', 'phone', 'primary', {'skipReason': 'NO_MATCH'})
            self.assertEqual(self.sql('SELECT status FROM station_monitor_task')[0]['status'], 'PENDING')
            self.assertFalse(self.sql('SELECT id FROM station_monitor_supplement_task'))
            tx.scan(self.bridge, NOW)
            self.assertIsNone(self.claim())
            self.sql("""UPDATE station_monitor_task SET status='RUNNING',attempt=2,lease_device_id='phone',
                        lease_token='primary',lease_expires_at=UTC_TIMESTAMP()+INTERVAL 1 HOUR""")
            scheduler.complete(self.bridge.db_config, 'T-1', 'phone', 'primary', {'skipReason': 'NO_MATCH'})
            self.assertFalse(self.sql('SELECT * FROM station_monitor_supplement_task'))
        tx.scan(self.bridge, NOW+20)
        task = self.claim(NOW+20)
        self.assertEqual(tx.BOTH, task['missing'])
        self.assertEqual('FAILED', self.submit(task, NOW+21, outcome='NO_MATCH')['status'])
        self.assertEqual('FAILED', self.submit(task, NOW+22, outcome='NO_MATCH')['status'])
        cfg = self.bridge.db_config
        fallback, reason = scheduler.claim(cfg, {'id': 'amap'}, 'AMAP_MIN240_647')
        self.assertEqual('CROSS_PLATFORM_CLAIMED', reason)
        self.assertEqual(3, fallback['crossPlatform']['missing'])
        scheduler.complete(cfg, fallback['id'], 'amap', fallback['leaseToken'], {'skipReason': 'NO_MATCH'})
        tx.scan(self.bridge, NOW+60)
        self.assertIsNone(self.claim(NOW+60))
        self.assertIsNone(scheduler.claim(cfg, {'id': 'amap'}, 'AMAP_MIN240_647')[0])
        self.assertEqual([{'status':4, 'attempt':1}], self.sql('SELECT status,attempt FROM station_monitor_supplement_task'))

    def test_partial_tencent_keeps_tariff_and_amap_fills_only_piles(self):
        self.primary(1, 2)
        tx.scan(self.bridge, NOW)
        self.assertEqual(tx.PILES, self.submit(self.claim(), guns=[], gunTotal=0)['remaining'])
        cfg = self.bridge.db_config
        fallback, _ = scheduler.claim(cfg, {'id': 'amap'}, 'AMAP_MIN240_647')
        self.assertEqual(tx.PILES, fallback['crossPlatform']['missing'])
        self.cross_upload(scheduler.get_task(cfg, fallback['id']), {**PRIMARY_FEE, **BUSY}, NOW+1)
        scheduler.complete(cfg, fallback['id'], 'amap', fallback['leaseToken'], {})
        row, payload = self.latest()
        self.assertEqual(('8','0'), (row['fast_total'], row['fast_available']))
        self.assertEqual('0.90', payload['fastPrices'][0]['totalPrice'])
        self.assertEqual([1,2], [tx.observed(r) for r in self.sql(f'SELECT * FROM {self.bridge.dynamic_history_table} ORDER BY id')])
        result = tx.report(self.bridge, NOW+2)['rows'][0]
        self.assertEqual((True, 3), (result['afterTencent'], result['crossStatus']))

    def test_park_old_unclaimed_then_reuse_id_only_after_tencent(self):
        self.primary(1, 2)
        old = self.enqueue_cross(1)
        tx.scan(self.bridge, NOW)
        self.assertIsNone(scheduler.claim(self.bridge.db_config, {'id':'amap'}, 'AMAP_MIN240_647')[0])
        self.submit(self.claim(), outcome='NO_MATCH')
        self.assertEqual([{'local_task_id':old['id'], 'reason':'TX_GAP_3', 'status':0}],
                         self.sql('SELECT local_task_id,reason,status FROM station_monitor_supplement_task'))

    def test_merge_both_directions_failed_partial_and_same_second(self):
        self.primary(1, batch=2)
        self.upload(1, PRIMARY_FEE)
        cross = self.enqueue_cross(1, 2)
        self.assertEqual(self.latest()[1]['fastPrices'], PRIMARY_FEE['fastPrices'])
        self.cross_upload(cross, BUSY)  # same second as original, still two distinct observations
        self.primary(2)
        self.cross_upload(self.enqueue_cross(2, 2), PRIMARY_FEE)
        self.primary(3, batch=2)
        self.cross_upload(self.enqueue_cross(3, 2), BUSY)
        self.primary(4)
        self.cross_upload(self.enqueue_cross(4, 2), {**PRIMARY_FEE, **BUSY})
        self.primary(5, batch=2)
        self.enqueue_cross(5, 2)
        tx.scan(self.bridge, NOW)
        self.assertIsNone(self.claim())  # uploads are visible but the cross-end task has not finished
        self.sql("UPDATE station_monitor_supplement_task SET status=IF(origin_task_id IN ('T-1','T-2'),3,4)")
        tx.scan(self.bridge, NOW+30)
        rows = tx.report(self.bridge, NOW+30)['rows']
        self.assertEqual({r['id']: (r['crossPlatform'], r['missing']) for r in rows},
                         {2: ('BAIDU', tx.PILES), 3: ('AMAP', tx.TARIFF), 5: ('AMAP', tx.BOTH)})
        self.assertEqual(self.latest()[0]['fast_available'], '0')
        self.assertEqual(self.latest()[1]['fastPrices'], PRIMARY_FEE['fastPrices'])
        self.assertEqual(self.submit(self.claim(NOW+31), NOW+31)['filled'], tx.PILES)
        self.assertEqual(self.latest('2')[1]['fastPrices'], PRIMARY_FEE['fastPrices'])
        self.assertEqual(self.submit(self.claim(NOW+32), NOW+32)['filled'], tx.TARIFF)
        self.assertEqual(self.latest('3')[0]['fast_total'], '8')
        self.assertEqual(self.submit(self.claim(NOW+33), NOW+33)['filled'], tx.BOTH)
        self.assertIsNone(self.claim(NOW+34))

    def test_cross_price_with_unknown_idle_keeps_original_busy_card_but_not_in_history(self):
        self.primary(1)
        self.upload(1, BUSY)
        cross = self.enqueue_cross(1, 2)
        self.cross_upload(cross, {**PRIMARY_FEE, 'superTotal': '9', 'chargingPileTotal': 9}, NOW+1)
        self.sql("UPDATE station_monitor_supplement_task SET status=4")
        tx.scan(self.bridge, NOW+20)
        self.assertIsNone(self.claim(NOW+20))
        row, payload = self.latest()
        self.assertEqual((row['fast_available'], row['fast_total'], row['super_total']), ('0', '8', ''))
        self.assertEqual((payload['chargingPileTotal'], payload['fastPrices']), (8, PRIMARY_FEE['fastPrices']))
        receipts = self.sql(f'SELECT * FROM {self.bridge.dynamic_history_table} ORDER BY id')
        self.assertEqual([tx.observed(r) for r in receipts], [tx.PILES, tx.TARIFF])
        self.assertEqual(receipts[-1]['pile_unknown'], 9)

    def test_cross_backlog_survives_rollover_and_restart_without_importing_old_failures(self):
        self.primary(1)
        self.upload(1, BUSY)
        self.enqueue_cross(1, 1)
        self.primary(2, status='FAILED')  # unrelated historical failure predates activation
        self.sql('UPDATE station_monitor_batch SET current_round=2 WHERE id=1')
        self.sql('INSERT INTO station_monitor_round(id,batch_id,round_no,created_at,updated_at) VALUES(4,1,2,NOW(),NOW())')
        tx.scan(self.bridge, NOW)
        self.assertIsNone(self.claim())
        self.primary(3, round_no=2)
        self.enqueue_cross(3, 0)
        self.sql('UPDATE station_monitor_batch SET current_round=3 WHERE id=1')
        tx.initialize(self.bridge)
        tx.scan(self.bridge, NOW+25)
        self.assertEqual(3, self.claim(NOW+25)['id'])
        self.sql('UPDATE station_monitor_supplement_task SET status=4,finished_at=%s', (NOW+30,))
        tx.scan(self.bridge, NOW+50)
        self.assertEqual({r['id']:r['missing'] for r in tx.report(self.bridge, NOW+50)['rows']}, {1: 1, 3: 3})
        self.assertEqual(self.sql('SELECT round_no FROM station_monitor_tencent_cursor WHERE batch_id=1')[0]['round_no'], 3)

    def test_later_cross_blocks_claim_and_inflight_result_until_terminal(self):
        self.primary(1)
        self.primary(2)
        tx.scan(self.bridge, NOW)
        task = self.claim()
        self.enqueue_cross(1, 0)
        self.enqueue_cross(2, 2)
        self.assertIsNone(self.claim(NOW+1, 'tx-'+'2'*32))
        self.assertEqual(self.submit(task, NOW+2)['status'], 'WAIT_CROSS')
        self.assertFalse(self.sql(f'SELECT * FROM {self.bridge.dynamic_history_table}'))
        self.assertFalse(tx.report(self.bridge, NOW+2)['rows'])
        self.sql('UPDATE station_monitor_supplement_task SET status=4')
        tx.scan(self.bridge, NOW+40)
        self.assertEqual(tx.report(self.bridge, NOW+41)['counts'], {'PENDING': 2})
        self.assertNotEqual(self.claim(NOW+42)['leaseToken'], task['leaseToken'])

    def test_cross_platform_and_prior_round(self):
        self.primary(1)
        self.upload(1, BUSY)
        tx.scan(self.bridge, NOW)
        task = self.claim()
        self.sql("""INSERT INTO station_monitor_supplement_task (local_task_id,origin_task_id,origin_batch_id,
                    origin_round_id,target_scope_key,status) VALUES ('XPL-1','T-1',1,1,'BAIDU_MIN240_499',3)""")
        cross = scheduler.get_task(self.bridge.db_config, 'XPL-1')
        self.bridge.upsert_result(cross, 'cross', '1', 'cross', PRIMARY_FEE, NOW+1, NOW+1)
        self.assertEqual(self.submit(task, NOW+2)['status'], 'COVERED')
        self.sql('UPDATE station_monitor_batch SET current_round=2 WHERE id=1')
        self.sql('INSERT INTO station_monitor_round(id,batch_id,round_no,created_at,updated_at) VALUES(4,1,2,NOW(),NOW())')
        self.primary(2, station='1', round_no=2)
        self.upload(2, BUSY, NOW+3)
        tx.scan(self.bridge, NOW+30)
        self.assertEqual(self.claim(NOW+31)['missing'], tx.TARIFF)

    def test_http_flow_and_stop_generation(self):
        import api_server as api
        from fastapi.testclient import TestClient
        now = int(time.time())
        self.primary(1)
        self.upload(1, PRIMARY_FEE, now)
        tx.scan(self.bridge, now)
        auth = {'Authorization': 'Bearer ' + 'a'*32}
        dashboard = {'X-Collector-Monitor-Key': 'monitor-test'}
        base = '/api/v1/collector-monitor/'
        with tempfile.TemporaryDirectory() as folder, patch.dict(os.environ, TENCENT_COLLECTOR_TOKEN='a'*32,
                COLLECTOR_MONITOR_KEY='monitor-test'), patch.object(api, 'MOBILE_DB_PATH', os.path.join(folder,'test.db')), \
                patch.object(api, 'site_exploration_bridge', self.bridge), patch.object(api, '_mysql_configured', return_value=False):
            api.init_mobile_db()
            client = TestClient(api.app)  # no production lifespan/startup workers
            self.addCleanup(client.close)
            def send(op, **body):
                return client.post('/api/v1/tencent/'+op, json=dict(deviceId=DEVICE, **body), headers=auth)
            self.assertEqual(client.post('/api/v1/tencent/claim', json={'deviceId': DEVICE}).status_code, 401)
            self.assertEqual(client.get(base+'tencent', headers=auth).status_code, 401)
            start = send('claim').json()
            task = start['task']
            self.assertEqual(task['missing'], tx.PILES)
            self.assertEqual(send('claim', generation=start['generation']).json(), start)
            lease = dict(taskId=1, leaseToken=task['leaseToken'], generation=start['generation'])
            self.assertEqual(send('renew', **lease).json()['status'], 'RUNNING')
            self.assertEqual(send('release', **lease).json()['status'], 'PENDING')
            lease['leaseToken'] = send('claim').json()['task']['leaseToken']
            stop = client.post(base+'stop-all', json={'requestId': 'unit-1'}, headers=dashboard)
            self.assertEqual(stop.status_code, 200, stop.text)
            self.assertEqual(send('claim', generation=start['generation']).status_code, 409)
            self.assertEqual(send('renew', **lease).status_code, 409)
            self.assertEqual(send('result', **lease).status_code, 409)
            new = send('claim').json()
            submission = dict(taskId=1, generation=new['generation'], leaseToken=new['task']['leaseToken'], outcome='OK',
                              capturedAt=now*1000, matchedName='测试异名', guns=GUNS, gunTotal=1, prices=FEES)
            ack = send('result', **submission).json()
            self.assertEqual(ack, {'status': 'COMPLETE', 'remaining': 0, 'filled': 2})
            self.assertEqual(send('result', **submission).json(), ack)
            self.assertIsNone(send('claim', generation=new['generation']).json()['task'])
            view = client.get(base+'tencent?status=COMPLETE', headers=dashboard).json()
            self.assertEqual(view['rows'][0]['matchedName'], '测试异名')
            self.assertEqual(view['counts'], {'COMPLETE': 1})
            self.assertEqual(self.latest()[1]['fastPrices'], PRIMARY_FEE['fastPrices'])
