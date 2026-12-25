"""Offline: real FastAPI handlers, temporary mobile DB, fake clock / station bridge."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock, Mock, patch

from fastapi import FastAPI, HTTPException
from fastapi.testclient import TestClient

import api_server as api
import collector_competitors as roster
import high_frequency as hf
from site_exploration_bridge import SiteExplorationBridge


MONITOR = '/api/v1/collector-monitor/high-frequency'
MOBILE = '/api/v1/device-tasks/'
OBS = '/api/v1/observations/batches'
TX = '/api/v1/tencent/high-frequency/'
START = 1797912000  # Beijing daytime; epoch seconds
PRICE = {'fastPrices': [{'time': '00:00-24:00', 'totalPrice': '0.62', 'elecFee': '0.42', 'serviceFee': '0.20'}]}
PILES = {'fastAvailable': '0', 'fastTotal': '12'}
TX_PRICE = {'快充价格': [dict(start='00:00', end='24:00', price='0.74', electricity='0.54', service='0.20')]}
GUNS = [dict(id='A', type='快充', status='空闲')]


class HighFrequencyTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(api, 'MOBILE_DB_PATH', str(root / 'hf.sqlite')))
        self.enterContext(patch.object(api, 'MOBILE_ACTIVATION_CODE', 'offline'))
        self.enterContext(patch.object(api, '_mysql_configured', return_value=False))
        self.enterContext(patch.object(api.site_exploration_bridge, 'enabled', True))
        self.mysql = self.enterContext(patch.object(api, '_henan_mysql_conn'))
        self.mysql.return_value.cursor.return_value.__enter__.return_value.fetchall.return_value = []
        self.enterContext(patch.dict(os.environ, COLLECTOR_MONITOR_KEY='test-monitor', TENCENT_COLLECTOR_TOKEN='t'*32))
        self.clock = self.enterContext(patch.object(api.time, 'time', return_value=START))
        self.seed = json.loads(roster.CONFIG.read_text(encoding='utf8'))
        self.config = root / 'stations.json'
        self.enterContext(patch.object(roster, 'CONFIG', self.config))
        self.configure(1)
        api.init_mobile_db()
        app = FastAPI()
        app.router.routes.extend(r for r in api.app.routes if getattr(r, 'path', '').startswith(
            (MONITOR, MOBILE, OBS, TX, '/api/v1/devices/register')))
        self.client = self.enterContext(TestClient(app))
        self.auth = {'TENCENT': {'Authorization': 'Bearer ' + 't'*32}}
        for p, package in [('BAIDU', 'com.baidu.baidumap'), ('AMAP', 'com.autonavi.minimap')]:
            result = self.client.post('/api/v1/devices/register', json=dict(activationCode='offline', deviceCode=p,
                capabilities={'targetPackage': package, 'highFrequency': 1})).json()
            self.assertEqual(result['features']['highFrequency'], 1)
            self.auth[p] = {'Authorization': 'Bearer ' + result['deviceToken']}
        self.ui = {'X-Collector-Monitor-Key': 'test-monitor'}
        self.txid = 'tx-' + 'a'*32

    def configure(self, count):
        config = json.loads(json.dumps(self.seed))
        if count < 9:
            config['centers'] = config['centers'][:1]
            config['centers'][0]['competitors'] = config['centers'][0]['competitors'][:count]
        self.config.write_text(json.dumps(config), encoding='utf8')

    def post(self, url, p, body, status=200):
        response = self.client.post(url, headers=self.auth[p], json=body)
        self.assertEqual(response.status_code, status, response.text)
        return response.json()

    def view(self):
        response = self.client.get(MONITOR, headers=self.ui)
        self.assertEqual(response.status_code, 200)
        self.assertNotIn('leaseToken', response.text)
        self.assertNotIn(self.txid, response.text)
        return response.json()['round']

    def claim(self, p='BAIDU'):
        if p == 'TENCENT':
            return self.post(TX+'claim', p, {'deviceId': self.txid})['task']
        return self.post(MOBILE+'claim', p, dict(deviceCode=p, mode=f'MONITOR_{p}_HIGH_FREQUENCY'))['task']

    def act(self, task, op, status=200, **extra):
        p = task['id'].split('-')[1]
        return self.post(MOBILE+task['id']+'/'+op, p, dict(deviceCode=p, leaseToken=task['leaseToken'],
                         mode=f'MONITOR_{p}_HIGH_FREQUENCY', **extra), status)

    def tx(self, task, op='result', status=200, **extra):
        body = dict(deviceId=self.txid, generation=0, taskId=task['id'], leaseToken=task['leaseToken'],
                    capturedAt=self.clock.return_value*1000, matchedName='匹配', outcome='PARTIAL')
        return self.post(TX+op, 'TENCENT', {**body, **extra}, status)

    def upload(self, task, payload, status=200, **extra):
        p = task['id'].split('-')[1]
        item = dict(deviceId=p, stationId=task['stationId'], taskId=task['id'], observationId='hf:'+task['stationId'],
                    capturedAt=self.clock.return_value*1000, payload=json.dumps(dict(remoteTaskId=task['id'], **payload)))
        return self.post(OBS, p, dict(deviceCode=p, leaseToken=task['leaseToken'], observations=[{**item, **extra}]), status)

    def test_tx_session_is_read_only_and_pinned_across_stop(self):
        body = {'deviceId': self.txid}
        first = self.post(TX+'session', 'TENCENT', body)
        self.assertEqual(first, dict(generation=0, secondsSinceStop=-1))
        self.assertFalse(self.view()['online']['TENCENT'])
        self.act(self.claim(), 'fail')
        self.assertEqual(first, self.post(TX+'session', 'TENCENT', body))
        self.assertEqual(next(iter(self.view()['jobs'].values()))['status'], 'PENDING')
        with patch.object(api.tencent_recovery, 'release_all', return_value=0):
            api._stop_collection_fleet('hf-tx-session-stop', 'test')
        for op in ('claim', 'renew', 'result', 'status'):
            reply = self.post(TX+op, 'TENCENT', dict(body, generation=0, phase='RETRYING'), 409)
            self.assertEqual(reply['detail'], 'FLEET_STOPPED')
        session = self.post(TX+'session', 'TENCENT', body)
        self.assertEqual(session['generation'], 1)
        self.assertEqual(self.view()['tencentWorker']['phase'], 'STOPPED')
        self.assertEqual(hf.tencent_session(1, START, START + 15)['secondsSinceStop'], 14)
        self.assertEqual(hf.tencent_session(1, '', START)['secondsSinceStop'], 0)
        self.post(TX+'claim', 'TENCENT', dict(body, generation=1))
        self.assertEqual(self.view()['tencentWorker']['phase'], 'WAITING')

    def test_tx_worker_states_do_not_disclose_ids_or_extend_leases(self):
        body = dict(deviceId=self.txid, generation=0)
        self.post(TX+'status', 'TENCENT', body, 422)
        self.post(TX+'status', 'TENCENT', dict(body, phase='invalid'), 422)
        self.act(self.claim(), 'fail')
        task = self.claim('TENCENT')
        self.tx(task, 'renew')
        self.tx(task, 'renew')  # lost first acknowledgement
        self.assertEqual(self.view()['tencentWorker'], dict(phase='COLLECTING', at=START))
        self.clock.return_value += 100
        self.post(TX+'status', 'TENCENT', dict(body, phase='RETRYING'))
        self.assertEqual(self.view()['tencentWorker']['phase'], 'RETRYING')
        self.clock.return_value = START + hf.LEASE
        self.assertEqual(self.view()['tencentWorker']['phase'], 'OFFLINE')
        self.assertEqual(self.tx(task, 'renew', 409)['detail'], 'TASK_LEASE_STALE')
        for phase in ('HUMAN', 'ERROR', 'STOPPED'):
            self.post(TX+'status', 'TENCENT', dict(body, phase=phase))
            self.assertEqual(self.view()['tencentWorker']['phase'], phase)
            self.assertFalse(self.view()['online']['TENCENT'])

    def test_tx_one_phone_stopping_does_not_hide_its_peer(self):
        self.claim('TENCENT')
        self.post(TX+'claim', 'TENCENT', dict(deviceId='tx-'+'b'*32, generation=0))
        self.post(TX+'status', 'TENCENT', dict(deviceId=self.txid, generation=0, phase='STOPPED'))
        self.assertEqual(self.view()['tencentWorker']['phase'], 'WAITING')
        self.clock.return_value += hf.OFFLINE
        self.assertEqual(self.view()['tencentWorker']['phase'], 'OFFLINE')

    def test_http_partial_then_tencent_fills_only_missing_and_price_is_not_overwritten(self):
        self.assertIsNone(self.claim('TENCENT'))
        self.assertIsNone(self.claim('AMAP'))
        self.assertEqual(0, self.view()['number'])
        baidu = self.claim()
        self.assertEqual(baidu, self.claim())
        self.assertEqual('许昌市', baidu['city'])
        self.assertEqual(0, baidu['maxRecoveryAttempts'])
        self.act(baidu, 'ack')
        self.act(baidu, 'progress', progress={'stage': 'OPEN_DETAIL'})
        self.assertEqual(1, self.upload(baidu, PRICE)['accepted'])
        self.assertEqual(1, self.upload(baidu, PRICE)['duplicates'])
        self.assertIsNone(self.claim('TENCENT'))
        self.act(baidu, 'complete')
        tx = self.claim('TENCENT')
        self.assertEqual(tx['missing'], hf.PILES)
        self.tx(tx, 'renew')
        args = dict(prices=TX_PRICE, guns=GUNS, gunTotal=1)
        reply = self.tx(tx, **args)
        self.assertEqual(reply, self.tx(tx, **args))
        self.assertEqual(reply['remaining'], 0)
        self.assertIsNone(self.claim('AMAP'))
        result = self.view()['jobs'][baidu['stationId']]
        self.assertEqual(result['tariff']['platform'], 'BAIDU')
        self.assertEqual(result['piles']['platform'], 'TENCENT')
        self.assertEqual(result['status'], 'COMPLETE')
        bridge = Mock(enabled=True)
        with closing(api.mobile_conn()) as conn:
            self.assertEqual(hf.flush(conn, bridge, START), 2)
            self.assertEqual(hf.flush(conn, bridge, START), 0)
            self.assertEqual(0, conn.execute('SELECT COUNT(*) FROM scan_task').fetchone()[0])
        self.assertNotIn('fastPrices', bridge.upsert_result.call_args.args[4])
        self.assertTrue(bridge.upsert_result.call_args.kwargs['recovery_key'])

    def test_real_bridge_preserves_identity_and_writes_distinct_same_second_history(self):
        first = self.claim()
        self.upload(first, PRICE)
        self.act(first, 'complete')
        self.tx(self.claim('TENCENT'), 'release')
        last = self.claim('AMAP')
        self.upload(last, PILES)
        self.act(last, 'complete')

        bridge = SiteExplorationBridge({}, enabled=True)
        bridge._result_column_meta = {'captured_at': {'type': 'int'}}
        db = MagicMock()
        bridge.mysql_connect = Mock(return_value=db)
        cursor = db.cursor.return_value.__enter__.return_value
        previous = {'stationName': '原站名', 'address': '原地址'}
        cursor.fetchone.side_effect = [(json.dumps(previous), '', 'original'), None,
                                       (json.dumps({**previous, **PRICE}), '', first['id']), None]
        cursor.rowcount = 1
        with closing(api.mobile_conn()) as conn:
            self.assertEqual(2, hf.flush(conn, bridge, START))
        self.assertEqual(db.commit.call_count, 2)
        latest, history = [], []
        for call in cursor.execute.call_args_list:
            sql, params = call.args
            if not sql.startswith('INSERT INTO'):
                continue
            columns = sql.split('(', 1)[1].split(')', 1)[0].split(', ')
            row = dict(zip(columns, params))
            if 'snapshot_key' in row:
                history.append(row)
            else:
                updates = sql.split('ON DUPLICATE KEY UPDATE ')[1]
                for field in ('collected_address', 'matched_station_name', 'source_latitude', 'source_longitude'):
                    self.assertNotIn(field + ' =', updates)
                latest.append(json.loads(row['result_payload']))
        self.assertEqual([first['id'], last['id']], [h['task_id'] for h in history])
        self.assertNotEqual(history[0]['snapshot_key'], history[1]['snapshot_key'])
        self.assertEqual(history[0]['pile_total'], 0)
        self.assertEqual(history[1]['pile_total'], 12)
        self.assertEqual(json.loads(history[1]['price_json'])['fastPrices'], [])
        self.assertEqual(latest[-1]['stationName'], '原站名')
        self.assertEqual(latest[-1]['fastPrices'], PRICE['fastPrices'])
        self.assertEqual(latest[-1]['fastAvailable'], '0')

    def test_lost_completion_does_not_open_the_same_station_twice(self):
        t = self.claim()
        self.act(t, 'ack')
        self.assertIsNone(self.claim())
        self.upload(t, PILES)
        self.assertIsNone(self.claim())
        tx = self.claim('TENCENT')
        self.assertEqual(tx['missing'], hf.TARIFF)
        self.assertEqual(tx, self.claim('TENCENT'))  # lost first claim response
        self.tx(tx, 'renew')
        self.assertIsNone(self.claim('TENCENT'))
        self.tx(tx, prices=TX_PRICE)
        self.assertEqual('COMPLETE', self.view()['jobs'][t['stationId']]['status'])

    def test_one_failed_write_does_not_block_other_stations_or_reorder_its_own(self):
        self.configure(2)
        first = self.claim()
        self.upload(first, PRICE)
        self.act(first, 'complete')
        self.tx(self.claim('TENCENT'), guns=GUNS, gunTotal=1)
        second = self.claim()
        self.upload(second, PILES)
        bridge = Mock(enabled=True)
        bridge.upsert_result.side_effect = [RuntimeError('offline'), True, True, True]
        with closing(api.mobile_conn()) as conn:
            with self.assertRaises(RuntimeError):
                hf.flush(conn, bridge, START)
            self.assertEqual(1, hf.flush(conn, bridge, START + 1))
            self.assertEqual(second['stationId'], bridge.upsert_result.call_args.args[2])
            self.assertEqual(2, hf.flush(conn, bridge, START + 60))
        self.assertEqual(0, self.view()['pendingWrites'])
        self.assertEqual(bridge.upsert_result.call_args_list[0], bridge.upsert_result.call_args_list[2])
        self.assertIn('HF-TENCENT-', bridge.upsert_result.call_args.args[1])

    def test_both_missing_tencent_price_then_amap_zero_idle(self):
        primary = self.claim()
        self.upload(primary, {'currentPrice': '1.30', 'fastTotal': '14'})
        self.act(primary, 'fail')
        tx = self.claim('TENCENT')
        self.assertEqual(3, tx['missing'])
        self.tx(tx, prices=TX_PRICE)
        amap = self.claim('AMAP')
        self.assertEqual(2, amap['missing'])
        self.upload(amap, {**PRICE, **PILES})
        # Even if the last RPC says failure, a previously accepted field survives.
        self.act(amap, 'fail')
        job = self.view()['jobs'][amap['stationId']]
        self.assertEqual([a['platform'] for a in job['attempts']], list(hf.PLATFORMS))
        self.assertEqual(job['tariff']['platform'], 'TENCENT')
        self.assertEqual(job['piles']['idle'], 0)
        self.assertEqual(job['missing'], 0)
        self.assertIsNone(self.claim())
        self.assertIsNone(self.claim('TENCENT'))
        self.assertIsNone(self.claim('AMAP'))

    def test_mobile_and_tx_lease_fencing_and_partial_terminal(self):
        task = self.claim()
        self.act(dict(task, leaseToken='bad'), 'ack', 409)
        self.upload(task, PRICE, 422, stationId='wrong')
        self.upload(task, {**PRICE, 'sourceStationId': 'wrong'}, 422)
        self.upload(task, PRICE, 403, deviceId='wrong')
        self.upload(task, PRICE, 422, capturedAt=(START-110)*1000)
        self.upload(task, PILES)
        self.assertTrue(self.act(task, 'release')['released'])
        self.upload(task, PILES, 409)
        tx = self.claim('TENCENT')
        self.assertEqual(tx['missing'], hf.TARIFF)
        self.tx(tx, status=409, deviceId='tx-'+'b'*32)
        self.tx(tx, 'release')
        self.tx(tx, status=409)
        amap = self.claim('AMAP')
        self.act(amap, 'fail')
        self.assertEqual('PARTIAL', self.view()['jobs'][task['stationId']]['status'])

    def test_interval_auth_range_persistence_and_reschedule(self):
        def save(value, headers=self.ui):
            return self.client.post(MONITOR+'/interval', headers=headers, json={'minutes': value})
        self.assertEqual(401, save(2, {}).status_code)
        for value in (True, 0, 1441, 3.5, '10'):
            self.assertEqual(422, save(value).status_code)
        self.assertEqual(600, self.view()['intervalSeconds'])
        self.assertEqual(86400, save(1440).json()['intervalSeconds'])
        self.assertEqual(0, self.view()['number'])
        task = self.claim()
        self.assertEqual(86400, self.view()['intervalSeconds'])
        self.clock.return_value += 80
        self.assertEqual(60, save(1).json()['intervalSeconds'])
        self.assertEqual(task['id'], self.claim()['id'])  # idempotent lease, no overlap
        self.upload(task, {**PILES, **PRICE})
        self.act(task, 'complete')
        self.assertEqual(START+80, self.view()['nextAt'])
        self.assertEqual(START+900, save(15).json()['nextAt'])
        self.assertIsNone(self.claim())
        self.assertEqual(900, self.view()['intervalSeconds'])
        save(1)
        self.assertEqual(1, self.view()['number'])
        self.assertIsNotNone(self.claim())
        with closing(api.mobile_conn()) as conn:
            hf.stop(conn, START+81)
        save(5)
        self.assertTrue(self.view()['stopped'])
        self.assertIsNone(self.view()['nextAt'])

    def test_schedule_fast_round_waits_until_ten_minutes_and_new_round_has_no_old_piles(self):
        t = self.claim()
        for elapsed in (100, 250, 400):
            self.clock.return_value = START + elapsed
            self.act(t, 'progress')
        self.upload(t, {**PILES, **PRICE})
        self.act(t, 'complete')
        self.assertEqual(self.view()['nextAt'], START+600)
        self.clock.return_value = START + 599
        self.assertIsNone(self.claim())
        self.clock.return_value += 1
        self.assertIsNone(self.claim('AMAP'))
        self.assertEqual(self.view()['number'], 1)
        t2 = self.claim()
        self.assertTrue(t2['id'] != t['id'])
        self.assertIsNone(self.view()['jobs'][t['stationId']]['piles'])
        self.assertEqual(self.view()['number'], 2)
        res = self.client.get(MONITOR, headers=self.ui)
        self.assertNotIn(t['leaseToken'], res.text)
        self.assertNotIn(t2['leaseToken'], res.text)
        previous, = res.json()['history']
        self.assertNotIn('history', previous)
        self.assertNotIn('receipts', res.text)
        self.assertEqual(1, previous['number'])
        self.assertEqual(0, previous['jobs'][t['stationId']]['piles']['idle'])
        self.assertEqual(0.62, previous['jobs'][t['stationId']]['tariff']['high'])
        self.act(t, 'complete', 409)

    def test_slow_round_does_not_overlap_or_catch_up(self):
        start = self.claim()
        for i in (200, 400, 600, 800):
            self.clock.return_value = START + i
            self.act(start, 'progress')
        self.act(start, 'fail')
        tx = self.claim('TENCENT')
        for i in (1000, 1200, 1400, 1600):
            self.clock.return_value = START + i
            self.tx(tx, 'renew')
        self.tx(tx, outcome='NO_MATCH')
        amap = self.claim('AMAP')
        self.clock.return_value = START + 1850
        self.assertIsNone(self.claim())
        self.assertIsNone(self.view()['nextAt'])
        self.act(amap, 'fail')
        self.assertEqual(self.view()['nextAt'], START + 1850)
        self.assertEqual(2, self.claim()['round'])

    def test_offline_fallback_busy_client_and_restart(self):
        self.configure(2)
        t = self.claim()
        self.clock.return_value += 200
        api.init_mobile_db()
        self.act(t, 'progress')
        self.assertIsNone(self.claim('AMAP'))
        self.act(t, 'fail')
        t2 = self.claim()
        self.assertNotEqual(t['stationId'], t2['stationId'])
        self.clock.return_value += hf.OFFLINE
        self.assertEqual(t['stationId'], self.claim('AMAP')['stationId'])
        self.assertEqual('OFFLINE', self.view()['jobs'][t['stationId']]['attempts'][-1]['outcome'])
        self.clock.return_value += 121
        self.act(t2, 'ack', 409)
        self.assertEqual(t2['stationName'], self.claim('TENCENT')['station']['station_name'])

    def test_stop_all_cancels_both_queues_and_rejects_old_generation(self):
        self.configure(2)
        self.act(self.claim(), 'fail')
        tx = self.claim('TENCENT')
        baidu = self.claim()
        with patch.object(api.tencent_recovery, 'release_all', return_value=0):
            stopped = api._stop_collection_fleet('test-hf-stop', 'test')
        self.assertEqual(2, stopped['releasedTasks']['highFrequency'])
        self.assertTrue(self.view()['stopped'])
        self.tx(tx, 'renew', 409)
        self.act(baidu, 'progress', 409)
        self.assertIsNone(self.claim())
        self.assertIsNone(self.claim('TENCENT'))
        self.assertTrue(self.view()['stopped'])

    def test_exclusion_removes_unclaimed_and_restore_waits_for_next_round(self):
        self.configure(2)
        task = self.claim()
        group = self.seed['centers'][0]
        poi = group['competitors'][1]['poiId']
        for excluded in (True, False):
            change = dict(centerId=group['id'], poiId=poi, excluded=excluded)
            self.assertEqual(200, self.client.post(MONITOR+'/exclusion', json=change, headers=self.ui).status_code)
        self.assertNotIn(poi, self.view()['jobs'])
        self.upload(task, {**PILES, **PRICE})
        self.act(task, 'complete')
        self.assertIsNone(self.claim())
        self.clock.return_value += 1800
        self.claim()
        self.assertIn(poi, self.view()['jobs'])

    def test_durable_outbox_retries_same_event_and_no_new_task_on_read(self):
        task = self.claim()
        self.upload(task, PILES)
        bridge = Mock(enabled=True)
        bridge.upsert_result.side_effect = [OSError, True]
        with closing(api.mobile_conn()) as conn:
            with self.assertRaises(OSError):
                hf.flush(conn, bridge, START)
            self.assertEqual(hf.flush(conn, bridge, START+2), 0)
        api.init_mobile_db()
        self.assertEqual(self.view()['pendingWrites'], 1)
        with closing(api.mobile_conn()) as conn:
            self.assertEqual(hf.flush(conn, bridge, START+61), 1)
        self.assertEqual(self.view()['pendingWrites'], 0)
        self.assertEqual(*bridge.upsert_result.call_args_list)

    def test_concurrent_claims_deduplicate_shared_poi(self):
        self.configure(9)
        d = json.loads(self.config.read_text())
        d['centers'][1]['competitors'].append(d['centers'][0]['competitors'][0])
        self.config.write_text(json.dumps(d))
        def claim(n):
            with closing(api.mobile_conn()) as conn:
                return hf.claim(conn, 'BAIDU', str(n), START)['task']
        with ThreadPoolExecutor(max_workers=6) as executor:
            jobs = [j for j in executor.map(claim, range(12)) if j]
        self.assertEqual(9, len(jobs))
        self.assertEqual(9, len({j['stationId'] for j in jobs}))
        self.assertEqual({1}, {j['round'] for j in jobs})

    def test_daily_cache_expired_or_cross_midnight_and_invalid_counts_are_not_complete(self):
        payload = dict(**PRICE, priceSchedulePlatform='BAIDU', priceScheduleMode='REUSED',
                       priceScheduleCapturedAt=(START-100)*1000, fastTotal='1', fastAvailable='4')
        self.assertTrue(hf._mobile_fields(payload, 'BAIDU', 3, START, START).get('fastPrices'))
        self.assertFalse(hf._mobile_fields(payload, 'AMAP', 3, START, START))
        for when in (START-21600, hf.collector_monitor.midnight(START)-1):
            payload['priceScheduleCapturedAt'] = when*1000
            self.assertFalse(hf._mobile_fields(payload, 'BAIDU', 3, START, START))
        self.assertFalse(hf._mobile_fields({'currentPrice': '1.2'}, 'AMAP', 3, START, START))
        self.assertTrue(hf._mobile_fields({'currentPrice': '1.2', 'uniformPriceConfirmed': True}, 'AMAP', 3, START, START))
        self.assertFalse(hf._mobile_fields(PILES, 'AMAP', hf.TARIFF, START, START))

    def test_report_uses_exact_round_not_the_live_reference_or_client_facts(self):
        url = MONITOR + '/report'
        body = dict(number=1, startedAt=START)
        task = self.claim()
        self.upload(task, {**PRICE, **PILES})
        self.act(task, 'complete')
        self.clock.return_value += 1800
        self.claim()
        with patch.dict(os.environ, HF_REPORT_API_KEY=''), patch.object(api.high_frequency_report.requests, 'post') as post:
            self.assertEqual(401, self.client.post(url, json=body).status_code)
            self.assertEqual(422, self.client.post(url, headers=self.ui, json=dict(body, prompt='client')).status_code)
            self.assertEqual(409, self.client.post(url, headers=self.ui, json=dict(body, startedAt=START+1)).status_code)
            res = self.client.post(url, headers=self.ui, json=body)
            self.assertEqual('no-store', res.headers['Cache-Control'])
            self.assertEqual('已结束', res.json()['status'])
            self.assertIn('空闲 0 / 12', res.json()['summary'])
            self.assertIn('0.62 元/度', res.json()['summary'])
            self.assertIn('电费 0.42，服务费 0.20，总价 0.62', res.json()['pricing']['summary'])
            self.assertEqual('全天', res.json()['pricing']['rows'][0]['period'])
            self.assertIn('零空闲', res.json()['summary'])
            self.assertIsNone(res.json()['model'])
            self.assertIn('本地统计', res.json()['notice'])
            live = self.client.post(url, headers=self.ui, json=dict(number=2, startedAt=START+1800)).json()
            self.assertIn('尚无有效枪数', live['summary'])
            self.assertEqual([], live['pricing']['rows'])
            self.assertNotIn('0.62', live['pricing']['summary'])
            self.assertNotIn('0 / 12', live['summary'])
            self.assertNotIn('仍缺项', live['summary'])
            post.assert_not_called()
        self.assertEqual(2, self.view()['number'])

    def test_legacy_history_query_only_uses_hf_rows_and_merges_same_round(self):
        self.configure(2)
        task = self.claim()
        # Simulate an upgrade during round 8: no archive in the old JSON.
        with closing(api.mobile_conn()) as conn, hf._change(conn) as state:
            state['number'] = 8
        poi = task['stationId']
        key = hf.station_source_key(poi)
        started = START - 1800
        rows = [dict(source_key=key, task_id=ident, captured_at=started+30+i, price_json=json.dumps(price),
                     pile_idle=idle, pile_busy=total-idle, pile_total=total)
                for i, (ident, price, idle, total) in enumerate([
                    (f'HF-BAIDU-7001-{started}', PRICE, 0, 0),
                    (f'HF-TENCENT-7001-{started}', {}, 0, 10),
                    (f'HF-AMAP-7001-{started}-other', {}, 4, 4),
                    (f'HF-AMAP-8001-{START}', {}, 6, 6),
                    ('ORDINARY', PRICE, 8, 8),
                ])]
        with patch.object(api, '_mysql_configured', return_value=True), \
                patch.object(api.high_frequency_history, 'time') as clock, \
                patch.object(api, '_monitor_mysql_conn') as connect:
            cursor = connect.return_value.cursor.return_value.__enter__.return_value
            cursor.fetchall.return_value = rows
            clock.monotonic.return_value = 12345
            response = self.client.get(MONITOR, headers=self.ui).json()
            self.assertTrue(response['archiveAvailable'])
            self.assertIsNone(response['round']['jobs'][poi]['piles'])
            archive, = response['history']
            self.assertEqual(7, archive['number'])
            self.assertTrue(archive['archivedOnly'])
            job = archive['jobs'][poi]
            self.assertEqual(0, job['piles']['idle'])
            self.assertEqual('TENCENT', job['piles']['platform'])
            self.assertEqual(0.62, job['tariff']['low'])
            self.assertEqual('BAIDU', job['tariff']['platform'])
            self.assertEqual(0.2, job['tariff']['rates']['快充']['serviceFee'])
            self.assertEqual([archive], self.client.get(MONITOR, headers=self.ui).json()['history'])
            connect.assert_called_once()
            sql, params = cursor.execute.call_args.args
            self.assertIn("task_id LIKE 'HF-%%'", sql)
            self.assertIn('LIMIT 36', sql)
            self.assertIn(key, params)
            self.assertIn(START - 86400, params)
        with patch.object(api, '_mysql_configured', return_value=True), \
                patch.object(api, '_monitor_mysql_conn', side_effect=OSError('offline')):
            response = self.client.get(MONITOR, headers=self.ui).json()
            self.assertFalse(response['archiveAvailable'])
            self.assertEqual(8, response['round']['number'])

    def test_wrong_platform_and_unauthorized_requests_do_not_start(self):
        self.post(MOBILE+'claim', 'AMAP', dict(mode='MONITOR_BAIDU_HIGH_FREQUENCY'), 403)
        self.assertEqual(401, self.client.post(TX+'claim', json={'deviceId': self.txid}).status_code)
        self.assertEqual(0, self.view()['number'])


if __name__ == '__main__':
    unittest.main()
