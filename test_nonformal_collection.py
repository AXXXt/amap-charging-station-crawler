"""Offline coverage of the independent, one-pass nonformal collection workflow."""
import copy
import json
import sqlite3
import unittest
from unittest.mock import patch, MagicMock

from fastapi import FastAPI
from fastapi.testclient import TestClient

import api_server as api
import nonformal_collection as nf
import monitor_scheduler as scheduler
import cross_platform_monitor as extra
import test_cross_platform_monitor as harness
import test_mobile_dispatch as dispatch_harness
from site_exploration_bridge import SiteExplorationBridge

_REAL_ENSURE_ACTIVE_BATCH = scheduler._ensure_active_batch


def proof(**updates):
    value = dict(pileDetailsRequired=True, pileDetailsEntered=True, pileDetailsComplete=True,
                 pileDetailsExpectedTotal=2, priceScheduleMode="COLLECTED",
                 fastPrices=[dict(time="00:00-24:00", totalPrice="0.8")])
    value.update(updates)
    return value


def piles():
    return [dict(deviceId="P1", status="空闲", chargingType="快充", ratedPower="180kW"),
            dict(deviceId="P2", status="充电中", chargingType="快充", ratedPower="180kW")]


class SnapshotTests(unittest.TestCase):
    def test_fresh_complete_timed_tariff_is_valid(self):
        self.assertTrue(nf.valid_snapshot(dict(price_json=json.dumps(proof()), pile_json=json.dumps(piles()))))

    def test_summary_partial_unknown_cached_and_wrong_count_never_complete(self):
        for changed, rows in [
            (dict(pileDetailsEntered=False), piles()),
            (dict(pileDetailsComplete=False), piles()),
            (dict(pileDetailsExpectedTotal=3), piles()),
            (dict(pileDetailsExpectedTotal=0), piles()),
            (dict(priceScheduleMode="REUSED"), piles()),
            (dict(fastPrices=[]), piles()),
            ({}, [piles()[0]]),
            ({}, [piles()[0], dict(piles()[1], status="未知")]),
            ({}, [piles()[0], piles()[0]]),
            ({}, [dict(piles()[0], deviceId=""), piles()[1]]),
        ]:
            with self.subTest(changed=changed, rows=rows):
                self.assertFalse(nf.valid_snapshot(dict(price_json=proof(**changed), pile_json=rows)))

    def test_roster_identity_and_reviewed_aliases_are_excluded_without_name_guessing(self):
        rows = [dict(source_key=key, source_station_id=poi, matched_station_name=name, id=i)
                for i, (key, poi, name) in enumerate([
                    ("formal", "F", "正式"), ("alias", "A", "正式别名"),
                    ("same-id", "F", "同ID"), ("new", "N", "正式"),
                    ("new-duplicate", "N", "新名称"), ("test", "T", "测试站点"),
                    ("nearby", "Z", "正式充电站"),
                ])]
        aliases = [dict(source_key="alias", canonical_source_key="formal", status=1)]
        selected = nf.select_candidates(rows, aliases, [dict(source_key="formal", source_station_id="F")])
        self.assertEqual({"N", "Z"}, {row["source_station_id"] for row in selected})
        self.assertEqual(2, len(selected))

    def test_nonformal_never_receives_daily_tariff_cache(self):
        import api_server
        for mode, target in nf.MODES.items():
            payload = dict(id="strict-task", requirePileDetails=True, crossPlatform=dict(targetScopeKey=target))
            with patch.object(scheduler, "claim", return_value=(payload, "CLAIMED")), \
                 patch.object(api_server, "_with_daily_tariff") as cache, \
                 patch.object(api_server, "_update_monitor_device_task"):
                result = api_server._mobile_claim_allowed(api_server.MobileClaimRequest(mode=mode, deviceCode="test"), dict(id="device"))
            self.assertIs(result["task"], payload)
            cache.assert_not_called()


class CapabilityTests(unittest.TestCase):
    def test_real_sqlite_row_capability(self):
        with sqlite3.connect(':memory:') as conn:
            conn.row_factory = sqlite3.Row
            row = conn.execute('SELECT ? AS capabilities', (json.dumps({nf.CAPABILITY: 1}),)).fetchone()
            self.assertIsInstance(row, sqlite3.Row)
            self.assertTrue(nf.capable(row))
            self.assertFalse(nf.capable(conn.execute("SELECT '{}' AS capabilities").fetchone()))

    def test_dictionary_and_json_capabilities_preserved(self):
        for capabilities in ({nf.CAPABILITY: 1}, json.dumps({nf.CAPABILITY: 1})):
            self.assertTrue(nf.capable({'capabilities': capabilities}))
        for capabilities in (None, '{}', 'invalid-json', '[]', {nf.CAPABILITY: 0}, {nf.CAPABILITY: '1'}):
            with self.subTest(capabilities=capabilities):
                self.assertFalse(nf.capable({'capabilities': capabilities}))
        self.assertFalse(nf.capable({}))


