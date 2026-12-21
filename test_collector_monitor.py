"""Offline checks for the dashboard, using the real HTTP routes and a temporary device DB."""
import os
from datetime import datetime
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import MagicMock, patch
from uuid import uuid4

from fastapi import FastAPI
from fastapi.testclient import TestClient
import pymysql

import api_server
import collector_monitor as monitor
import fleet_control
import preview_collector_monitor


MONITOR = "/api/v1/collector-monitor"
VIEW_KEY = {"X-Collector-Monitor-Key": "isolated-test-key"}
BAIDU, AMAP = tuple(monitor.SCOPES)


def receipt(source, collector_scope, received_at, device_id="test-device", supplement_batch=None):
    return dict(source_key=source, collector_scope=collector_scope, received_at=received_at,
                device_id=device_id, supplement_batch=supplement_batch)


def membership():
    return [dict(batch_id=batch, scope_key=scope, source_key=source)
            for batch, scope, source in [(10, BAIDU, "B1"), (10, BAIDU, "B2"), (11, AMAP, "A1")]]


class CollectorIngestionTests(unittest.TestCase):
    def test_windows_and_coverage_use_distinct_scopes(self):
        cutoff = 1_800_000_000
        rows = [receipt("B1", BAIDU, cutoff - 1800), receipt("B1", BAIDU, cutoff - 1801),
                receipt("B1", AMAP, cutoff - 600, supplement_batch=10),
                receipt("A1", None, cutoff - 42), receipt("outside", AMAP, cutoff - 30),
                receipt("B2", BAIDU, cutoff)]
        stats = monitor.summarize_ingestion(cutoff, membership(), rows, rows[:-1], True)
        self.assertEqual({"snapshots": 2, "stations": 1}, stats["speed"]["total"]["windows"]["30"])
        self.assertEqual({"snapshots": 1, "stations": 1}, stats["speed"]["total"]["windows"]["10"])
        self.assertEqual(1, stats["speed"]["platforms"]["BAIDU"]["windows"]["30"]["snapshots"])
        self.assertEqual(1, stats["speed"]["platforms"]["AMAP"]["windows"]["30"]["snapshots"])
        self.assertEqual(1, stats["speed"]["unclassified"]["windows"]["30"]["snapshots"])
        self.assertEqual(1, stats["supplement"]["BAIDU"]["today"]["snapshots"])
        self.assertEqual(1, stats["outside"]["windows"]["30"]["snapshots"])
        self.assertEqual({"snapshots": 4, "stations": 2, "stationsInScope": 3, "outstanding": 1}, stats["total"]["today"])

    def test_tencent_covers_owned_station_without_inflating_primary_speeds(self):
        cutoff = monitor.midnight(1_800_000_000) + 3600
        rows = [receipt("B1", None, cutoff - 30, "tx-" + "1" * 32)]
        stats = monitor.summarize_ingestion(cutoff, membership(), rows, rows, True)
        self.assertEqual(1, stats["platforms"]["BAIDU"]["today"]["stations"])
        for key in ("total", "unclassified"):
            self.assertEqual(0, stats["speed"][key]["windows"]["30"]["snapshots"])
        self.assertEqual({}, stats["devices"])

    def test_round_coverage_keeps_prior_day_receipts_and_excludes_supplements(self):
        cutoff = monitor.midnight(1_800_000_000) + 3600
        started = cutoff - 7200
        members = [{**row, "round_id": row["batch_id"], "round_started_at": started,
                    "round_snapshots": 2 if row["source_key"] == "B1" else 0}
                   for row in membership()]
        today = [receipt("B2", AMAP, cutoff - 10, supplement_batch=10)]
        stats = monitor.summarize_ingestion(cutoff, members, today, today, True)
        baidu = stats["roundCoverage"]["platforms"]["BAIDU"]
        self.assertEqual({"startedAt": started, "snapshots": 2, "stations": 1,
                          "stationsInScope": 2, "outstanding": 1}, baidu)
        self.assertEqual(1, stats["total"]["today"]["snapshots"])
        self.assertEqual(1, stats["supplement"]["BAIDU"]["today"]["stations"])
        self.assertEqual(0, stats["roundCoverage"]["platforms"]["AMAP"]["stations"])

        for member in members:
            if member["scope_key"] == BAIDU:
                member.update(round_id=14, round_started_at=cutoff, round_snapshots=0)
        rolled = monitor.summarize_ingestion(cutoff, members, today, today, True)
        self.assertEqual({"snapshots": 0, "stations": 0, "stationsInScope": 3, "outstanding": 3},
                         rolled["roundCoverage"]["total"])
        self.assertEqual(1, rolled["total"]["today"]["stations"])

    def test_hourly_window_matches_recent_trend_bins_across_midnight(self):
        cutoff = monitor.midnight(1_800_000_000) + 60
        rows = [receipt("B1", BAIDU, cutoff - 3601), receipt("B1", BAIDU, cutoff - 3600),
                receipt("B1", AMAP, cutoff - 2700), receipt("A1", AMAP, cutoff - 1),
                receipt("A1", None, cutoff - 2), receipt("outside", BAIDU, cutoff - 3),
                receipt("B2", BAIDU, cutoff)]
        stats = monitor.summarize_ingestion(cutoff, membership(), rows, rows[:-1], True)
        self.assertEqual({"snapshots": 3, "stations": 2}, stats["speed"]["total"]["windows"]["60"])
        self.assertEqual(1, stats["speed"]["total"]["windows"]["30"]["snapshots"])
        bins = stats["trend"][-12:]
        self.assertEqual(cutoff, bins[-1]["endAt"])
        for platform in monitor.PLATFORMS:
            self.assertEqual(stats["speed"]["platforms"][platform]["windows"]["60"]["snapshots"],
                             sum(bin[platform] for bin in bins))

    def test_zero_receipts_and_unverified_membership(self):
        cutoff = 1_800_000_000
        historical = receipt("B2", BAIDU, cutoff - 900_000)
        zero = monitor.summarize_ingestion(cutoff, membership(), [], [historical], True)
        self.assertEqual(0, zero["speed"]["total"]["windows"]["30"]["snapshots"])
        self.assertEqual(3, zero["total"]["today"]["outstanding"])
        self.assertEqual({"snapshots": 0, "stations": 0, "stationsInScope": 3, "outstanding": 3},
                         zero["total"]["yesterday"])
        self.assertEqual(historical["received_at"], zero["speed"]["platforms"]["BAIDU"]["latestAt"])
        self.assertIsNone(zero["speed"]["platforms"]["AMAP"]["latestAt"])
        conflicting = [*membership(), dict(batch_id=12, scope_key=BAIDU, source_key="A1")]
        ambiguous = monitor.summarize_ingestion(cutoff, conflicting, [], [], False)
        self.assertIsNone(ambiguous["total"])
        self.assertIsNone(ambiguous["speed"])
        self.assertEqual(1, ambiguous["overlapStations"])
        self.assertEqual(3, ambiguous["unassignedStations"])

    def test_two_calendar_days_deduplicate_and_keep_cross_platform_ownership(self):
        cutoff = int(datetime.fromisoformat("2026-11-30T18:00:00+08:00").timestamp())
        today_start = monitor.midnight(cutoff)
        yesterday_start = today_start - monitor.DAY_SECONDS
        rows = [receipt("B2", BAIDU, yesterday_start - 1),
                receipt("B1", BAIDU, yesterday_start),
                receipt("B1", AMAP, yesterday_start + 120, supplement_batch=10),
                receipt("A1", AMAP, today_start - 1),
                receipt("B2", BAIDU, today_start),
                receipt("B1", AMAP, cutoff - 2, supplement_batch=10),
                receipt("B1", None, cutoff - 1),
                receipt("B2", BAIDU, cutoff),
                receipt("A1", AMAP, cutoff + 1),
                receipt("outside", BAIDU, cutoff - 1)]
        latest = [row for row in rows if row["received_at"] < cutoff]
        stats = monitor.summarize_ingestion(cutoff, membership(), rows, latest, True)
        self.assertEqual(today_start, stats["dayStart"])
        self.assertEqual(yesterday_start, stats["yesterdayStart"])
        self.assertEqual({"snapshots": 3, "stations": 2, "stationsInScope": 3, "outstanding": 1},
                         stats["total"]["today"])
        self.assertEqual({"snapshots": 3, "stations": 2, "stationsInScope": 3, "outstanding": 1},
                         stats["total"]["yesterday"])
        self.assertEqual(3, stats["platforms"]["BAIDU"]["today"]["snapshots"])
        self.assertEqual(0, stats["platforms"]["AMAP"]["today"]["snapshots"])
        self.assertEqual(2, stats["platforms"]["BAIDU"]["yesterday"]["snapshots"])
        self.assertEqual(1, stats["platforms"]["AMAP"]["yesterday"]["stations"])
        self.assertEqual(1, stats["speed"]["unclassified"]["today"]["snapshots"])
        for day in ("today", "yesterday"):
            for field, value in stats["total"][day].items():
                self.assertEqual(value, sum(stats["platforms"][p][day][field] for p in monitor.PLATFORMS))
        current_rows = [row for row in rows if row["received_at"] >= today_start]
        current = monitor.summarize_ingestion(cutoff, membership(), current_rows, latest, True)
        for field in ("speed", "trend"):
            self.assertEqual(current[field], stats[field])
        self.assertEqual(current["total"]["windows"], stats["total"]["windows"])

    def test_midnight_moves_receipts_to_yesterday_and_new_round_does_not_reset_them(self):
        cutoff = int(datetime.fromisoformat("2026-12-01T00:00:00+08:00").timestamp())
        rows = [receipt("B1", AMAP, cutoff - monitor.DAY_SECONDS, supplement_batch=10),
                receipt("A1", AMAP, cutoff - 1), receipt("B2", BAIDU, cutoff)]
        members = [{**row, "round_id": row["batch_id"], "round_started_at": cutoff,
                    "round_snapshots": 0} for row in membership()]
        stats = monitor.summarize_ingestion(cutoff, members, rows, rows[:-1], True)
        self.assertEqual(cutoff, stats["dayStart"])
        self.assertEqual({"snapshots": 0, "stations": 0, "stationsInScope": 3, "outstanding": 3},
                         stats["total"]["today"])
        self.assertEqual({"snapshots": 2, "stations": 2, "stationsInScope": 3, "outstanding": 1},
                         stats["total"]["yesterday"])
        self.assertEqual(0, stats["roundCoverage"]["total"]["snapshots"])
        self.assertEqual(1, stats["speed"]["total"]["windows"]["60"]["stations"])

    def test_ingestion_query_reads_both_calendar_days_and_closes_read_only_transaction(self):
        cutoff = int(datetime.fromisoformat("2026-11-30T18:00:00+08:00").timestamp())
        connection = MagicMock()
        cursor = connection.cursor.return_value.__enter__.return_value
        cursor.fetchone.side_effect = [{"cutoff": cutoff}, {"has_supplements": 1}, {"n": 50}, {"n": 65}]
        yesterday_row = receipt("B1", AMAP, monitor.midnight(cutoff) - monitor.DAY_SECONDS,
                                supplement_batch=10)
        cursor.fetchall.side_effect = [membership(), [yesterday_row], [yesterday_row], [], [], [], []]
        stats = monitor.read_ingestion(lambda: connection, "site_exploration_charging_station_dynamic_history")
        query, args = cursor.execute.call_args_list[4].args
        self.assertIn("h.received_at >= %s AND h.received_at < %s", query)
        self.assertEqual((*monitor.SCOPES, monitor.midnight(cutoff) - monitor.DAY_SECONDS, cutoff), args)
        self.assertEqual(1, stats["total"]["yesterday"]["snapshots"])
        self.assertEqual(0, stats["total"]["today"]["snapshots"])
        connection.rollback.assert_called_once()
        connection.close.assert_called_once()
        connection.commit.assert_not_called()

    def test_ingestion_cleanup_on_query_failure(self):
        connection = MagicMock()
        cursor = connection.cursor.return_value.__enter__.return_value
        cursor.execute.side_effect = [None, pymysql.OperationalError(2013, "simulated disconnect")]
        with self.assertRaises(pymysql.OperationalError):
            monitor.read_ingestion(lambda: connection, "site_exploration_charging_station_dynamic_history")
        self.assertEqual("START TRANSACTION READ ONLY", cursor.execute.call_args_list[0].args[0])
        connection.rollback.assert_called_once()
        connection.close.assert_called_once()


