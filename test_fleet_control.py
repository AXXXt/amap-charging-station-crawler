"""Offline tests: stop/release barrier, stale leases, and manual device resume."""
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import MagicMock, patch

from fastapi import HTTPException
import api_server
import fleet_control
import cross_platform_monitor as supplements
import test_cross_platform_monitor as cross_tests
from test_mobile_dispatch import MobileDispatchTests


class FleetStopTests(unittest.TestCase):
    register = MobileDispatchTests.register
    add_tasks = MobileDispatchTests.add_tasks
    claim = MobileDispatchTests.claim
    complete = MobileDispatchTests.complete

    def setUp(self):
        MobileDispatchTests.setUp(self)
        self.controller = patch.dict(os.environ, {"MOBILE_FLEET_CONTROLLER_DEVICE_CODES": "BD-controller"})
        self.controller.start()
        self.mysql = patch.object(api_server, "_mysql_configured", return_value=False)
        self.mysql.start()
        self.register("BD-controller")
        self.register("AM-device")

    def tearDown(self):
        self.mysql.stop()
        self.controller.stop()
        MobileDispatchTests.tearDown(self)

    def auth(self, code):
        return "Bearer " + self.devices[code]

    def stop(self, request_id="stop-one"):
        return api_server.mobile_stop_all(api_server.FleetStopRequest(requestId=request_id), self.auth("BD-controller"))

    def control(self, code):
        return api_server.mobile_config(self.auth(code))["fleetControl"]

    def resume(self, code, generation):
        return api_server.mobile_resume_device(api_server.FleetGenerationRequest(stopGeneration=generation), self.auth(code))

    def test_stop_releases_active_tasks_and_blocks_both_devices(self):
        self.add_tasks(3)
        old = self.claim("AM-device")
        self.claim("BD-controller")
        response = self.stop()
        self.assertEqual(2, response["releasedTaskCount"])
        self.assertIsNone(self.claim("AM-device"))
        self.assertIsNone(self.claim("BD-controller"))
        with self.assertRaises(HTTPException) as failure:
            self.complete("AM-device", old)
        self.assertEqual(409, failure.exception.status_code)
        conn = api_server.mobile_conn()
        rows = conn.execute("SELECT status, attempt, lease_token FROM scan_task").fetchall()
        conn.close()
        self.assertTrue(all(row["status"] == "PENDING" and row["attempt"] == 0 and not row["lease_token"] for row in rows))

    def test_manual_resume_applies_only_to_one_device_and_survives_restart(self):
        self.add_tasks(2)
        generation = self.stop()["stopGeneration"]
        api_server.init_mobile_db()
        self.register("AM-device")
        self.assertTrue(self.control("AM-device")["stopRequired"])
        self.resume("AM-device", generation)
        self.assertIsNotNone(self.claim("AM-device"))
        self.assertIsNone(self.claim("BD-controller"))

    def test_retry_same_request_is_idempotent_even_after_resume(self):
        response = self.stop()
        self.resume("AM-device", response["stopGeneration"])
        self.assertEqual(response, self.stop())
        self.assertFalse(self.control("AM-device")["stopRequired"])

    def test_old_resume_and_ack_cannot_override_a_new_stop(self):
        generation = self.stop()["stopGeneration"]
        current = self.stop("stop-two")["stopGeneration"]
        self.assertGreater(current, generation)
        with self.assertRaises(HTTPException):
            self.resume("AM-device", generation)
        with self.assertRaises(HTTPException):
            api_server.mobile_acknowledge_stop(api_server.FleetGenerationRequest(stopGeneration=generation), self.auth("AM-device"))
        self.assertTrue(self.control("AM-device")["stopRequired"])
        self.resume("AM-device", current)
        api_server.mobile_acknowledge_stop(api_server.FleetGenerationRequest(stopGeneration=current), self.auth("AM-device"))
        self.assertFalse(self.control("AM-device")["stopRequired"])

    def test_release_failure_keeps_claims_blocked_until_same_request_retries(self):
        self.add_tasks(1)
        self.claim("AM-device")
        conn = api_server.mobile_conn()
        fleet_control.begin_stop(conn, "stop-one", "test", api_server._mobile_utc())
        conn.close()
        self.assertFalse(self.control("AM-device")["releaseComplete"])
        self.assertIsNone(self.claim("AM-device"))
        with self.assertRaises(HTTPException):
            self.resume("AM-device", self.control("AM-device")["stopGeneration"])
        self.assertEqual(1, self.stop()["releasedTaskCount"])
        self.assertTrue(self.control("AM-device")["releaseComplete"])

    def test_refunds_recovery_attempt_and_preserves_completed_results(self):
        self.add_tasks(3)
        conn = api_server.mobile_conn()
        with conn:
            conn.execute("UPDATE scan_task SET status='RUNNING',attempt=3,recovery_attempt=2,lease_token='old' WHERE id='task-000'")
            conn.execute("UPDATE scan_task SET status='COMPLETED',attempt=1,result_summary='saved' WHERE id='task-001'")
            conn.execute("UPDATE scan_task SET status='LEASED',attempt=1 WHERE id='task-002'")
        conn.close()
        self.stop()
        conn = api_server.mobile_conn()
        rows = {row['id']:dict(row) for row in conn.execute("SELECT * FROM scan_task")}
        conn.close()
        self.assertEqual(('FAILED',3,1), tuple(rows['task-000'][key] for key in ('status','attempt','recovery_attempt')))
        self.assertEqual('saved', rows['task-001']['result_summary'])
        self.assertEqual('COMPLETED', rows['task-001']['status'])
        self.assertEqual(('PENDING',0), tuple(rows['task-002'][key] for key in ('status','attempt')))

    def test_only_controller_can_stop_all(self):
        with self.assertRaises(HTTPException) as failure:
            api_server.mobile_stop_all(api_server.FleetStopRequest(requestId="denied"), self.auth("AM-device"))
        self.assertEqual(403, failure.exception.status_code)
        self.assertEqual(0, self.control("AM-device")["stopGeneration"])

    def test_dispatch_guard_serializes_independent_connections(self):
        entered = threading.Event()
        def wait_for_guard():
            with fleet_control.dispatch_guard(api_server.MOBILE_DB_PATH):
                entered.set()
        with ThreadPoolExecutor(max_workers=1) as executor:
            with fleet_control.dispatch_guard(api_server.MOBILE_DB_PATH):
                pending = executor.submit(wait_for_guard)
                self.assertFalse(entered.wait(0.15))
            pending.result(timeout=3)
        self.assertTrue(entered.is_set())