class UniformSnapshotTests(unittest.TestCase):
    def snapshot(self, **updates):
        # Real uniform-price uploads have a title/current price, without timed rows.
        price = proof(fastPrices=[], priceTrendTitle='全时段统一电价', currentPrice='0.80')
        price.update(updates)
        return dict(price_json=price, pile_json=piles())

    def test_actual_uniform_title_and_fresh_complete_piles(self):
        for title in ('全时段统一电价', '全天统一价', '统一电价', '电价一致'):
            with self.subTest(title=title):
                self.assertTrue(nf.valid_snapshot(self.snapshot(priceTrendTitle=title)))

    def test_explicit_confirmation_and_valid_current_price(self):
        for value in ('0', 0, '0.8', '￥0.80/度', '¥ 0.80元/kWh'):
            with self.subTest(value=value):
                self.assertTrue(nf.valid_snapshot(self.snapshot(priceTrendTitle='', uniformPriceConfirmed=True,
                                                                currentPrice=value)))

    def test_arbitrary_current_price_without_confirmation_is_rejected(self):
        for title in ('非统一电价', '当前时段', '分时电价', '统一电价待确认', ''):
            for flag in (None, False, 1, 'true'):
                with self.subTest(title=title, flag=flag):
                    self.assertFalse(nf.valid_snapshot(self.snapshot(priceTrendTitle=title,
                                                                     uniformPriceConfirmed=flag)))

    def test_missing_negative_and_nonfinite_prices_are_rejected(self):
        for value in (None, '', '-0.1', -1, 'NaN', float('nan'), 'Infinity', float('inf'),
                      '-Infinity', 'unknown', True):
            with self.subTest(value=value):
                self.assertFalse(nf.valid_snapshot(self.snapshot(currentPrice=value)))

    def test_reused_tariff_cannot_become_current_success(self):
        for periods in ([], [dict(time='00:00-24:00', totalPrice='0.8')]):
            data = self.snapshot(priceScheduleMode='REUSED')
            data['price_json']['fastPrices'] = periods
            self.assertFalse(nf.valid_snapshot(data))

    def test_uniform_tariff_still_requires_full_pile_evidence(self):
        for changes in (dict(pileDetailsEntered=False), dict(pileDetailsComplete=False),
                        dict(pileDetailsExpectedTotal=0), dict(pileDetailsExpectedTotal=3)):
            with self.subTest(changes=changes):
                self.assertFalse(nf.valid_snapshot(self.snapshot(**changes)))
        for mutation in ('partial', 'duplicate', 'empty_id', 'unknown'):
            data = self.snapshot()
            if mutation == 'partial':
                data['pile_json'].pop()
            elif mutation == 'duplicate':
                data['pile_json'][1] = dict(data['pile_json'][0])
            elif mutation == 'empty_id':
                data['pile_json'][1]['deviceId'] = ''
            else:
                data['pile_json'][1]['status'] = '未知'
            with self.subTest(mutation=mutation):
                self.assertFalse(nf.valid_snapshot(data))

    def test_existing_timed_tariff_acceptance_preserved(self):
        data = self.snapshot(priceTrendTitle='', currentPrice='')
        data['price_json']['fastPrices'] = [dict(time='00:00-24:00', totalPrice='0.8')]
        self.assertTrue(nf.valid_snapshot(data))
        data['price_json']['fastPrices'][0]['time'] = '当前时段'
        self.assertFalse(nf.valid_snapshot(data))

    def test_raw_snapshot_json_decoding_preserved(self):
        data = self.snapshot()
        self.assertTrue(nf.valid_snapshot({key: json.dumps(value, ensure_ascii=False) for key, value in data.items()}))
        self.assertFalse(nf.valid_snapshot(dict(price_json='bad-json', pile_json='[]')))