class CollectorDeviceViewTests(unittest.TestCase):
    def test_physical_phones_keep_app_metrics_and_registration_independent(self):
        cutoff = 1_800_000_000
        receipts = [receipt("B1", BAIDU, cutoff - 90, "baidu-1"),
                    receipt("B2", BAIDU, cutoff - 900, "baidu-1"),
                    receipt("B1", AMAP, cutoff - 80, "amap-1", supplement_batch=10),
                    receipt("A1", AMAP, cutoff - 70, "baidu-1"),
                    receipt("A1", BAIDU, cutoff - 2700, "unmapped", supplement_batch=11),
                    receipt("A1", AMAP, cutoff - 4000, "amap-2")]
        ingestion = monitor.summarize_ingestion(cutoff, membership(), receipts, receipts, True)
        operations = {"devices": [
            {"id": "baidu-1", "platform": "BAIDU", "name": "K60", "adbSerial": "phone-1"},
            {"id": "amap-1", "platform": "AMAP", "name": "K60", "deviceCode": "AMAP-01"},
            {"id": "amap-2", "platform": "AMAP", "name": "MI 8 Lite", "deviceCode": "AMAP-02"},
            {"id": "amap-3", "platform": "AMAP", "name": "MI 8 Lite", "adbSerial": "phone-3"},
            {"id": "diag", "platform": "AMAP", "deviceCode": "EV-DIAG"},
        ]}
        roster = monitor.MonitorDeviceRoster(phones=[
            monitor.MonitorPhone(id="phone-1", name="K60", clients={"BAIDU": ["baidu-1"], "AMAP": ["AMAP-01"]}),
            monitor.MonitorPhone(id="phone-2", name="MI 8 Lite", clients={"AMAP": ["AMAP-02"]}),
            monitor.MonitorPhone(id="phone-3", name="MI 8 Lite"),
        ], excluded=["EV-DIAG"])
        view = monitor.build_device_view(ingestion, operations, roster)
        self.assertEqual(["phone-1", "phone-2", "phone-3"], [p["id"] for p in view["phones"]])
        primary, older, zero = [p["apps"] for p in view["phones"]]
        self.assertEqual({"10": 1, "30": 2, "60": 2}, primary["BAIDU"]["snapshots"])
        self.assertEqual({"10": 2, "30": 2, "60": 2}, primary["AMAP"]["snapshots"])
        self.assertEqual(["amap-1"], primary["AMAP"]["registrationIds"])
        self.assertEqual(cutoff - 70, primary["AMAP"]["latestAt"])
        self.assertEqual(cutoff - 4000, older["AMAP"]["latestAt"])
        self.assertIsNone(older["BAIDU"]["snapshots"]["30"])
        self.assertEqual({"10": 0, "30": 0, "60": 0}, zero["AMAP"]["snapshots"])
        self.assertIsNone(zero["AMAP"]["latestAt"])
        self.assertEqual([["unmapped"]], [lane["clientIds"] for lane in view["unassigned"]])
        for platform in monitor.PLATFORMS:
            for window in map(str, monitor.WINDOWS):
                assigned = [phone["apps"][platform] for phone in view["phones"]]
                pending = [lane for lane in view["unassigned"] if lane["platform"] == platform]
                self.assertEqual(ingestion["speed"]["platforms"][platform]["windows"][window]["snapshots"],
                                 sum(lane["snapshots"][window] or 0 for lane in assigned + pending))

    def test_conflicting_identity_and_unavailable_ingestion_are_not_guessed(self):
        roster = monitor.MonitorDeviceRoster(phones=[
            monitor.MonitorPhone(id="phone-1", name="K60", clients={"BAIDU": ["baidu-1"]}),
        ])
        operations = {"devices": [{"id": "baidu-1", "platform": "BAIDU", "adbSerial": "phone-2"}]}
        view = monitor.build_device_view(None, operations, roster)
        self.assertEqual(["phone-1"], [p["id"] for p in view["phones"]])
        self.assertEqual([], view["phones"][0]["apps"]["BAIDU"]["registrationIds"])
        self.assertEqual(["baidu-1"], view["unassigned"][0]["registrationIds"])
        self.assertEqual({"10": None, "30": None, "60": None}, view["unassigned"][0]["snapshots"])

        cutoff = 1_800_000_000
        received = [receipt("B1", BAIDU, cutoff - 90, "baidu-1")]
        ingestion = monitor.summarize_ingestion(cutoff, membership(), received, received, True)
        with tempfile.TemporaryDirectory() as path:
            db = Path(path) / "mobile.db"
            roster_path = db.with_name("collector-monitor-devices.json")
            roster_path.write_text(roster.model_dump_json(), encoding="utf-8")
            without_ops = monitor.read_device_view(ingestion, None, db)["phones"][0]["apps"]["BAIDU"]
            self.assertEqual([], without_ops["registrationIds"])
            self.assertEqual(1, without_ops["snapshots"]["30"])
            roster_path.write_text("{", encoding="utf-8")
            invalid = monitor.read_device_view(ingestion, None, db)
            self.assertTrue(invalid["inventoryError"])
            self.assertEqual(1, invalid["unassigned"][0]["snapshots"]["30"])