class _ReleaseCursor(cross_tests.Cursor):
    """Translate table discovery; state transitions execute as real SQL."""
    def execute(self, sql, args=()):
        if sql.startswith('SELECT 1 FROM information_schema.tables '):
            sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=%s"
        return super().execute(sql, args)


class _ReleaseConnection(cross_tests.Connection):
    def cursor(self):
        return _ReleaseCursor(self.raw)


class SupplementRestartReleaseTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.conn = _ReleaseConnection(str(Path(temporary.name) / 'supplement.sqlite'))
        self.addCleanup(self.conn.close)
        self.conn.raw.create_function('GREATEST', 2, max)
        self.conn.raw.executescript(cross_tests.SCHEMA)
        self.now = '2026-12-14 04:00:00'
        self.stamp = supplements.unix_time(self.now)
        self.owner = 'restart-device'
        for batch, scope in ((10, 'BAIDU_MIN240_499'), (11, 'AMAP_MIN240_647')):
            self.conn.raw.execute("INSERT INTO station_monitor_batch(id,status,scope_key,current_round) VALUES(?,'ACTIVE',?,2)",
                                  (batch, scope))
            # Supplement reclaim must also work after the original round completed.
            self.conn.raw.execute("INSERT INTO station_monitor_round(id,batch_id,round_no,status) VALUES(?,?,1,'COMPLETED')",
                                  (batch * 10, batch))
        self.conn.raw.execute("INSERT INTO station_monitor_dispatch_turn VALUES('AMAP_MIN240_647','PRIMARY',?)", (self.now,))
        self.conn.commit()

    def seed(self, name, status=2, owner=None, attempt=1, target='AMAP_MIN240_647'):
        batch = 10 if target == 'AMAP_MIN240_647' else 11
        origin = 'origin-' + name
        self.conn.raw.execute(
            "INSERT INTO station_monitor_task(local_task_id,batch_id,round_id,round_no,source_key,amap_poi_id,"
            "station_name,status,attempt,result_summary) VALUES(?,?,?,1,?,?,?,'COMPLETED',1,'saved-original')",
            (origin, batch, batch * 10, 'source-' + name, 'poi-' + name, 'Station ' + name))
        self.conn.raw.execute(
            "INSERT INTO site_exploration_charging_station_dynamic_history(task_id,source_key,current_price) VALUES(?,?,?)",
            (origin, 'source-' + name, '0.80'))
        values = {
            'local_task_id': 'XPL-' + name, 'origin_task_id': origin,
            'origin_batch_id': batch, 'origin_round_id': batch * 10, 'target_scope_key': target,
            'reason': 'NO_VALID_RESULT', 'status': status, 'attempt': attempt, 'max_attempts': 1,
            'lease_device_id': self.owner if owner is None else owner, 'lease_token': 'old-' + name,
            'lease_expires_at': self.stamp + 600, 'available_at': self.stamp - 100,
            'started_at': self.stamp - 30, 'finished_at': self.stamp - 10,
            'deadline_at': self.stamp + 3600, 'last_error': 'old-error',
            'progress': '{"diagnostic":"preserve"}', 'result_summary': '{"old":true}',
            'created_at': self.stamp - 200, 'updated_at': self.stamp - 30,
        }
        self.conn.raw.execute(
            'INSERT INTO station_monitor_supplement_task (' + ','.join(values) + ') VALUES (' +
            ','.join('?' for _ in values) + ')', tuple(values.values()))
        self.conn.commit()
        return values['local_task_id']

    def rows(self):
        return {row['local_task_id']: dict(row) for row in self.conn.raw.execute(
            'SELECT * FROM station_monitor_supplement_task ORDER BY id')}

    def protected_rows(self):
        return {table: [dict(row) for row in self.conn.raw.execute('SELECT * FROM ' + table)] for table in (
            'station_monitor_batch', 'station_monitor_round', 'station_monitor_task',
            'station_monitor_dispatch_turn', 'site_exploration_charging_station_dynamic_history')}

    def test_restart_refunds_only_selected_active_leases_and_preserves_identity_history(self):
        selected = [self.seed('leased', status=1), self.seed('running', status=2)]
        for name, status, owner in (('other', 2, 'other-device'), ('pending', 0, self.owner),
                                    ('completed', 3, self.owner), ('failed', 4, self.owner)):
            self.seed(name, status=status, owner=owner)
        before, protected = self.rows(), self.protected_rows()
        counts = fleet_control.release_mysql_leases(self.conn, self.now, self.owner, refund_supplements=True)
        self.assertEqual({'station_monitor_task': 0, 'henan_heavy_truck_charging_station_task': 0,
                          'station_monitor_supplement_task': 2}, counts)
        for task_id, row in self.rows().items():
            if task_id not in selected:
                self.assertEqual(before[task_id], row)
                continue
            for field, value in {'status': 0, 'attempt': 0, 'lease_device_id': '', 'lease_token': '',
                                 'lease_expires_at': 0, 'started_at': 0, 'finished_at': 0,
                                 'available_at': self.stamp, 'result_summary': '{}', 'updated_at': self.stamp,
                                 'last_error': 'DEVICE_RESTART_RELEASED'}.items():
                self.assertEqual(value, row[field], (task_id, field))
            for field in ('id', 'local_task_id', 'origin_task_id', 'origin_batch_id', 'origin_round_id',
                          'target_scope_key', 'reason', 'max_attempts', 'deadline_at', 'progress', 'created_at'):
                self.assertEqual(before[task_id][field], row[field], (task_id, field))
        self.assertEqual(protected, self.protected_rows())

    def test_repeat_restart_release_is_idempotent_and_attempt_never_negative(self):
        self.seed('normal')
        self.seed('zero-attempt', status=1, attempt=0)
        first = fleet_control.release_mysql_leases(self.conn, self.now, self.owner, refund_supplements=True)
        self.assertEqual(2, first['station_monitor_supplement_task'])
        before = self.rows()
        repeated = fleet_control.release_mysql_leases(self.conn, '2026-12-14 04:01:00', self.owner, refund_supplements=True)
        self.assertEqual(0, repeated['station_monitor_supplement_task'])
        self.assertEqual(before, self.rows())
        self.assertTrue(all(row['attempt'] == 0 for row in before.values()))

    def test_released_post_tencent_fallback_can_be_claimed_again_once(self):
        expected = {scope: self.seed(scope, target=scope) for scope in ('AMAP_MIN240_647',)}
        self.conn.raw.execute("UPDATE station_monitor_supplement_task SET reason='TX_GAP_2'")
        self.conn.commit()
        protected = self.protected_rows()
        fleet_control.release_mysql_leases(self.conn, self.now, self.owner, refund_supplements=True)
        for scope, task_id in expected.items():
            with self.subTest(scope=scope), self.conn.cursor() as cursor:
                claimed = supplements.claim(cursor, {'id': self.owner}, scope, self.now, 'new-' + scope)
                self.assertEqual(task_id, claimed['local_task_id'])
                self.assertEqual(('LEASED', 1, 1), tuple(claimed[key] for key in ('status', 'attempt', 'max_attempts')))
                self.assertEqual('new-' + scope, claimed['lease_token'])
                self.assertIsNone(supplements.claim(cursor, {'id': 'other-device'}, scope, self.now, 'must-not-claim'))
        self.conn.commit()
        self.assertEqual(protected, self.protected_rows())

    def test_stop_keeps_single_attempt_supplements_terminal_and_device_filtered(self):
        selected = self.seed('selected')
        other = self.seed('other', owner='other-device')
        terminal = self.seed('terminal', status=3)
        before = self.rows()
        counts = fleet_control.release_mysql_leases(self.conn, self.now, self.owner)
        self.assertEqual(1, counts['station_monitor_supplement_task'])
        after = self.rows()
        self.assertEqual((4, 1, 'FLEET_STOP_RELEASED'), tuple(after[selected][key] for key in ('status', 'attempt', 'last_error')))
        for task_id in (other, terminal):
            self.assertEqual(before[task_id], after[task_id])

    def test_global_stop_still_terminates_both_devices_without_refund(self):
        self.seed('selected', status=1)
        self.seed('other', owner='other-device')
        counts = fleet_control.release_mysql_leases(self.conn, self.now)
        self.assertEqual(2, counts['station_monitor_supplement_task'])
        self.assertTrue(all((row['status'], row['attempt']) == (4, 1) for row in self.rows().values()))

    def test_supplement_refund_cannot_be_requested_without_a_selected_device(self):
        conn = MagicMock()
        with self.assertRaisesRegex(ValueError, 'SUPPLEMENT_REFUND_REQUIRES_DEVICE'):
            fleet_control.release_mysql_leases(conn, self.now, refund_supplements=True)
        conn.cursor.assert_not_called()
        conn.commit.assert_not_called()


if __name__ == '__main__':
    unittest.main()
