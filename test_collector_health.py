"""Offline tests: never contact production MySQL, phones or chat robots."""
import base64
import io
import os
import sqlite3
import time
import unittest
from contextlib import closing
from datetime import datetime, timezone
from unittest.mock import patch

from fastapi.testclient import TestClient
from PIL import Image

import api_server as api
import collector_health as health
import collector_monitor as monitor
import device_control
import test_device_control as controls


class HealthTests(unittest.TestCase):
    auth = controls.DeviceControlTests.auth
    command = controls.DeviceControlTests.command
    ack = controls.DeviceControlTests.ack
    control = controls.DeviceControlTests.control
    claim = controls.DeviceControlTests.claim
    add_tasks = controls.DeviceControlTests.add_tasks

    def setUp(self):
        controls.DeviceControlTests.setUp(self)
        self.addCleanup(controls.DeviceControlTests.tearDown, self)
        self.enterContext(patch.dict(os.environ, {'COLLECTOR_WECHAT_WEBHOOK': ''}))
        self.client = TestClient(api.app)
        self.addCleanup(self.client.close)
        self.now = int(time.time())
        self.device_id = self.ids['BD-one']
        self.base = '/api/v1/collector-monitor/devices/' + self.device_id
        self.headers = {'X-Collector-Monitor-Key': '123456'}
        self.conn = self.enterContext(closing(api.mobile_conn()))
        self.beat()

    def test_subsecond_heartbeat_is_online(self):
        stamp = datetime.fromtimestamp(self.now+0.9, timezone.utc).isoformat()
        self.assertTrue(monitor.heartbeat_recent(stamp, self.now))
        self.assertFalse(monitor.heartbeat_recent(stamp, self.now-1))
        self.assertFalse(monitor.heartbeat_recent(stamp, self.now+91))

    def beat(self, **metrics):
        h = dict(version=1, screenOn=True, locked=False, mapForeground=True, capture='READY',
                 shizuku='READY', battery=80, freeMb=2000, tempTenths=350, plugged=True)
        h.update(metrics)
        api.mobile_heartbeat(api.MobileHeartbeatRequest(capabilities={
            'targetPackage': 'com.baidu.BaiduMap', 'collectionRunning': True, 'accessibilityConnected': True,
            'remoteDeviceControl': 1, 'remoteMapRestart': 1, 'health': h}), self.auth('BD-one'))

    def device(self):
        return next(d for d in monitor.read_operations(self.conn)['devices'] if d['id'] == self.device_id)

    def policy(self, restart=True, capture=True):
        result = self.client.post(self.base + '/policy', headers=self.headers,
                                  json={'autoRestart': restart, 'autoCapture': capture})
        self.assertEqual(200, result.status_code)

    def request(self):
        return self.client.post(self.base + '/map-capture', headers=self.headers)

    def send(self, key, jpeg=None, code='BD-one'):
        return self.client.post('/api/v1/devices/me/map-capture', headers={'Authorization': self.auth(code)},
                                json={'id': key, 'jpeg': jpeg})

    def test_opt_in_and_api_authorization(self):
        self.assertEqual({'autoCapture': False, 'autoRestart': False}, self.device()['policy'])
        self.assertEqual(401, self.client.post(self.base+'/map-capture').status_code)
        self.assertEqual(401, self.client.post(self.base+'/policy', json={'autoRestart': True, 'autoCapture': True}).status_code)
        self.assertEqual(422, self.client.post(self.base+'/policy', headers=self.headers,
                                               json={'autoRestart': 'true', 'autoCapture': True}).status_code)
        for values in [{'capture': 'DISABLED'}, {'locked': True}, {'screenOn': False}, {'mapForeground': False}]:
            self.beat(**values)
            self.assertEqual(409, self.request().status_code)
        self.assertEqual({'version': 1}, health.sanitize({'version': 1, 'battery': 200, 'secret': 'x', 'locked': 'false'}))

    def test_capture_identity_jpeg_replay_and_expiry(self):
        key = self.request().json()['id']
        self.assertEqual(key, self.request().json()['id'])
        self.assertEqual(key, self.control('BD-one')['captureId'])
        self.assertIsNone(self.control('AM-two')['captureId'])
        url = '/api/v1/collector-monitor/map-captures/' + key
        self.assertEqual(401, self.client.get(url).status_code)
        self.assertEqual(202, self.client.get(url, headers=self.headers).status_code)
        self.assertEqual(409, self.send(key, code='AM-two').status_code)
        self.assertEqual(422, self.send(key, 'ZmFrZQ==').status_code)
        stream = io.BytesIO()
        Image.new('RGB', (12, 20)).save(stream, format='JPEG')
        jpeg = base64.b64encode(stream.getvalue() + b'not-image-data').decode()
        self.assertEqual(204, self.send(key, jpeg).status_code)
        self.assertEqual(409, self.send(key, jpeg).status_code)
        image = self.client.get(url, headers=self.headers)
        self.assertIn('no-store', image.headers['cache-control'])
        self.assertEqual('image/jpeg', image.headers['content-type'])
        self.assertEqual((12, 20), Image.open(io.BytesIO(image.content)).size)
        self.assertNotIn(b'not-image-data', image.content)
        pending = self.request().json()['id']
        with self.conn:
            health.maintain(self.conn, self.now + 35)
        self.assertEqual(409, self.send(pending, jpeg).status_code)
        self.assertEqual('TIMEOUT', self.device()['captures'][0]['status'])
        with self.conn:
            health.maintain(self.conn, self.now + 86500)
        self.assertEqual(404, self.client.get(url, headers=self.headers).status_code)

    def test_evidence_bound_and_single_request_for_repeated_failure(self):
        self.policy()
        with self.conn:
            for i in range(15):
                health.request_capture(self.conn, self.device_id, 'MANUAL', self.now-600+31*i)
            health.maintain(self.conn, self.now)
            for _ in range(3):
                health.task_result(self.conn, self.device_id, False, self.now)
            for _ in range(2):
                health.reconcile(self.conn, self.device(), self.now, True)
        self.assertEqual(12, self.conn.execute('SELECT COUNT(*) FROM monitor_capture').fetchone()[0])
        alerts = monitor.read_operations(self.conn)['alerts']
        self.assertEqual(['COLLECTION'], [x['kind'] for x in alerts])
        self.assertEqual(self.control('BD-one')['captureId'], alerts[0]['captureId'])
        with self.conn:
            health.task_result(self.conn, self.device_id, True, self.now)
            health.reconcile(self.conn, self.device(), self.now, True)
        self.assertTrue(monitor.read_operations(self.conn)['alerts'][0]['closed'])

    def test_wechat_retry_and_recovery(self):
        os.environ['COLLECTOR_WECHAT_WEBHOOK'] = 'https://example.org/send?key=ignored'
        self.assertIsNone(health.webhook())
        os.environ['COLLECTOR_WECHAT_WEBHOOK'] = 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=mock'
        self.beat(tempTenths=460)
        with self.conn:
            health.reconcile(self.conn, self.device(), self.now, True)
        with patch.object(health.urllib.request, 'build_opener') as opener:
            send = opener.return_value.open
            send.return_value.__enter__.return_value.read.side_effect = [b'{"errcode":1}', b'{"errcode":0}', b'{"errcode":0}']
            for delay in [0, 20, 61, 62]:
                health.notify(self.conn, self.now+delay)
            self.assertEqual(2, send.call_count)
            self.beat()
            with self.conn:
                health.reconcile(self.conn, self.device(), self.now+63, True)
            health.notify(self.conn, self.now+63)
            self.assertEqual(3, send.call_count)
            self.assertEqual('SENT', monitor.read_operations(self.conn)['alerts'][0]['notify'])

    def test_restart_must_claim_then_report_a_new_snapshot(self):
        self.add_tasks(2)
        self.ack('BD-one', self.command('BD-one', 'RESTART'))
        task = self.claim('BD-one')['id']
        claimed = self.device()['restarts'][0]['claimedAt']
        self.assertTrue(claimed)
        self.assertIn('NO_RESULT', health.detect(self.conn, self.device(), claimed + 600))
        for device, ref, timestamp in [(self.ids['AM-two'], task, claimed), (self.device_id, 'old', claimed), (self.device_id, task, claimed-1)]:
            device_control.track_snapshot(self.conn, device, ref, timestamp, claimed+1)
        self.assertIsNone(self.device()['restarts'][0]['recoveredAt'])
        for delay in (3, 5):
            device_control.track_snapshot(self.conn, self.device_id, task, claimed+1, claimed+delay)
        self.assertEqual(claimed+3, self.device()['restarts'][0]['recoveredAt'])
        self.assertNotIn('NO_RESULT', health.detect(self.conn, self.device(), claimed+600))

    def test_diagnostics_write_failure_does_not_break_claim(self):
        self.add_tasks(1)
        self.ack('BD-one', self.command('BD-one', 'RESTART'))
        with patch.object(device_control, 'track_claim', side_effect=sqlite3.OperationalError('busy')):
            self.assertTrue(self.claim('BD-one'))

    def stall(self):
        self.add_tasks(1)
        task = self.claim('BD-one')['id']
        with self.conn:
            self.conn.execute('UPDATE collector_device SET current_task_id=? WHERE id=?', (task, self.device_id))
            self.conn.execute("UPDATE collector_monitor_progress SET enabled_at=?,task_ref=?,changed_at=?,stage='SEARCH' WHERE device_id=?",
                              (self.now-400, task, self.now-400, self.device_id))
        self.ingestion = {'cutoff': self.now, 'claimableSince': {'BAIDU': self.now-600}, 'devices': {}}
        self.enterContext(patch.object(api, '_monitor_ingestion', return_value=self.ingestion))
        self.enterContext(patch.object(api, '_mysql_configured', return_value=True))
        self.enterContext(patch.object(api, '_henan_mysql_conn'))
        self.lease = {'status': 'RUNNING', 'assigned_device_id': self.device_id, 'lease_token': 'abc',
                      'lease_expires_at': datetime.fromtimestamp(self.now+120, timezone.utc)}
        self.enterContext(patch.object(api.monitor_scheduler, 'get_task', return_value=self.lease))
        self.release = self.enterContext(patch.object(device_control, 'release_mysql_leases', return_value={}))

    def tick(self):
        with self.conn:
            self.conn.execute('UPDATE monitor_tick SET due=0')
        api._health_tick()

    def test_auto_restart_requires_current_lease_and_waits_for_evidence(self):
        self.stall()
        self.policy()
        self.tick()
        key = self.control('BD-one')['captureId']
        self.assertTrue(key)
        self.assertFalse(self.release.called)
        self.assertEqual(204, self.send(key).status_code)
        self.lease['assigned_device_id'] = self.ids['AM-two']
        self.tick()
        self.assertFalse(self.release.called)
        self.lease['assigned_device_id'] = self.device_id
        self.tick()
        self.tick()
        self.release.assert_called_once()
        self.assertTrue(self.release.call_args.kwargs['refund_supplements'])
        command = self.control('BD-one')['deviceCommand']
        self.assertTrue(command['automatic'] and command['releaseComplete'])
        self.assertEqual('RESTART', command['action'])
        self.assertIsNone(self.control('AM-two')['deviceCommand'])
        with self.assertRaises(api.HTTPException):
            self.command('BD-one', 'RESTART', command['requestId'])
        with self.conn:
            self.conn.execute("UPDATE collector_device_command SET requested_at='2000-01-01T00:00:00+00:00'")
        self.assertEqual('FAILED', self.control('BD-one')['deviceCommand']['status'])
        self.assertTrue(self.control('BD-one')['stopRequired'])

    def test_partial_release_stays_blocked_until_retry(self):
        self.stall()
        self.policy(capture=False)
        self.release.side_effect = api.pymysql.OperationalError('offline')
        self.tick()
        with self.conn:
            self.conn.execute("UPDATE collector_device_command SET requested_at='2000-01-01T00:00:00+00:00'")
            health.maintain(self.conn, self.now)
        self.assertFalse(self.control('BD-one')['releaseComplete'])
        self.release.side_effect = None
        self.tick()
        self.assertTrue(self.control('BD-one')['releaseComplete'])
        self.assertEqual('FAILED', self.control('BD-one')['deviceCommand']['status'])

    def test_guards_and_cooldown(self):
        self.stall()
        d = self.device()
        d['diagnostic'] = monitor.device_diagnostic(d, self.ingestion, self.now)
        self.assertFalse(health.may_restart(self.conn, d, self.now))
        d['policy']['autoRestart'] = True
        self.assertTrue(health.may_restart(self.conn, d, self.now))
        for changes in [dict(stopRequired=True), dict(runRequested=False), dict(online=False), dict(currentTaskId=None),
                        dict(diagnostic={'state': 'RESTING'}), dict(health={**d['health'], 'locked': True}),
                        dict(health={**d['health'], 'tempTenths': 450}), dict(health={**d['health'], 'mapForeground': False})]:
            self.assertFalse(health.may_restart(self.conn, {**d, **changes}, self.now))
        for age, expected in [(1000, True), (700, False)]:
            ts = datetime.fromtimestamp(self.now-age, timezone.utc).isoformat()
            with self.conn:
                self.conn.execute("""INSERT INTO collector_device_command(device_id,request_id,action,mode,
                    fleet_generation,requested_at,automatic) VALUES(?,?,'RESTART','DEVICE_DISPATCH',0,?,1)""", (self.device_id, ts, ts))
            self.assertEqual(expected, health.may_restart(self.conn, d, self.now))
        with self.conn:
            self.conn.execute('DELETE FROM collector_device_command WHERE id=1')
            self.conn.execute('UPDATE collector_device_command SET requested_at=?', (api._mobile_utc(),))
        self.assertFalse(health.may_restart(self.conn, d, self.now))
