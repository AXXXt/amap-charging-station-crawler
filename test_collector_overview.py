"""Offline regression for unified day coverage, independent rounds and the protected station list."""
import os
from datetime import datetime
import unittest

import pymysql
from unittest.mock import MagicMock, patch

from fastapi import FastAPI
from fastapi.testclient import TestClient

import api_server
import collector_monitor as monitor

BAIDU, AMAP = tuple(monitor.SCOPES)
CUTOFF = int(datetime.fromisoformat("2026-11-30T14:17:26+08:00").timestamp())
KEY = {"X-Collector-Monitor-Key": "overview-offline-test"}


def members():
    return [dict(batch_id=batch, scope_key=scope, source_key=key, station_name=name,
                 city="昆明市", station_address=address, round_id=batch,
                 round_started_at=CUTOFF - 7200, round_snapshots=0)
            for batch, scope, key, name, address in [(10, BAIDU, "B1", "已补采站", "东路 1 号"),
                                                    (10, BAIDU, "B2", "未入库乙站", "西路 2 号"),
                                                    (11, AMAP, "A1", "未入库甲站", "北路 3 号")]]


def receipt(key, stamp, collector=AMAP, batch=10):
    return dict(source_key=key, received_at=stamp, collector_scope=collector,
                supplement_batch=batch, device_id="offline-phone")


def summary():
    today = receipt("B1", CUTOFF - 2)
    previous = receipt("B2", monitor.midnight(CUTOFF) - 1, BAIDU, None)
    return monitor.summarize_ingestion(CUTOFF, members(), [today, today, previous], [today, previous], True,
                                      rounds=[], supplement_tasks=[])


