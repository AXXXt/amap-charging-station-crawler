"""High-frequency roster tests with no production startup, database or phones."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from fastapi import FastAPI
from fastapi.testclient import TestClient
import pymysql

import api_server
import collector_competitors as competitors
import preview_collector_monitor
from site_exploration_bridge import station_source_key


URL = '/api/v1/collector-monitor/high-frequency'
EDIT = URL + '/exclusion'
AUTH = {'X-Collector-Monitor-Key': 'test-only-monitor'}
CHANGE = {'centerId': 'yuzhou-yaoxin', 'poiId': 'B0MAMU5ZKZ', 'excluded': True}


class CompetitorTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.dict(os.environ, COLLECTOR_MONITOR_KEY=AUTH['X-Collector-Monitor-Key']))
        self.enterContext(patch.object(api_server, 'MOBILE_DB_PATH', str(self.root / 'mobile.db')))
        self.enterContext(patch.object(api_server, '_mysql_configured', return_value=True))
        self.connect = self.enterContext(patch.object(api_server, '_monitor_mysql_conn'))
        self.cursor = self.connect.return_value.cursor.return_value.__enter__.return_value
        self.cursor.fetchall.return_value = []
        api_server.init_mobile_db()
        app = FastAPI()
        app.router.routes.extend(r for r in api_server.app.routes if getattr(r, 'path', '').startswith(URL))
        self.client = self.enterContext(TestClient(app))

    def read(self):
        response = self.client.get(URL, headers=AUTH)
        self.assertEqual(200, response.status_code)
        self.assertEqual('no-store', response.headers['Cache-Control'])
        return response.json()

    def update(self, change=CHANGE):
        response = self.client.post(EDIT, headers=AUTH, json=change)
        self.assertEqual(200, response.status_code)
        self.assertEqual(change, response.json())

    def test_curated_5km_list_and_no_records(self):
        data = self.read()
        self.assertTrue(data['historyAvailable'])
        self.assertEqual(5000, data['radiusMeters'])
        self.assertEqual([7, 1, 1], [len(c['competitors']) for c in data['centers']])
        for center in data['centers']:
            distances = [s['distanceMeters'] for s in center['competitors']]
            self.assertEqual(sorted(distances), distances)
            self.assertLessEqual(max(distances), data['radiusMeters'])
            self.assertTrue(all(s['snapshot'] is None for s in center['competitors']))
        sql, keys = self.cursor.execute.call_args.args
        self.assertEqual(11, len(set(keys)))  # nine physical candidates plus two known aliases
        self.assertEqual(11, sql.count('WHERE h.source_key=%s'))
        self.assertTrue(sql.startswith('SELECT'))
        self.connect.return_value.close.assert_called_once()

    def test_edits_require_login_and_a_valid_canonical_pair(self):
        self.assertEqual(401, self.client.get(URL).status_code)
        self.assertEqual(401, self.client.post(EDIT, json=CHANGE).status_code)
        for wrong in ({'poiId': 'B0MAM459K5'}, {'centerId': 'g107-suiping'}, {'poiId': 'yuzhou-yaoxin'}):
            response = self.client.post(EDIT, headers=AUTH, json={**CHANGE, **wrong})
            self.assertEqual(404, response.status_code)
        self.assertEqual(422, self.client.post(EDIT, headers=AUTH, json={**CHANGE, 'excluded': 'false'}).status_code)
        self.connect.assert_not_called()
        self.assertFalse(self.read()['centers'][0]['excluded'])

    def test_remove_with_aliases_survives_reinit_and_restore_is_idempotent(self):
        station = self.read()['centers'][0]['competitors'][3]
        self.assertEqual(CHANGE['poiId'], station['poiId'])
        self.update()
        self.update()
        api_server.init_mobile_db()
        center = self.read()['centers'][0]
        self.assertEqual(6, len(center['competitors']))
        self.assertEqual([station['poiId']], [s['poiId'] for s in center['excluded']])
        self.assertTrue(set(competitors.source_keys(station)).isdisjoint(self.cursor.execute.call_args.args[1]))
        self.update({**CHANGE, 'excluded': False})
        self.update({**CHANGE, 'excluded': False})
        self.assertEqual(station, self.read()['centers'][0]['competitors'][3])

    def test_shared_poi_only_removed_from_one_group_even_if_it_is_the_last_row(self):
        config = json.loads(competitors.CONFIG.read_text(encoding='utf-8'))
        last = config['centers'][-1]
        station = last['competitors'][0]
        config['centers'][0]['competitors'].append(station)
        fixture = self.root / 'shared.json'
        fixture.write_text(json.dumps(config), encoding='utf-8')
        with patch.object(competitors, 'CONFIG', fixture):
            self.update({'centerId': last['id'], 'poiId': station['poiId'], 'excluded': True})
            first, _, last = self.read()['centers']
            self.assertEqual([], last['competitors'])
            self.assertEqual(station['poiId'], first['competitors'][-1]['poiId'])
            self.assertIn(station_source_key(station['poiId']), self.cursor.execute.call_args.args[1])

    def test_newest_alias_only_no_field_carryover_zero_idle_and_actual_platform(self):
        def row(poi, stamp, **fields):
            return {'id': 1, 'source_key': station_source_key(poi), 'captured_at': stamp,
                    'scope_key': 'BAIDU_MIN240_499', 'collection_source': 'HENAN_POI', **fields}
        tariff = {'fastPrices': [{'time': '00:00-24:00', 'totalPrice': '0.85'}]}
        self.cursor.fetchall.return_value = [
            row(CHANGE['poiId'], 100, price_json=tariff),
            row('B0MAM459K5', 120, target_scope_key='AMAP_NONFORMAL', current_price='1.20',
                pile_idle=0, pile_busy=16, pile_total=16, price_json={'priceSchedulePlatform': 'BAIDU'}),
            row('B0MAOOJ112', 110, price_json=tariff),
            row('B0LA11FNJZ', 120, collection_source='TENCENT', price_json=tariff,
                pile_total=12, pile_idle=3, pile_busy=8, pile_unknown=1),
        ]
        stations = self.read()['centers'][0]['competitors']
        self.assertEqual({'capturedAt': 120, 'platform': 'AMAP', 'hasTariff': False,
                          'idle': 0, 'total': 16}, stations[3]['snapshot'])
        self.assertEqual({'capturedAt': 120, 'platform': 'TENCENT', 'hasTariff': True,
                          'idle': None, 'total': None}, stations[0]['snapshot'])

    def test_history_outage_is_distinct_from_missing_roster_storage(self):
        self.connect.side_effect = pymysql.OperationalError(2003, 'offline')
        self.update()
        data = self.read()
        self.assertFalse(data['historyAvailable'])
        self.assertEqual(6, len(data['centers'][0]['competitors']))
        with patch.object(api_server, 'MOBILE_DB_PATH', str(self.root / 'nonexistent.db')):
            self.assertEqual(503, self.client.get(URL, headers=AUTH).status_code)

    def test_preview_only_has_read_route(self):
        with TestClient(preview_collector_monitor.app, base_url='http://127.0.0.1') as preview:
            self.assertEqual(3, len(preview.get(URL + '?demo=1').json()['centers']))
            self.assertEqual(404, preview.post(EDIT, json=CHANGE).status_code)
        self.connect.assert_not_called()