class NonformalHttpTests(unittest.TestCase):
    setUp = dispatch_harness.MobileDispatchTests.setUp
    tearDown = dispatch_harness.MobileDispatchTests.tearDown

    def client(self):
        app = FastAPI()
        app.router.routes.extend(route for route in api.app.routes if
                                getattr(route, 'path', '').startswith('/api/v1/nonformal-collection/') or
                                getattr(route, 'path', '') == '/api/v1/device-tasks/claim')
        return TestClient(app)

    def headers(self, capable=True):
        response = api.mobile_register(api.MobileRegisterRequest(
            activationCode='activate', deviceCode='new-device' if capable else 'old-device',
            capabilities={nf.CAPABILITY: 1} if capable else {}))
        headers = {'Authorization': 'Bearer ' + response['deviceToken']}
        device = api._require_mobile_device(headers['Authorization'])
        self.assertIsInstance(device, sqlite3.Row)
        return headers

    def test_start_authenticates_sqlite_device_and_rejects_old_app(self):
        expected = dict(batchId=20, status='ACTIVE', stationCount=2)
        with self.client() as client, patch.object(scheduler, 'prepare_nonformal_batch', return_value=expected) as prepare:
            endpoint = '/api/v1/nonformal-collection/start'
            self.assertEqual(401, client.post(endpoint).status_code)
            prepare.assert_not_called()
            old = client.post(endpoint, headers=self.headers(capable=False))
            self.assertEqual((409, 'NONFORMAL_APP_UPDATE_REQUIRED'), (old.status_code, old.json()['detail']))
            prepare.assert_not_called()
            response = client.post(endpoint, headers=self.headers())
            self.assertEqual(200, response.status_code)
            self.assertEqual(expected, response.json())
            prepare.assert_called_once_with(api.DB_CONFIG)

    def test_status_authenticates_sqlite_device_and_rejects_old_app(self):
        expected = dict(status='NOT_STARTED', stationCount=0)
        with self.client() as client, patch.object(scheduler, 'init_tables') as init, \
             patch.object(scheduler, 'nonformal_status', return_value=expected) as status:
            endpoint = '/api/v1/nonformal-collection/status'
            self.assertEqual(401, client.get(endpoint).status_code)
            old = client.get(endpoint, headers=self.headers(capable=False))
            self.assertEqual((409, 'NONFORMAL_APP_UPDATE_REQUIRED'), (old.status_code, old.json()['detail']))
            init.assert_not_called()
            status.assert_not_called()
            response = client.get(endpoint, headers=self.headers())
            self.assertEqual(200, response.status_code)
            self.assertEqual(expected, response.json())
            init.assert_called_once_with(api.DB_CONFIG)
            status.assert_called_once_with(api.DB_CONFIG)

    def test_both_claim_modes_pass_sqlite_row_through_scheduler_capability_check(self):
        headers = self.headers()
        with self.client() as client, patch.object(scheduler, 'init_tables'), \
             patch.object(scheduler, '_reap_expired'), patch.object(scheduler, '_conn'), \
             patch.object(extra, 'claim', return_value=None), \
             patch.object(scheduler, '_ensure_active_batch', return_value=20), \
             patch.object(scheduler, '_start_next_round', return_value=None), \
             patch.object(scheduler, 'nonformal_status', return_value={'status': 'NOT_STARTED'}):
            for mode, reason in [('MONITOR_BAIDU_NONFORMAL', 'NONFORMAL_BAIDU_COMPLETED'),
                                 ('MONITOR_AMAP_NONFORMAL', 'NONFORMAL_WAITING_FOR_BAIDU')]:
                with self.subTest(mode=mode):
                    response = client.post('/api/v1/device-tasks/claim', headers=headers,
                                           json={'deviceCode': 'new-device', 'mode': mode})
                    self.assertEqual(200, response.status_code)
                    self.assertEqual({'task': None, 'reason': reason}, response.json())


class PileReplacementTests(unittest.TestCase):
    def merge(self, previous, incoming):
        bridge = SiteExplorationBridge({}, enabled=True)
        conn = MagicMock()
        conn.cursor.return_value.__enter__.return_value.fetchone.return_value = dict(result_payload=json.dumps(previous))
        return bridge._merge_latest_result_payload(conn, "source", incoming)

    def test_complete_new_list_replaces_removed_ids_and_changed_quantity(self):
        old = dict(chargingPiles=[dict(deviceId="OLD", status="空闲")], chargingPileTotal=1, chargingPileCount=1)
        new = dict(proof(), chargingPiles=piles())
        merged = self.merge(old, new)
        self.assertEqual(piles(), merged["chargingPiles"])
        self.assertEqual(2, merged["chargingPileTotal"])
        self.assertEqual(2, merged["chargingPileCount"])

    def test_complete_list_fills_missing_history(self):
        self.assertEqual(piles(), self.merge({}, dict(proof(), chargingPiles=piles()))["chargingPiles"])

    def test_identical_list_keeps_historical_order(self):
        old = dict(chargingPiles=piles(), chargingPileTotal=2)
        self.assertEqual(piles(), self.merge(old, dict(proof(), chargingPiles=list(reversed(piles()))))["chargingPiles"])

    def test_incomplete_loading_or_unknown_status_preserves_history(self):
        old = dict(chargingPiles=piles(), chargingPileTotal=2, chargingPileCount=2)
        for rows, changes in [([], {}), ([piles()[0]], {}), (piles(), dict(pileDetailsEntered=False)),
                              ([piles()[0], dict(piles()[1], status="未知")], {})]:
            result = self.merge(old, dict(proof(**changes), chargingPiles=rows, fastTotal="1"))
            self.assertEqual(piles(), result["chargingPiles"])
            self.assertEqual(2, result["chargingPileTotal"])
            self.assertEqual(2, result["chargingPileCount"])