class OverviewAggregationTests(unittest.TestCase):
    def test_cross_receipts_deduplicate_day_and_remove_station_from_missing_list(self):
        stats = summary()
        self.assertEqual(2, stats["total"]["today"]["snapshots"])
        self.assertEqual(1, stats["total"]["today"]["stations"])
        self.assertEqual(2, stats["total"]["today"]["outstanding"])
        self.assertEqual(1, stats["supplement"]["BAIDU"]["today"]["stations"])
        result = monitor.list_outstanding(stats)
        self.assertEqual(2, result["total"])
        self.assertEqual(["B2", "A1"], [row["sourceKey"] for row in result["items"]])
        self.assertEqual(monitor.midnight(CUTOFF) - 1, result["items"][0]["latestAt"])
        self.assertIsNone(result["items"][1]["latestAt"])

    def test_station_list_filters_names_addresses_and_platform_without_changing_totals(self):
        stats = summary()
        result = monitor.list_outstanding(stats, platform="AMAP", query="北路")
        self.assertEqual((2, 1), (result["total"], result["matched"]))
        self.assertEqual({"BAIDU": 1, "AMAP": 1}, result["platforms"])
        self.assertEqual("未入库甲站", result["items"][0]["name"])
        self.assertEqual(0, monitor.list_outstanding(stats, query="'; DROP TABLE stations;--")["matched"])

    def test_pagination_clamps_when_receipts_shrink_the_last_page(self):
        roster = [{**members()[0], "source_key": f"B{i}", "station_name": f"站点{i:02d}"} for i in range(8)] + [members()[2]]
        stats = monitor.summarize_ingestion(CUTOFF, roster, [], [], True)
        result = monitor.list_outstanding(stats, platform="BAIDU", page=99, page_size=3)
        self.assertEqual((3, 3, 8), (result["page"], result["pages"], result["matched"]))
        self.assertEqual(["B6", "B7"], [row["sourceKey"] for row in result["items"]])
        self.assertEqual(9, result["total"])

    def test_true_zero_and_unavailable_are_different(self):
        empty = monitor.summarize_ingestion(CUTOFF, members(), [], [], True)
        self.assertEqual(3, monitor.list_outstanding(empty)["total"])
        duplicate = members() + [{**members()[0], "batch_id": 99}]
        unavailable = monitor.summarize_ingestion(CUTOFF, duplicate, [], [], True)
        self.assertIsNone(unavailable["total"])
        self.assertIsNone(unavailable["outstandingToday"])
        with self.assertRaisesRegex(ValueError, "UNAVAILABLE"):
            monitor.list_outstanding(unavailable)

    def test_midnight_receipt_bounds_and_fresh_list(self):
        midnight = monitor.midnight(CUTOFF)
        rows = [receipt("B1", midnight - 1), receipt("B2", midnight), receipt("A1", CUTOFF)]
        stats = monitor.summarize_ingestion(CUTOFF, members(), rows, rows[:2], True)
        self.assertEqual({"B1", "A1"}, {row["sourceKey"] for row in monitor.list_outstanding(stats)["items"]})
        next_day = monitor.summarize_ingestion(midnight + monitor.DAY_SECONDS, members(), rows[:2], rows[:2], True)
        self.assertEqual(3, monitor.list_outstanding(next_day)["total"])

    def test_rounds_keep_platform_durations_separate_and_include_pauses(self):
        rounds = [dict(batch_id=10, scope_key=BAIDU, round_id=10, round_no=1000085, display_number=32, status="RUNNING",
                       is_current=1, started_at=CUTOFF - 7200, finished_at=None),
                  dict(batch_id=10, scope_key=BAIDU, round_id=8, round_no=1000084, display_number=31, status="COMPLETED",
                       is_current=0, started_at=CUTOFF - 20000, finished_at=CUTOFF - 8000),
                  dict(batch_id=11, scope_key=AMAP, round_id=11, round_no=1000097, display_number=53, status="RUNNING",
                       is_current=1, started_at=CUTOFF - 3 * 86400, finished_at=None)]
        stats = monitor.summarize_ingestion(CUTOFF, members(), [], [], True, rounds=rounds)
        self.assertEqual((32, 31, 53), (stats["rounds"]["BAIDU"]["current"]["displayNumber"],
                                       stats["rounds"]["BAIDU"]["lastCompleted"]["displayNumber"],
                                       stats["rounds"]["AMAP"]["current"]["displayNumber"]))
        self.assertEqual(7200, stats["rounds"]["BAIDU"]["current"]["elapsedSeconds"])
        self.assertEqual(12000, stats["rounds"]["BAIDU"]["lastCompleted"]["elapsedSeconds"])
        self.assertEqual(3 * 86400, stats["rounds"]["AMAP"]["current"]["elapsedSeconds"])
        self.assertIsNone(stats["rounds"]["AMAP"]["lastCompleted"])
        self.assertEqual(0, stats["roundCoverage"]["total"]["stations"], "A round ending cannot imply full station ingestion")

    def test_invalid_round_timestamps_never_invent_negative_duration(self):
        rounds = [dict(batch_id=10, scope_key=BAIDU, round_id=10, round_no=36, status="RUNNING",
                       is_current=1, started_at=CUTOFF + 1, finished_at=None)]
        stats = monitor.summarize_ingestion(CUTOFF, members(), [], [], True, rounds=rounds)
        self.assertIsNone(stats["rounds"]["BAIDU"]["current"]["elapsedSeconds"])

    def test_supplement_backlog_keeps_previous_round_and_excludes_other_batches(self):
        rows = [dict(batch_id=10, scope_key=BAIDU, target_scope_key=AMAP, pending=12, running=2, failed_today=3),
                dict(batch_id=11, scope_key=AMAP, target_scope_key=BAIDU, pending=0, running=1, failed_today=4),
                dict(batch_id=99, scope_key=BAIDU, target_scope_key=AMAP, pending=99, running=99, failed_today=99),
                dict(batch_id=10, scope_key=BAIDU, target_scope_key=BAIDU, pending=99, running=99, failed_today=99)]
        stats = monitor.summarize_ingestion(CUTOFF, members(), [], [], True, supplement_tasks=rows)
        self.assertEqual({"pending": 12, "running": 2, "failedToday": 3}, stats["supplementTasks"]["BAIDU"])
        self.assertEqual({"pending": 0, "running": 1, "failedToday": 4}, stats["supplementTasks"]["AMAP"])
        self.assertIsNone(monitor.summarize_ingestion(CUTOFF, members(), [], [], False)["supplementTasks"])

    def test_unified_primary_and_drained_fallback_counts_are_separate(self):
        roster = [dict(row, station_count=2) for row in members() if row['scope_key'] == BAIDU]
        received = [dict(receipt('B1', CUTOFF-3, None, None), device_id='tx-123'), receipt('B1', CUTOFF-2)]
        backlog = [dict(batch_id=7, scope_key=AMAP, target_scope_key=AMAP, batch_status='DRAINED',
                        pending=2, running=0, failed_today=1)]
        with patch.object(monitor.priority_station_scopes, 'fixed_count', return_value=2):
            stats = monitor.summarize_ingestion(CUTOFF, roster, received, received, True, supplement_tasks=backlog)
        self.assertTrue(stats['fixedDispatch']['unified'])
        self.assertEqual(1, stats['fixedDispatch']['tencentToday']['stations'])
        self.assertEqual(1, stats['fixedDispatch']['fallbackToday']['stations'])
        self.assertEqual(1, stats['total']['today']['stations'])
        self.assertEqual(2, stats['roundCoverage']['total']['stationsInScope'])
        self.assertEqual(2, stats['supplementTasks']['BAIDU']['pending'])
        self.assertNotIn('tx-123', stats['devices'])

    def test_read_only_queries_include_names_rounds_and_all_round_supplement_backlog(self):
        connection = MagicMock()
        cursor = connection.cursor.return_value.__enter__.return_value
        cursor.fetchone.side_effect = [{"cutoff": CUTOFF}, {"exists": 1}, {"n": 2986}, {"n": 3045}]
        cursor.fetchall.side_effect = [members(), [], [], [], [], [], []]
        stats = monitor.read_ingestion(lambda: connection, "dynamic_history")
        queries = [call.args[0] for call in cursor.execute.call_args_list]
        self.assertIn("s.station_name", queries[2])
        rounds = next(query for query in queries if "AS display_number" in query)
        cross = next(query for query in queries if "AS failed_today" in query)
        self.assertIn("previous.status = 'COMPLETED'", rounds)
        self.assertIn("TIMESTAMPDIFF", rounds)
        self.assertIn("s.status IN (0, 1, 2)", cross)
        self.assertNotIn("current_round", cross)
        self.assertEqual({"tasks": 2986, "archive": 3045}, stats["catalogs"])
        self.assertEqual(3, stats["total"]["today"]["stationsInScope"])
        self.assertEqual(3, monitor.list_outstanding(stats)["total"])
        connection.commit.assert_not_called()
        connection.rollback.assert_called_once()
        connection.close.assert_called_once()