class CollectorMonitorHttpTests(unittest.TestCase):
    def setUp(self):
        temp = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(patch.object(api_server, "MOBILE_DB_PATH", str(Path(temp) / "mobile.db")))
        self.enterContext(patch.object(api_server, "MOBILE_ACTIVATION_CODE", "isolated-test-device"))
        self.enterContext(patch.dict(os.environ, {"COLLECTOR_MONITOR_KEY": VIEW_KEY["X-Collector-Monitor-Key"]}))
        self.enterContext(patch.object(api_server, "_mysql_configured", return_value=False))
        self.enterContext(patch.object(api_server, "_monitor_ingestion", return_value={"cutoff": 1_800_000_000}))
        api_server.init_mobile_db()
        # Reuse the exact application routes without the production startup hook.
        app = FastAPI()
        app.router.routes.extend(route for route in api_server.app.routes
                                 if getattr(route, "path", "").startswith(("/station-dashboard", "/collector-monitor", MONITOR))
                                 or getattr(route, "path", "") == "/api/v1/devices/me/stopped")
        self.client = self.enterContext(TestClient(app))

    def register(self, platform):
        code = "BD-test" if platform == "BAIDU" else "AM-test"
        package = "com.baidu.BaiduMap" if platform == "BAIDU" else "com.autonavi.minimap"
        return api_server.mobile_register(api_server.MobileRegisterRequest(
            activationCode="isolated-test-device", deviceCode=code, name=code, appVersion="test",
            capabilities={"targetPackage": package, "fleetStopSupported": True,
                          "deepSeekRecoveryTelemetry": platform == "BAIDU"},
        ))

    def operations(self, **params):
        return self.client.get(MONITOR, headers=VIEW_KEY, params=params).json()["operations"]

    def test_old_and_new_entry_and_operator_auth(self):
        old, alias = (self.client.get(path) for path in ("/station-dashboard", "/collector-monitor"))
        self.assertEqual(200, old.status_code)
        self.assertEqual(old.text, alias.text)
        self.assertIn("/station-dashboard/monitor.js", old.text)
        self.assertIn("frame-ancestors 'none'", old.headers["Content-Security-Policy"])
        for asset in ("monitor.js", "monitor.css", "public-sans.woff2"):
            self.assertEqual(200, self.client.get(f"/station-dashboard/{asset}").status_code)
        self.assertEqual(404, self.client.get("/station-dashboard/api_server.py").status_code)
        self.assertEqual(401, self.client.get(MONITOR).status_code)
        self.assertEqual(401, self.client.post(MONITOR + "/stop-all", json={"requestId": "denied"}).status_code)
        with patch.dict(os.environ, {"COLLECTOR_MONITOR_KEY": ""}):
            self.assertEqual(503, self.client.get(MONITOR, headers=VIEW_KEY).status_code)
        response = self.client.get(MONITOR, headers=VIEW_KEY)
        self.assertEqual("no-store", response.headers["Cache-Control"])
        self.assertEqual(0, response.json()["operations"]["fleet"]["generation"])
        self.assertEqual({"phones": [], "unassigned": []}, response.json()["deviceView"])

    def test_preview_switch_keeps_demo_and_never_registers_stop(self):
        with TestClient(preview_collector_monitor.app, base_url="http://127.0.0.1") as client:
            home = client.get("/?demo=1", follow_redirects=False)
            self.assertEqual("/station-dashboard?preview=1&demo=1", home.headers["Location"])
            self.assertEqual(200, client.get(home.headers["Location"]).status_code)
            self.assertEqual(404, client.post(MONITOR + "/stop-all", json={"requestId": "never"}).status_code)

    def test_recovery_requires_device_token_deduplicates_and_paginates(self):
        auth = {"Authorization": "Bearer " + self.register("BAIDU")["deviceToken"]}
        amap = {"Authorization": "Bearer " + self.register("AMAP")["deviceToken"]}
        endpoint = MONITOR + "/recovery-events"
        event = {"invocationId": str(uuid4()), "stage": "SEARCH_INPUT", "cause": "STAGE_TIMEOUT", "outcome": "REQUESTED"}
        self.assertEqual(401, self.client.post(endpoint, json=event, headers=VIEW_KEY).status_code)
        self.assertEqual(403, self.client.post(endpoint, json=event, headers=amap).status_code)
        self.assertEqual(422, self.client.post(endpoint, json={**event, "stage": "unstructured"}, headers=auth).status_code)
        finish = {**event, "outcome": "RESUMED", "modelStatus": "DECISION", "action": "PAUSE_AND_BACK", "appliedActions": 1}
        finish["usage"] = {"promptTokens": 700, "completionTokens": 40, "totalTokens": 740}
        self.assertEqual(422, self.client.post(endpoint, json={**finish, "usage": {
            **finish["usage"], "totalTokens": 741}}, headers=auth).status_code)
        for payload in (event, finish, event, finish):
            self.assertEqual(204, self.client.post(endpoint, json=payload, headers=auth).status_code)
        conn = api_server.mobile_conn()
        try:
            now = int(time.time())
            for _ in range(20):
                monitor.save_event(conn, self.operations()["devices"][1]["id"],
                                   monitor.RecoveryEvent(**{**event, "invocationId": str(uuid4())}), now)
        finally:
            conn.close()
        log = self.operations()["recovery"]
        self.assertEqual(21, log["todayCalls"])
        self.assertEqual(1, log["todayOutcomes"]["RESUMED"])
        self.assertEqual(20, len(log["events"]))
        older = self.operations(before=log["nextBefore"])["recovery"]
        self.assertEqual([event["invocationId"]], [e["invocation_id"] for e in older["events"]])
        device_id = older["events"][0]["device_id"]
        filtered = self.operations(outcome="RESUMED", device_id=device_id)["recovery"]
        self.assertEqual(21, filtered["todayCalls"])
        self.assertEqual(["DECISION"], [e["model_status"] for e in filtered["events"]])
        self.assertEqual(740, older["events"][0]["total_tokens"])
        self.assertEqual(log["daily"], older["daily"])
        self.assertEqual(log["daily"], filtered["daily"])
        self.assertEqual({"date": datetime.now(monitor.SHANGHAI).date().isoformat(), "calls": 21,
                         "usageReported": 1, "promptTokens": 700, "completionTokens": 40, "totalTokens": 740},
                         log["daily"][-1])

    def test_recovery_old_schema_keeps_unknown_usage_and_migrates_with_history(self):
        device_id = self.register("BAIDU")["device"]["id"]
        now = int(datetime(2026, 12, 8, 10, tzinfo=monitor.SHANGHAI).timestamp())
        conn = api_server.mobile_conn()
        event = monitor.RecoveryEvent(invocationId=str(uuid4()), stage="OPEN_DETAIL", cause="POPUP",
                                      outcome="RESUMED", modelStatus="DECISION")
        try:
            monitor.save_event(conn, device_id, event, now - 1)
            with conn:
                for name in monitor.RECOVERY_TOKEN_COLUMNS:
                    conn.execute(f"ALTER TABLE collector_recovery_event DROP COLUMN {name}")
            old = monitor.read_operations_db(api_server.MOBILE_DB_PATH, now=now)["recovery"]
            self.assertIsNone(old["daily"][-1]["totalTokens"])
            self.assertNotIn("total_tokens", old["events"][0])
            monitor.init_schema(conn)
            monitor.init_schema(conn)
            current = monitor.read_operations_db(api_server.MOBILE_DB_PATH, now=now)["recovery"]
            self.assertEqual(old["daily"], current["daily"])
            self.assertEqual(event.invocationId, current["events"][0]["invocation_id"])
            self.assertIsNone(current["events"][0]["total_tokens"])
        finally:
            conn.close()

    def test_recovery_late_usage_belongs_to_first_receipt_day(self):
        device_id = self.register("BAIDU")["device"]["id"]
        midnight = int(datetime(2026, 12, 8, tzinfo=monitor.SHANGHAI).timestamp())
        event = monitor.RecoveryEvent(invocationId=str(uuid4()), stage="OPEN_DETAIL", cause="POPUP", outcome="REQUESTED")
        usage = monitor.RecoveryUsage(promptTokens=245, completionTokens=55, totalTokens=300)
        finished = event.model_copy(update={"outcome": "NO_ACTION", "modelStatus": "INVALID_RESPONSE", "usage": usage})
        conn = api_server.mobile_conn()
        try:
            monitor.save_event(conn, device_id, event, midnight - 1)
            monitor.save_event(conn, device_id, finished, midnight + 2)
            monitor.save_event(conn, device_id, finished, midnight + 3)
            daily = monitor.read_operations(conn, now=midnight + 4)["recovery"]["daily"]
        finally:
            conn.close()
        self.assertEqual(7, len(daily))
        self.assertEqual({"date": "2026-12-07", "calls": 1, "usageReported": 1,
                          "promptTokens": 245, "completionTokens": 55, "totalTokens": 300}, daily[-2])
        self.assertEqual({"date": "2026-12-08", "calls": 0, "usageReported": 0,
                          "promptTokens": 0, "completionTokens": 0, "totalTokens": 0}, daily[-1])


    def test_partial_stop_retries_same_generation_and_reports_ack(self):
        baidu = self.register("BAIDU")
        self.register("AMAP")
        stop = MONITOR + "/stop-all"
        command = {"requestId": "monitor-stop-test"}
        mysql = MagicMock()
        conn = api_server.mobile_conn()
        try:
            with conn:
                now = api_server._mobile_utc()
                conn.execute("INSERT INTO scan_task(id,type,status,attempt,created_at,available_at,lease_token) "
                             "VALUES(?, 'SITE_STATION_DETAIL','RUNNING',1,?,?, 'old-lease')", ("active", now, now))
        finally:
            conn.close()
        with patch.object(api_server, "_mysql_configured", return_value=True), \
             patch.object(api_server, "_henan_mysql_conn", return_value=mysql), \
             patch.object(fleet_control, "release_mysql_leases", side_effect=[
                 pymysql.OperationalError(2013, "simulated disconnect"), {"station_monitor_task": 2},
             ]) as release:
            self.assertEqual(503, self.client.post(stop, headers=VIEW_KEY, json=command).status_code)
            partial = self.operations()["fleet"]
            self.assertFalse(partial["releaseComplete"])
            self.assertEqual(command["requestId"], partial["retryRequestId"])
            self.assertEqual(409, self.client.post(stop, headers=VIEW_KEY, json={"requestId": "other"}).status_code)
            accepted = self.client.post(stop, headers=VIEW_KEY, json=command).json()
            self.assertEqual(accepted, self.client.post(stop, headers=VIEW_KEY, json=command).json())
            self.assertEqual(2, release.call_count)
        self.assertEqual(partial["generation"], accepted["stopGeneration"])
        self.assertEqual(3, accepted["releasedTaskCount"])
        self.assertEqual(2, self.operations()["fleet"]["pending"])
        ack = self.client.post("/api/v1/devices/me/stopped", json={"stopGeneration": accepted["stopGeneration"]},
                               headers={"Authorization": "Bearer " + baidu["deviceToken"]})
        self.assertEqual(200, ack.status_code)
        fleet = self.operations()["fleet"]
        self.assertEqual((1, 1), (fleet["acknowledged"], fleet["pending"]))


if __name__ == "__main__":
    unittest.main()