class NonformalSchedulerTests(unittest.TestCase):
    # Reuse only the offline harness, not the formal-mode test cases.
    setUp = harness.CrossPlatformTests.setUp
    sql = harness.CrossPlatformTests.sql
    task = harness.CrossPlatformTests.task
    tick = harness.CrossPlatformTests.tick
    complete = harness.CrossPlatformTests.complete

    def seed(self):
        harness.CrossPlatformTests.seed(self)
        self.sql("INSERT INTO station_monitor_batch(id,status,scope_key,current_round,target_rounds,station_count) VALUES(20,'ACTIVE',?,1,1,1)", (nf.BAIDU_SCOPE,))
        self.sql("INSERT INTO station_monitor_round(id,batch_id,round_no,status,started_at) VALUES(200,20,1,'RUNNING',?)", (self.now,))
        self.sql("INSERT INTO station_monitor_task(local_task_id,batch_id,round_id,round_no,source_key,amap_poi_id,station_name,station_address,city,district,sequence_no,status,attempt,max_attempts,lease_device_id,lease_token,lease_expires_at,available_at) VALUES('task-20',20,200,1,'source-20','poi-20','名单外站','地址','郑州','中原',1,'RUNNING',1,1,'source-device','lease','2099-01-01 00:00:00',?)", (self.now,))

    def write_snapshot(self, task="task-20", valid=True):
        value = proof() if valid else proof(pileDetailsEntered=False)
        self.sql("INSERT INTO site_exploration_charging_station_dynamic_history(task_id,source_key,price_json,pile_json) VALUES(?,'source-20',?,?)", (task, json.dumps(value), json.dumps(piles())))

    def device(self):
        return dict(id="target-device", capabilities={nf.CAPABILITY: 1})

    def test_complete_primary_closes_batch_without_supplement(self):
        self.write_snapshot()
        self.complete(20)
        self.assertEqual([], self.sql("SELECT * FROM station_monitor_supplement_task"))
        status = scheduler.nonformal_status({})
        self.assertEqual("COMPLETED", status["status"])
        self.assertEqual(0, status["primaryRemaining"])

    def test_incomplete_primary_transfers_once_only_to_special_amap_lane(self):
        self.write_snapshot(valid=False)
        self.complete(20)
        row = self.sql("SELECT * FROM station_monitor_supplement_task")[0]
        self.assertEqual(nf.AMAP_SCOPE, row["target_scope_key"])
        self.assertNotEqual("PENDING", self.task(20)["status"])
        self.sql("UPDATE station_monitor_task SET status='PENDING',attempt=0 WHERE local_task_id='task-11'")
        formal, _ = scheduler.claim({}, dict(id="formal-device"), "AMAP_MIN240_647")
        self.assertIsNone(formal)  # fixed AMap only claims post-Tencent gaps
        special, reason = scheduler.claim({}, self.device(), nf.AMAP_SCOPE)
        self.assertEqual("CROSS_PLATFORM_CLAIMED", reason)
        self.assertTrue(special["requirePileDetails"])
        self.assertTrue(special["sourcePayload"]["requirePileDetails"])
        self.assertEqual(1, special["maxAttempts"])
        scheduler.fail({}, special["id"], "target-device", special["leaseToken"], "NO_MATCH", "未找到", True)
        self.assertEqual(1, len(self.sql("SELECT * FROM station_monitor_supplement_task")))
        self.assertEqual("COMPLETED", scheduler.nonformal_status({})["status"])

    def test_any_primary_program_error_transfers_without_second_attempt(self):
        scheduler.fail({}, "task-20", "source-device", "lease", "COLLECTION_FAILED", "打开搜索失败", True)
        self.assertEqual("FAILED", self.task(20)["status"])
        self.assertEqual(nf.AMAP_SCOPE, self.sql("SELECT * FROM station_monitor_supplement_task")[0]["target_scope_key"])

    def test_expired_primary_creates_only_one_supplement(self):
        self.sql("UPDATE station_monitor_task SET lease_expires_at='2000-01-01 00:00:00' WHERE local_task_id='task-20'")
        scheduler._reap_expired({})
        scheduler._reap_expired({})
        self.assertEqual("FAILED", self.task(20)["status"])
        self.assertEqual(1, len(self.sql("SELECT * FROM station_monitor_supplement_task")))

    def test_valid_upload_before_phone_disconnect_needs_no_transfer(self):
        self.write_snapshot()
        self.sql("UPDATE station_monitor_task SET lease_expires_at='2000-01-01 00:00:00' WHERE local_task_id='task-20'")
        scheduler._reap_expired({})
        self.assertEqual("COMPLETED", self.task(20)["status"])
        self.assertEqual([], self.sql("SELECT * FROM station_monitor_supplement_task"))

    def test_waiting_amap_does_not_claim_formal_tasks(self):
        task, reason = scheduler.claim({}, self.device(), nf.AMAP_SCOPE)
        self.assertIsNone(task)
        self.assertEqual("NONFORMAL_WAITING_FOR_BAIDU", reason)

    def test_old_app_cannot_claim_special_tasks(self):
        task, reason = scheduler.claim({}, dict(id="old-device"), nf.BAIDU_SCOPE)
        self.assertIsNone(task)
        self.assertEqual("NONFORMAL_APP_UPDATE_REQUIRED", reason)

    def test_another_tasks_good_history_does_not_make_this_attempt_successful(self):
        self.write_snapshot(task="other-task")
        self.complete(20)
        self.assertEqual(1, len(self.sql("SELECT * FROM station_monitor_supplement_task")))


