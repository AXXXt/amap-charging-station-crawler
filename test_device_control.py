"""Offline regression tests for authenticated per-device commands and isolated task release."""
import json
import os
import unittest
import uuid
from contextlib import closing
from unittest.mock import patch, MagicMock
from fastapi import HTTPException
from fastapi.testclient import TestClient
import api_server
import collector_monitor
import device_control
import fleet_control
import test_mobile_dispatch as dispatch_tests


class DeviceControlTests(unittest.TestCase):
    add_tasks = dispatch_tests.MobileDispatchTests.add_tasks
    claim = dispatch_tests.MobileDispatchTests.claim
    complete = dispatch_tests.MobileDispatchTests.complete

    def setUp(self):
        dispatch_tests.MobileDispatchTests.setUp(self)
        self.settings = patch.dict(os.environ, {'COLLECTOR_MONITOR_KEY': '123456'})
        self.settings.start()
        self.mysql = patch.object(api_server, '_mysql_configured', return_value=False)
        self.mysql.start()
        self.ids = {}
        for code, package in [('BD-one', 'com.baidu.BaiduMap'), ('AM-two', 'com.autonavi.minimap')]:
            result = api_server.mobile_register(api_server.MobileRegisterRequest(
                activationCode='activate', deviceCode=code, name=code, appVersion='test',
                capabilities={'targetPackage': package, 'remoteDeviceControl': 1, 'remoteMapRestart': 1, 'fleetStopSupported': True}))
            self.devices[code] = result['deviceToken']
            self.ids[code] = result['device']['id']

    def tearDown(self):
        self.mysql.stop()
        self.settings.stop()
        dispatch_tests.MobileDispatchTests.tearDown(self)

    def auth(self, code):
        return 'Bearer ' + self.devices[code]

    def control(self, code):
        return api_server.mobile_config(self.auth(code))['fleetControl']

    def command(self, code, action='START', request='request-1'):
        return api_server.collector_monitor_device_command(self.ids[code],
            api_server.MonitorDeviceCommandRequest(requestId=request, action=action), '123456')['command']

    def ack(self, code, command, status='APPLIED'):
        return api_server.mobile_device_command_result(api_server.DeviceCommandAckRequest(
            commandId=command['commandId'], status=status), self.auth(code))['command']

    def pair(self, code='AM-two', **override):
        with closing(api_server.mobile_conn()) as conn, conn:
            for current in ('AM-two', 'BD-one'):
                row = conn.execute('SELECT * FROM collector_device WHERE id=?', (self.ids[current],)).fetchone()
                caps = dict(json.loads(row['capabilities']), phonePair='a'*64, collectorSwitch=1,
                            collectionRunning=current == code, accessibilityConnected=True,
                            health={'screenOn': True, 'locked': False, 'shizuku': 'READY'})
                caps.pop('plannedRestKind', None)
                if current != code:
                    caps.update(override)
                conn.execute('UPDATE collector_device SET capabilities=?,last_heartbeat_at=? WHERE id=?',
                             (json.dumps(caps), api_server._mobile_utc(), self.ids[current]))

    def heartbeat(self, code, **changes):
        with closing(api_server.mobile_conn()) as conn:
            caps = json.loads(conn.execute('SELECT capabilities FROM collector_device WHERE id=?',
                                            (self.ids[code],)).fetchone()[0])
        caps.update(changes)
        api_server.mobile_heartbeat(api_server.MobileHeartbeatRequest(status='STOPPED', capabilities=caps), self.auth(code))

    def pointer(self, code):
        with closing(api_server.mobile_conn()) as conn:
            return conn.execute('SELECT current_task_id FROM collector_device WHERE id=?', (self.ids[code],)).fetchone()[0]

    def freeze_amap(self):
        self.pair('BD-one')
        self.heartbeat('AM-two', peerWake=1)
        with closing(api_server.mobile_conn()) as conn, conn:
            conn.execute("UPDATE collector_device SET last_heartbeat_at='2001-01-01T00:00:00+00:00' WHERE id=?",
                         (self.ids['AM-two'],))

    def test_frozen_peer_requires_upgrade_and_fresh_heartbeat_before_start(self):
        self.freeze_amap()
        with self.assertRaises(HTTPException):
            self.command('BD-one', 'SWITCH')
        self.heartbeat('BD-one', peerWake=1)
        stop = self.command('BD-one', 'SWITCH')
        self.assertFalse(self.control('BD-one')['deviceCommand']['switchPeerAwake'])
        self.assertIsNone(self.control('AM-two')['deviceCommand'])
        self.heartbeat('AM-two')
        self.assertTrue(self.control('BD-one')['deviceCommand']['switchPeerAwake'])
        self.assertEqual('APPLIED', self.ack('BD-one', stop)['status'])
        self.assertEqual('PRIORITY_DETAIL', self.control('AM-two')['deviceCommand']['mode'])

    def test_frozen_peer_without_wake_response_never_starts(self):
        self.freeze_amap()
        self.heartbeat('BD-one', peerWake=1)
        stop = self.command('BD-one', 'SWITCH')
        self.assertEqual('FAILED', self.ack('BD-one', stop)['status'])
        self.assertIsNone(self.control('AM-two')['deviceCommand'])

    def test_resume_only_clears_expired_stopped_peer_pointer(self):
        self.add_tasks(1)
        task = self.claim('AM-two')
        self.pair('idle')
        self.heartbeat('AM-two')
        self.heartbeat('AM-two')
        def resume():
            return api_server.mobile_resume_device(api_server.FleetGenerationRequest(stopGeneration=0),
                                                   self.auth('BD-one'))['fleetControl']
        with self.assertRaises(HTTPException) as busy:
            resume()
        self.assertEqual('SWITCH_PEER_BUSY', busy.exception.detail)
        self.assertEqual(task['id'], self.pointer('AM-two'))
        with closing(api_server.mobile_conn()) as conn, conn:
            conn.execute("UPDATE scan_task SET lease_expires_at='2020-01-01T00:00:00+00:00' WHERE id=?", (task['id'],))
        self.assertFalse(resume()['stopRequired'])
        self.assertIsNone(self.pointer('AM-two'))
        with closing(api_server.mobile_conn()) as conn:
            self.assertEqual('LEASED', conn.execute('SELECT status FROM scan_task WHERE id=?', (task['id'],)).fetchone()[0])

    def test_stopped_pointer_kept_for_rest_active_unknown_or_live_mysql_lease(self):
        self.pair('idle')
        api_server._update_monitor_device_task(self.ids['AM-two'], 'old', 'STOPPED')
        self.heartbeat('AM-two', plannedRestKind='BACKOFF')
        self.assertEqual('old', self.pointer('AM-two'))
        self.heartbeat('AM-two', plannedRestKind=None, collectionRunning=True)
        self.assertEqual('old', self.pointer('AM-two'))
        with patch.object(api_server, '_mysql_configured', return_value=True), \
                patch.object(api_server, '_mysql_device_has_live_lease', side_effect=[True, api_server.pymysql.OperationalError()]):
            for _ in range(2):
                self.heartbeat('AM-two', collectionRunning=False)
                self.assertEqual('old', self.pointer('AM-two'))
        self.heartbeat('AM-two')
        self.assertIsNone(self.pointer('AM-two'))

    def test_late_return_cannot_clear_new_task_and_switch_repairs_stale_pointer(self):
        self.pair('BD-one')
        api_server._update_monitor_device_task(self.ids['AM-two'], 'new', 'STOPPED')
        api_server._update_monitor_device_task(self.ids['AM-two'], '', 'IDLE', 'RETURNED', finished_task='old')
        self.assertEqual('new', self.pointer('AM-two'))
        self.assertTrue(self.command('BD-one', 'SWITCH')['switching'])
        self.assertIsNone(self.pointer('AM-two'))

    def test_switch_release_then_stop_receipt_then_one_target_start(self):
        self.add_tasks(2)
        self.claim('AM-two')
        self.pair()
        cmd = self.command('AM-two', 'SWITCH')
        self.assertTrue(cmd['switching'])
        self.assertEqual('STOP', cmd['action'])
        self.assertEqual(1, cmd['releasedTaskCount'])
        self.assertIsNone(self.control('BD-one')['deviceCommand'])
        for action in ('START', 'SWITCH'):
            with self.assertRaises(HTTPException):
                self.command('BD-one', action, 'too-early')
        self.ack('AM-two', cmd)
        start = self.control('BD-one')['deviceCommand']
        self.assertEqual(('START', 'DEVICE_DISPATCH', True), (start['action'], start['mode'], start['switching']))
        self.ack('AM-two', cmd)
        self.assertEqual(start, self.control('BD-one')['deviceCommand'])
        self.assertEqual(cmd['commandId'], self.command('AM-two', 'SWITCH')['commandId'])
        self.assertTrue(self.control('AM-two')['stopRequired'])
        self.ack('BD-one', start)
        self.pair('BD-one')
        back = self.command('BD-one', 'SWITCH', 'back')
        self.ack('BD-one', back)
        self.assertEqual('PRIORITY_DETAIL', self.control('AM-two')['deviceCommand']['mode'])
        self.assertTrue(self.control('BD-one')['stopRequired'])

    def test_rate_limit_switch_enforces_device_and_generation(self):
        self.pair()
        client = TestClient(api_server.app)
        url = '/api/v1/devices/me/rate-limit-switch'
        body = {'requestId': str(uuid.uuid4()), 'stopGeneration': 0}
        self.assertEqual(401, client.post(url, json=body).status_code)
        self.assertEqual(403, client.post(url, json=body, headers={'Authorization': self.auth('BD-one')}).status_code)
        headers = {'Authorization': self.auth('AM-two')}
        self.assertEqual(409, client.post(url, json=dict(body, stopGeneration=12), headers=headers).status_code)
        source = client.post(url, json=body, headers=headers).json()['command']
        self.assertTrue(source['automatic'])
        self.assertEqual(source, client.post(url, json=body, headers=headers).json()['command'])
        self.ack('AM-two', source)
        self.assertEqual('START', self.control('BD-one')['deviceCommand']['action'])
        self.assertFalse(self.control('BD-one')['deviceCommand']['automatic'])

    def test_switch_rejects_missing_mismatched_busy_or_resting_peer_before_stop(self):
        with self.assertRaises(HTTPException):
            self.command('AM-two', 'SWITCH')
        for changes in [dict(phonePair='b'*64), dict(health={}), dict(collectionRunning=True),
                        dict(plannedRestKind='BAIDU_REST'), dict(accessibilityConnected=False)]:
            self.pair(**changes)
            with self.assertRaises(HTTPException):
                self.command('AM-two', 'SWITCH')
            self.assertIsNone(self.control('AM-two')['deviceCommand'])
        self.pair()
        stop = self.command('AM-two', 'SWITCH')
        with closing(api_server.mobile_conn()) as conn, conn:
            conn.execute("UPDATE collector_device SET last_heartbeat_at='' WHERE id=?", (self.ids['BD-one'],))
        self.assertEqual('FAILED', self.ack('AM-two', stop)['status'])
        self.assertIsNone(self.control('BD-one')['deviceCommand'])

    def test_switch_never_starts_target_after_stop_failure_or_fleet_stop(self):
        self.pair()
        cmd = self.command('AM-two', 'SWITCH')
        self.ack('AM-two', cmd, 'FAILED')
        self.assertIsNone(self.control('BD-one')['deviceCommand'])
        cmd = self.command('AM-two', 'SWITCH', 'again')
        api_server.collector_monitor_stop_all(api_server.FleetStopRequest(requestId='fleet-switch'), '123456')
        with self.assertRaises(HTTPException):
            self.ack('AM-two', cmd)
        self.assertIsNone(self.control('BD-one')['deviceCommand'])
        self.assertTrue(self.control('BD-one')['stopRequired'])

    def test_switch_release_failure_blocks_target_until_release_and_stop_ack(self):
        self.pair()
        with patch.object(api_server, '_release_device_tasks', side_effect=api_server.sqlite3.OperationalError):
            with self.assertRaises(HTTPException):
                self.command('AM-two', 'SWITCH')
        self.assertIsNone(self.control('BD-one')['deviceCommand'])
        cmd = self.command('AM-two', 'SWITCH')
        self.assertTrue(cmd['releaseComplete'])
        self.assertIsNone(self.control('BD-one')['deviceCommand'])
        self.ack('AM-two', cmd)
        self.assertTrue(self.control('BD-one')['deviceCommand']['switching'])

    def test_switch_start_expires_and_old_receipt_cannot_restart_it(self):
        self.pair()
        self.ack('AM-two', self.command('AM-two', 'SWITCH'))
        command = self.control('BD-one')['deviceCommand']
        with closing(api_server.mobile_conn()) as conn, conn:
            conn.execute('UPDATE collector_device_command SET switch_until=1 WHERE id=?', (command['commandId'],))
        self.assertTrue(self.control('BD-one')['stopRequired'])
        self.assertEqual('FAILED', self.ack('BD-one', command)['status'])

    def test_switch_requires_target_receipt_before_dispatch(self):
        self.add_tasks(1)
        self.pair()
        self.ack('AM-two', self.command('AM-two', 'SWITCH'))
        target = self.control('BD-one')['deviceCommand']
        self.assertIsNone(self.claim('BD-one'))
        self.ack('BD-one', target)
        self.assertIsNotNone(self.claim('BD-one'))

    def test_switch_late_target_receipt_without_poll_cannot_allow_dispatch(self):
        self.add_tasks(1)
        self.pair()
        self.ack('AM-two', self.command('AM-two', 'SWITCH'))
        target = self.control('BD-one')['deviceCommand']
        with closing(api_server.mobile_conn()) as conn, conn:
            conn.execute('UPDATE collector_device_command SET switch_until=1 WHERE id=?', (target['commandId'],))
        self.assertEqual('FAILED', self.ack('BD-one', target)['status'])
        self.assertTrue(self.control('BD-one')['stopRequired'])
        self.assertIsNone(self.claim('BD-one'))

    def test_switch_new_target_stop_cancels_handoff(self):
        self.pair()
        source = self.command('AM-two', 'SWITCH')
        stop = self.command('BD-one', 'STOP', 'cancel')
        self.ack('BD-one', stop)
        self.assertEqual('FAILED', self.ack('AM-two', source)['status'])
        self.assertTrue(self.control('BD-one')['stopRequired'])

    def test_http_routes_require_monitor_password_and_device_auth(self):
        client = TestClient(api_server.app)
        route = '/api/v1/collector-monitor/devices/' + self.ids['BD-one'] + '/command'
        body = {'requestId': 'http', 'action': 'START'}
        for headers in ({}, {'X-Collector-Monitor-Key': 'wrong'}):
            self.assertEqual(401, client.post(route, json=body, headers=headers).status_code)
        result = client.post(route, json=body, headers={'X-Collector-Monitor-Key': '123456'})
        self.assertEqual(200, result.status_code)
        command = result.json()['command']
        ack = {'commandId': command['commandId'], 'status': 'APPLIED'}
        self.assertEqual(401, client.post('/api/v1/devices/me/command-result', json=ack).status_code)
        self.assertEqual(409, client.post('/api/v1/devices/me/command-result', json=ack,
            headers={'Authorization': self.auth('AM-two')}).status_code)
        self.assertEqual(200, client.post('/api/v1/devices/me/command-result', json=ack,
            headers={'Authorization': self.auth('BD-one')}).status_code)

    def test_start_modes_and_real_execution_receipt(self):
        baidu = self.command('BD-one')
        amap = self.command('AM-two', request='request-2')
        self.assertEqual('DEVICE_DISPATCH', baidu['mode'])
        self.assertEqual('PRIORITY_DETAIL', amap['mode'])
        self.assertEqual('QUEUED', baidu['status'])
        result = self.ack('BD-one', baidu)
        self.assertEqual('APPLIED', result['status'])
        self.assertTrue(result['acknowledgedAt'])
        self.assertEqual(result, self.ack('BD-one', baidu))

    def test_stop_releases_only_target_tasks_and_refunds_attempt(self):
        self.add_tasks(4)
        target = self.claim('BD-one')
        other = self.claim('AM-two')
        stopped = self.command('BD-one', 'STOP')
        self.assertEqual(1, stopped['releasedTaskCount'])
        self.assertIsNone(self.claim('BD-one'))
        self.assertFalse(self.control('AM-two')['stopRequired'])
        self.complete('AM-two', other)
        with self.assertRaises(HTTPException):
            self.complete('BD-one', target)
        self.assertEqual(stopped, self.command('BD-one', 'STOP'))
        self.assertEqual('APPLIED', self.ack('BD-one', stopped)['status'])
        self.assertTrue(self.control('BD-one')['stopRequired'])
        self.command('BD-one', 'START', 'resume')
        self.assertIsNotNone(self.claim('BD-one'))

    def test_recovery_refund_does_not_change_other_device_or_completed_result(self):
        self.add_tasks(3)
        conn = api_server.mobile_conn()
        with conn:
            conn.execute("UPDATE scan_task SET status='RUNNING',attempt=3,recovery_attempt=2,assigned_device_id=? WHERE id='task-000'", (self.ids['BD-one'],))
            conn.execute("UPDATE scan_task SET status='RUNNING',attempt=1,assigned_device_id=? WHERE id='task-001'", (self.ids['AM-two'],))
            conn.execute("UPDATE scan_task SET status='COMPLETED',result_summary='saved',assigned_device_id=? WHERE id='task-002'", (self.ids['BD-one'],))
        conn.close()
        self.command('BD-one', 'STOP')
        conn = api_server.mobile_conn()
        rows = {r['id']: dict(r) for r in conn.execute('SELECT * FROM scan_task')}
        conn.close()
        self.assertEqual(('FAILED', 3, 1), tuple(rows['task-000'][k] for k in ('status', 'attempt', 'recovery_attempt')))
        self.assertEqual('RUNNING', rows['task-001']['status'])
        self.assertEqual(('COMPLETED', 'saved'), tuple(rows['task-002'][k] for k in ('status', 'result_summary')))

    def test_release_barrier_survives_restart_and_same_request_finishes(self):
        self.add_tasks(1)
        self.claim('BD-one')
        conn = api_server.mobile_conn()
        device = conn.execute('SELECT * FROM collector_device WHERE id=?', (self.ids['BD-one'],)).fetchone()
        pending = device_control.begin(conn, device, 'BAIDU', 'STOP', 'partial', 0, api_server._mobile_utc())
        command_id = pending['id']
        conn.close()
        api_server.init_mobile_db()
        self.assertFalse(self.control('BD-one')['releaseComplete'])
        self.assertFalse(self.control('AM-two')['stopRequired'])
        self.assertIsNone(self.claim('BD-one'))
        with self.assertRaises(HTTPException):
            self.command('BD-one', 'START', 'too-early')
        with self.assertRaises(HTTPException):
            self.ack('BD-one', {'commandId': command_id})
        done = self.command('BD-one', 'STOP', 'partial')
        self.assertTrue(done['releaseComplete'])
        self.assertEqual(1, done['releasedTaskCount'])

    def test_all_stop_supersedes_start_and_new_start_only_resumes_one(self):
        old = self.command('BD-one')
        stopped = api_server.collector_monitor_stop_all(api_server.FleetStopRequest(requestId='all-stop'), '123456')
        self.assertIsNone(self.control('BD-one')['deviceCommand'])
        with self.assertRaises(HTTPException):
            self.ack('BD-one', old)
        self.assertEqual('CANCELLED', self.command('BD-one')['status'])
        self.assertTrue(self.control('BD-one')['stopRequired'])
        self.command('BD-one', request='after-all-stop')
        self.assertFalse(self.control('BD-one')['stopRequired'])
        self.assertTrue(self.control('AM-two')['stopRequired'])
        self.assertEqual(stopped['stopGeneration'], self.control('BD-one')['stopGeneration'])

    def test_manual_resume_cancels_individual_command_and_old_ack(self):
        stop = self.command('BD-one', 'STOP')
        api_server.mobile_resume_device(api_server.FleetGenerationRequest(stopGeneration=0), self.auth('BD-one'))
        self.assertFalse(self.control('BD-one')['stopRequired'])
        with self.assertRaises(HTTPException): self.ack('BD-one', stop)

    def test_old_global_ack_does_not_ack_new_device_stop(self):
        generation = api_server.collector_monitor_stop_all(api_server.FleetStopRequest(requestId='fleet'), '123456')['stopGeneration']
        api_server.mobile_acknowledge_stop(api_server.FleetGenerationRequest(stopGeneration=generation), self.auth('BD-one'))
        self.command('BD-one', request='start-new')
        stop = self.command('BD-one', 'STOP', 'device-stop')
        conn = api_server.mobile_conn()
        operations = collector_monitor.read_operations(conn)
        conn.close()
        device = next(d for d in operations['devices'] if d['id'] == self.ids['BD-one'])
        self.assertFalse(device['stopAcknowledged'])
        self.ack('BD-one', stop)
        conn = api_server.mobile_conn()
        device = next(d for d in collector_monitor.read_operations(conn)['devices'] if d['id'] == self.ids['BD-one'])
        conn.close()
        self.assertTrue(device['stopAcknowledged'])

    def test_request_id_conflict_and_old_app_are_rejected(self):
        self.command('BD-one')
        with self.assertRaises(HTTPException): self.command('AM-two')
        with self.assertRaises(HTTPException): self.command('BD-one', 'STOP')
        conn = api_server.mobile_conn()
        with conn: conn.execute("UPDATE collector_device SET capabilities='{}' WHERE id=?", (self.ids['AM-two'],))
        conn.close()
        with self.assertRaises(HTTPException) as error: self.command('AM-two', request='old-app')
        self.assertEqual('DEVICE_APP_UPGRADE_REQUIRED', error.exception.detail)

    def test_superseded_start_cannot_receive_ack_or_unstop(self):
        old = self.command('BD-one')
        stop = self.command('BD-one', 'STOP', 'new-stop')
        with self.assertRaises(HTTPException): self.ack('BD-one', old)
        self.assertEqual('CANCELLED', self.command('BD-one')['status'])
        self.assertTrue(self.control('BD-one')['stopRequired'])
        self.ack('BD-one', stop, 'FAILED')
        self.assertTrue(self.control('BD-one')['stopRequired'])

    def test_restart_releases_only_selected_device_and_fences_claim_until_receipt(self):
        self.add_tasks(4)
        target = self.claim('BD-one')
        other = self.claim('AM-two')
        command = self.command('BD-one', 'RESTART')
        self.assertEqual(1, command['releasedTaskCount'])
        self.assertTrue(command['releaseComplete'])
        self.assertTrue(self.control('BD-one')['restartPending'])
        self.assertIsNone(self.claim('BD-one'))
        self.complete('AM-two', other)
        with self.assertRaises(HTTPException): self.complete('BD-one', target)
        self.assertEqual(command, self.command('BD-one', 'RESTART'))
        self.ack('BD-one', command)
        self.assertFalse(self.control('BD-one')['restartPending'])
        self.assertIsNotNone(self.claim('BD-one'))

    def test_failed_restart_stays_stopped_until_explicit_new_command(self):
        self.add_tasks(2)
        command = self.command('BD-one', 'RESTART')
        failed = self.ack('BD-one', command, 'FAILED')
        self.assertTrue(self.control('BD-one')['stopRequired'])
        self.assertIsNone(self.claim('BD-one'))
        self.assertEqual(failed, self.ack('BD-one', command, 'FAILED'))
        self.command('BD-one', 'START', 'after-failure')
        self.assertIsNotNone(self.claim('BD-one'))

    def test_restart_can_resume_one_device_after_fleet_stop_and_is_superseded_by_stop(self):
        self.add_tasks(1)
        api_server.collector_monitor_stop_all(api_server.FleetStopRequest(requestId='all'), '123456')
        command = self.command('BD-one', 'RESTART')
        self.assertFalse(self.control('BD-one')['fleetStopRequired'])
        self.assertTrue(self.control('AM-two')['fleetStopRequired'])
        self.assertIsNone(self.claim('BD-one'))
        self.command('BD-one', 'STOP', 'stop-during-restart')
        with self.assertRaises(HTTPException): self.ack('BD-one', command)
        self.assertTrue(self.control('BD-one')['stopRequired'])

    def test_restart_release_barrier_is_durable_and_retryable(self):
        self.add_tasks(1)
        self.claim('BD-one')
        conn = api_server.mobile_conn()
        device = conn.execute('SELECT * FROM collector_device WHERE id=?', (self.ids['BD-one'],)).fetchone()
        row = device_control.begin(conn, device, 'BAIDU', 'RESTART', 'partial-restart', 0, api_server._mobile_utc())
        command_id = row['id']
        conn.close()
        api_server.init_mobile_db()
        self.assertFalse(self.control('BD-one')['releaseComplete'])
        self.assertIsNone(self.claim('BD-one'))
        with self.assertRaises(HTTPException): self.ack('BD-one', {'commandId': command_id})
        done = self.command('BD-one', 'RESTART', 'partial-restart')
        self.assertTrue(done['releaseComplete'])
        self.assertEqual(command_id, done['commandId'])
        self.assertEqual(1, done['releasedTaskCount'])
        self.assertIsNone(self.claim('BD-one'))
        self.ack('BD-one', done)
        self.assertIsNotNone(self.claim('BD-one'))

    def test_restart_rejects_client_without_explicit_restart_capability(self):
        conn = api_server.mobile_conn()
        with conn:
            conn.execute('UPDATE collector_device SET capabilities=? WHERE id=?',
                (json.dumps({'targetPackage': 'com.baidu.BaiduMap', 'remoteDeviceControl': 1}), self.ids['BD-one']))
        conn.close()
        with self.assertRaises(HTTPException) as error: self.command('BD-one', 'RESTART')
        self.assertEqual('DEVICE_RESTART_UPGRADE_REQUIRED', error.exception.detail)
        self.assertIsNone(self.control('BD-one')['deviceCommand'])

    def test_mysql_release_filters_every_task_table(self):
        conn = MagicMock()
        cursor = conn.cursor.return_value.__enter__.return_value
        cursor.fetchone.return_value = {'exists': 1}
        cursor.rowcount = 2
        counts = device_control.release_mysql_leases(conn, self.ids['BD-one'], '2026-11-25 12:00:00')
        updates = [(args[0], args[1]) for args, _ in cursor.execute.call_args_list if args[0].startswith('UPDATE ')]
        self.assertEqual(3, len(updates))
        self.assertEqual(6, sum(counts.values()))
        for sql, params in updates:
            self.assertIn('AND lease_device_id=%s', sql)
            self.assertEqual(self.ids['BD-one'], params[-1])
        supplement_sql = next(sql for sql, _ in updates if sql.startswith('UPDATE station_monitor_supplement_task '))
        self.assertIn('SET status=4,', supplement_sql)
        self.assertNotIn('attempt=', supplement_sql)
        conn.commit.assert_called_once()

    def test_api_refunds_mysql_supplements_only_for_restart(self):
        now = '2026-12-14 04:00:00'
        with patch.object(api_server, '_mysql_configured', return_value=True), \
             patch.object(api_server, '_henan_mysql_conn') as connect, \
             patch.object(api_server, '_henan_mysql_utcnow', return_value=now), \
             patch.object(device_control, 'release_mysql_leases', return_value={}) as release:
            for action in ('START', 'STOP', 'RESTART'):
                with self.subTest(action=action):
                    connect.reset_mock()
                    release.reset_mock()
                    self.command('BD-one', action, 'mysql-' + action)
                    if action == 'START':
                        connect.assert_not_called()
                        release.assert_not_called()
                    else:
                        release.assert_called_once_with(connect.return_value, self.ids['BD-one'], now,
                                                        refund_supplements=action == 'RESTART')
                        connect.return_value.close.assert_called_once()

    def test_restart_mysql_release_propagates_device_filter_and_unsigned_safe_refund(self):
        conn = MagicMock()
        cursor = conn.cursor.return_value.__enter__.return_value
        cursor.fetchone.return_value = {'exists': 1}
        cursor.rowcount = 1
        device_control.release_mysql_leases(conn, self.ids['BD-one'], '2026-12-14 04:00:00',
                                           refund_supplements=True)
        updates = [(args[0], args[1]) for args, _ in cursor.execute.call_args_list if args[0].startswith('UPDATE ')]
        for sql, params in updates:
            self.assertIn('AND lease_device_id=%s', sql)
            self.assertEqual(self.ids['BD-one'], params[-1])
        sql = next(sql for sql, _ in updates if sql.startswith('UPDATE station_monitor_supplement_task '))
        self.assertIn('SET status=0,attempt=CASE WHEN attempt>0 THEN attempt-1 ELSE 0 END', sql)
        self.assertNotIn('GREATEST(', sql)
        self.assertIn("result_summary='{}'", sql)
        conn.commit.assert_called_once()

    def test_retry_restart_keeps_one_mysql_refund_receipt(self):
        with patch.object(api_server, '_mysql_configured', return_value=True), \
             patch.object(api_server, '_henan_mysql_conn'), \
             patch.object(device_control, 'release_mysql_leases', side_effect=[
                 {'station_monitor_supplement_task': 1}, {'station_monitor_supplement_task': 0}]) as release:
            first = self.command('BD-one', 'RESTART', 'mysql-retry')
            repeated = self.command('BD-one', 'RESTART', 'mysql-retry')
            self.assertEqual(first, repeated)
            self.assertEqual(1, repeated['releasedTasks']['station_monitor_supplement_task'])
            self.assertEqual(2, release.call_count)
            self.assertTrue(all(call.kwargs['refund_supplements'] for call in release.call_args_list))
            applied = self.ack('BD-one', first)
            self.assertEqual(applied, self.command('BD-one', 'RESTART', 'mysql-retry'))
            self.assertEqual(2, release.call_count)


if __name__ == '__main__': unittest.main()