class StationCatalogTests(unittest.TestCase):
    def test_missing_data_source_and_real_zero_are_independent(self):
        cursor = MagicMock()
        for code in (1142, 1146):
            cursor.execute.side_effect = [pymysql.ProgrammingError(code, "catalog unavailable"), None]
            cursor.fetchone.return_value = {"n": 0}
            self.assertEqual({"tasks": None, "archive": 0}, monitor.catalog_sizes(cursor, "result"))


class OverviewHttpTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"COLLECTOR_MONITOR_KEY": KEY["X-Collector-Monitor-Key"]}))
        self.enterContext(patch.object(api_server, "_monitor_ingestion", return_value=summary()))
        self.enterContext(patch.object(monitor, "read_operations_db", return_value=None))
        self.enterContext(patch.object(monitor, "read_device_view", return_value=None))
        app = FastAPI()
        app.router.routes.extend(route for route in api_server.app.routes
                                 if getattr(route, "path", "").startswith("/api/v1/collector-monitor"))
        self.client = self.enterContext(TestClient(app))

    def test_list_requires_auth_and_validates_filter_and_page(self):
        endpoint = "/api/v1/collector-monitor/outstanding-stations"
        self.assertEqual(401, self.client.get(endpoint).status_code)
        for params in ({"platform": "UNKNOWN"}, {"page": 0}, {"page_size": 101}):
            self.assertEqual(422, self.client.get(endpoint, headers=KEY, params=params).status_code)
        response = self.client.get(endpoint, headers=KEY, params={"platform": "AMAP", "q": "甲站"})
        self.assertEqual(200, response.status_code)
        self.assertEqual("no-store", response.headers["Cache-Control"])
        self.assertEqual(1, response.json()["matched"])
        self.assertEqual(2, response.json()["total"])

    def test_overview_omits_full_station_list_but_keeps_daily_round_and_cross_totals(self):
        data = self.client.get("/api/v1/collector-monitor", headers=KEY).json()["ingestion"]
        self.assertNotIn("outstandingToday", data)
        for field in ("total", "rounds", "roundCoverage", "supplement", "supplementTasks"):
            self.assertIn(field, data)

    def test_station_catalog_requires_auth_and_only_allows_known_sources(self):
        endpoint = "/api/v1/collector-monitor/station-catalog"
        self.assertEqual(401, self.client.get(endpoint, params={"catalog": "tasks"}).status_code)
        for params in ({"catalog": "other"}, {"catalog": "archive", "page": 0}):
            self.assertEqual(422, self.client.get(endpoint, headers=KEY, params=params).status_code)
        with patch.object(monitor, "read_catalog_page", return_value={"items": []}) as reader:
            response = self.client.get(endpoint, headers=KEY, params={"catalog": "tasks", "page": 4, "q": "郑州"})
            self.assertEqual(200, response.status_code)
            self.assertEqual("no-store", response.headers["Cache-Control"])
            self.assertEqual(("tasks", 4, "郑州"), reader.call_args.args[-3:])

    def test_unavailable_list_returns_error_instead_of_empty_success(self):
        with patch.object(api_server, "_monitor_ingestion", return_value={"outstandingToday": None}):
            response = self.client.get("/api/v1/collector-monitor/outstanding-stations", headers=KEY)
        self.assertEqual(503, response.status_code)
        self.assertEqual("MONITOR_STATION_LIST_UNAVAILABLE", response.json()["detail"])


class OverviewCacheTests(unittest.TestCase):
    def test_beijing_midnight_invalidates_cache_before_normal_ttl(self):
        midnight = monitor.midnight(CUTOFF)
        with patch.object(api_server, "_monitor_ingestion_cache", {"dayStart": midnight - monitor.DAY_SECONDS}), \
             patch.object(api_server, "_monitor_cache_until", 1000), \
             patch.object(api_server.time, "monotonic", return_value=100), \
             patch.object(api_server.time, "time", return_value=midnight), \
             patch.object(api_server, "_mysql_configured", return_value=True), \
             patch.object(monitor, "read_ingestion", return_value={"dayStart": midnight}) as reader:
            self.assertEqual(midnight, api_server._monitor_ingestion()["dayStart"])
            reader.assert_called_once()


if __name__ == "__main__":
    unittest.main()