class PreparationTests(unittest.TestCase):
    setUp = harness.CrossPlatformTests.setUp
    seed = harness.CrossPlatformTests.seed
    sql = harness.CrossPlatformTests.sql

    def test_preparation_is_idempotent_and_never_restarts_a_completed_batch(self):
        def offline_conn(config):
            conn = harness.Connection(self.path)
            conn.raw.create_function("GET_LOCK", 2, lambda name, wait: 1)
            conn.raw.create_function("RELEASE_LOCK", 1, lambda name: 1)
            return conn

        candidates = [dict(source_key=f"extra-{index}", source_station_id=f"extra-poi-{index}",
                           matched_station_name=f"名单外站{index}") for index in (1, 2)]
        with patch.object(scheduler, "_conn", offline_conn), \
             patch.object(scheduler, "_ensure_active_batch", _REAL_ENSURE_ACTIVE_BATCH), \
             patch.object(nf, "candidate_rows", return_value=candidates) as selector:
            first = scheduler.prepare_nonformal_batch({})
            second = scheduler.prepare_nonformal_batch({})
            self.assertEqual(first["batchId"], second["batchId"])
            self.assertEqual(2, first["stationCount"])
            self.assertEqual(2, second["primaryRemaining"])
            batch_id = first["batchId"]
            batch = self.sql("SELECT * FROM station_monitor_batch WHERE id=?", (batch_id,))[0]
            self.assertEqual((1, 0, "DETAIL"), (batch["target_rounds"], batch["target_interval_minutes"], batch["collection_mode"]))
            tasks = self.sql("SELECT max_attempts FROM station_monitor_task WHERE batch_id=?", (batch_id,))
            self.assertEqual([1, 1], [row["max_attempts"] for row in tasks])
            self.sql("UPDATE station_monitor_task SET status='COMPLETED' WHERE batch_id=?", (batch_id,))
            self.assertEqual("COMPLETED", scheduler.nonformal_status({})["status"])
            finished = scheduler.prepare_nonformal_batch({})
            self.assertEqual((batch_id, "COMPLETED"), (finished["batchId"], finished["status"]))
            selector.assert_called_once()
        self.assertEqual(1, len(self.sql("SELECT id FROM station_monitor_batch WHERE scope_key=?", (nf.BAIDU_SCOPE,))))
        self.assertEqual(1, len(self.sql("SELECT id FROM station_monitor_round WHERE batch_id=?", (batch_id,))))
        self.assertEqual(2, len(self.sql("SELECT id FROM station_monitor_task WHERE batch_id=?", (batch_id,))))
        self.assertEqual(2, len(self.sql("SELECT id FROM station_monitor_task WHERE batch_id IN (10,11) AND status='RUNNING'")))


if __name__ == "__main__":
    unittest.main()
