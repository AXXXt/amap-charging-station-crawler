"""Offline resolver/HTTP regressions, plus a disposable MySQL transaction check when enabled."""
import os
import unittest
from contextlib import closing
from unittest.mock import MagicMock, Mock, patch

from fastapi import FastAPI
from fastapi.testclient import TestClient
import pymysql
import requests

import api_server as api
import collector_map_names as maps
import collector_monitor as monitor
import collector_name_review as review
import cross_platform_monitor as supplements
import priority_station_scopes as scopes
from test_collector_overview import CUTOFF, KEY, members, receipt


class ThreeDayTests(unittest.TestCase):
    def test_midnight_cross_receipt_and_version_independent_of_filter(self):
        start = monitor.midnight(CUTOFF) - 2 * monitor.DAY_SECONDS
        receipts = [receipt('B1', start), receipt('B2', start - 1)]
        data = monitor.summarize_ingestion(CUTOFF, members(), [], receipts, True)
        all_rows = monitor.list_outstanding(data, days=3)
        self.assertEqual(2, data['threeDayOutstandingCount'])
        self.assertEqual({'B2','A1'}, {i['sourceKey'] for i in all_rows['items']})
        one = monitor.list_outstanding(data, platform='AMAP', page_size=1, days=3)
        self.assertEqual((2, 1, all_rows['listVersion']), (one['total'], one['matched'], one['listVersion']))
        tomorrow = monitor.summarize_ingestion(start + 3 * monitor.DAY_SECONDS, members(), [], receipts, True)
        self.assertEqual(3, tomorrow['threeDayOutstandingCount'])
        self.assertNotEqual(all_rows['listVersion'], monitor.list_outstanding(tomorrow, days=3)['listVersion'])

    def test_routes_require_auth_and_list_is_read_only(self):
        app = FastAPI()
        base = '/api/v1/collector-monitor'
        app.router.routes.extend(r for r in api.app.routes if getattr(r, 'path', '').startswith(base))
        stats = monitor.summarize_ingestion(CUTOFF, members(), [], [], True)
        payload = {'requestId':'a'*32, 'listVersion':'b'*64}
        with (
            patch.dict(os.environ, {'COLLECTOR_MONITOR_KEY': KEY['X-Collector-Monitor-Key']}),
            patch.object(api, '_monitor_ingestion', return_value=stats),
            TestClient(app) as client,
            patch.object(review, 'submit', side_effect=review.ReviewConflict('NAME_REVIEW_LIST_CHANGED')) as submit,
            patch.object(review, 'latest', return_value=None) as latest,
            patch.object(maps, 'configured', return_value=False),
        ):
            url = base + '/name-review'
            self.assertEqual(401, client.get(url).status_code)
            self.assertEqual(401, client.post(url,json=payload).status_code)
            self.assertEqual(422, client.post(url,headers=KEY,json={'requestId':'x'}).status_code)
            self.assertEqual(422, client.get(base+'/outstanding-stations?days=2',headers=KEY).status_code)
            result = client.get(base+'/outstanding-stations?days=3',headers=KEY).json()
            self.assertEqual({'AMAP','BAIDU'},set(result['missingMapKeys']))
            self.assertEqual(64,len(result['listVersion']))
            self.assertIsNone(client.get(url,headers=KEY).json()['review'])
            self.assertEqual(422, client.get(url, headers=KEY, params={'jobId': 'invalid'}).status_code)
            params = {'jobId': 'a' * 32, 'changedOnly': 'true', 'page': 2}
            self.assertEqual(404, client.get(url, headers=KEY, params=params).status_code)
            latest.assert_called_with(api._henan_mysql_conn, 2, params['jobId'], True, api.site_exploration_bridge.dynamic_history_table)
            submit.assert_not_called()
            self.assertEqual(409, client.post(url,headers=KEY,json=payload).status_code)


class ResolverTests(unittest.TestCase):
    station = {'source_key':'fixture', 'amap_poi_id':'B012345678', 'station_name':'老品牌充电站（物流园东门）',
               'longitude':113.1, 'latitude':34.2, 'city':'郑州市','district':'中牟县','station_address':'物流园东路88号'}
    poi = {'name':'新品牌充电站（物流园东门）','city':'郑州市','area':'中牟县','address':'物流园东路88号',
           'location':{'lng':113.1,'lat':34.2},'uid':'e'*24}

    def test_platform_id_and_guard_against_conflicting_location(self):
        poi = {**self.poi,'id':self.station['amap_poi_id'],'location':'113.1,34.2'}
        lookup = Mock(return_value={'pois':[poi]})
        self.assertEqual('CHANGED',maps.resolve(self.station,'AMAP',lookup)[0])
        self.assertEqual('detail',lookup.call_args.args[1])
        poi['name'] = self.station['station_name']
        self.assertEqual('UNCHANGED',maps.resolve(self.station,'AMAP',lookup)[0])
        poi['location'] = '113.2,34.2'
        self.assertEqual('REVIEW',maps.resolve(self.station,'AMAP',lookup)[0])
        with patch.object(maps,'baidu_uids',return_value={'fixture':self.poi['uid']}):
            lookup = Mock(return_value={'result':self.poi})
            self.assertEqual('CHANGED',maps.resolve(self.station,'BAIDU',lookup)[0])
            self.assertEqual(('BAIDU','detail'),lookup.call_args.args[:2])
            self.assertEqual(self.poi['uid'],lookup.call_args.args[2]['uid'])
            self.assertEqual('REVIEW',maps.resolve(self.station,'BAIDU',lambda *_:{'result':{}})[0])
        uppercase = {**self.station, 'amap_poi_id': 'BAIDU-' + self.poi['uid'].upper()}
        with patch.object(maps, 'baidu_uids', side_effect=AssertionError('expected direct UID lookup')):
            self.assertEqual('CHANGED', maps.resolve(uppercase, 'BAIDU', lookup)[0])

    def test_amap_same_id_cannot_rename_when_detailed_address_conflicts(self):
        station = {**self.station, 'amap_poi_id': 'B0LR05MLMN', 'city': '新乡市', 'district': '辉县市',
                   'longitude': 113.863880, 'latitude': 35.436657,
                   'station_name': '旭电通汽车充电站(大金店泓焱重卡充电站)',
                   'station_address': '登封市大金店镇乌海线大金店泓焱重卡超充站'}
        poi = {'id': 'B0LR05MLMN', 'cityname': '新乡市', 'adname': '辉县市', 'pname': '河南省',
               'location': '113.863880,35.436657', 'name': '旭电通汽车充电站(盛祥重卡快充站)',
               'address': '太行大道s306号'}
        lookup = Mock(return_value={'pois': [poi]})
        status, candidate, reason = maps.resolve(station, 'AMAP', lookup)
        self.assertEqual(('REVIEW', poi['name']), (status, candidate))
        self.assertIn('详细地址', reason)
        self.assertEqual('REVIEW', maps.resolve({**station, 'station_address': ''}, 'AMAP', lookup)[0])
        self.assertEqual('CHANGED', maps.resolve({**station, 'station_address': '河南省新乡市辉县市太行大道S306号'},
                                                 'AMAP', lookup)[0])

    def test_baidu_same_uid_can_rename_at_same_normalized_address(self):
        station = {**self.station, 'amap_poi_id': self.poi['uid'], 'city': '新乡市', 'district': '延津县',
                   'station_name': '云快充充电站(永利重卡充电站)',
                   'station_address': '河南省-新乡市-延津县-塔铺街道永利石化加油站'}
        poi = {**self.poi, 'province': '河南省', 'city': '新乡市', 'area': '延津县',
               'name': '云快充充电站(祥安社区充电站)', 'address': '塔铺街道永利石化加油站'}
        lookup = Mock(return_value={'result': poi})
        self.assertEqual('CHANGED', maps.resolve(station, 'BAIDU', lookup)[0])
        poi['address'] = ''
        self.assertEqual('REVIEW', maps.resolve(station, 'BAIDU', lookup)[0])

    def test_same_map_id_can_rename_when_branch_name_is_kept(self):
        cases = (
            ('BAIDU', '新电途充电站(安顺全天一口价站)', '新电途(舞阳安顺重卡充电站)',
             '辛安镇北环路舞阳县中心汽车站', '北环路与人民路交叉口'),
            ('AMAP', '新电途汽车充电站(万安重卡充电站)', '新电途汽车充电站(吕店万安重卡充电站)',
             '吕店镇拉马店村', ''),
        )
        for platform, old_name, new_name, old_address, new_address in cases:
            with self.subTest(platform=platform):
                station = {**self.station, 'station_name': old_name, 'station_address': old_address}
                poi = {**self.poi, 'name': new_name, 'address': new_address}
                if platform == 'BAIDU':
                    station['amap_poi_id'] = poi['uid']
                    payload = {'result': poi}
                else:
                    poi.update(id=station['amap_poi_id'], location='113.1,34.2',
                               cityname=station['city'], adname=station['district'])
                    payload = {'pois': [poi]}
                lookup = Mock(return_value=payload)
                status, candidate, reason = maps.resolve(station, platform, lookup)
                self.assertEqual(('CHANGED', new_name), (status, candidate))
                self.assertIn('分站名', reason)

                area_field = 'area' if platform == 'BAIDU' else 'adname'
                poi[area_field] = '另一个区'
                self.assertEqual('REVIEW', maps.resolve(station, platform, lookup)[0])
                poi[area_field] = station['district']
                poi['location'] = {'lng':113.2,'lat':34.2} if platform == 'BAIDU' else '113.2,34.2'
                self.assertEqual('REVIEW', maps.resolve(station, platform, lookup)[0])

    def test_common_words_or_partial_overlap_do_not_identify_the_branch(self):
        cases = (
            ('新电途充电站(万安重卡充电站)', '新电途充电站(盛祥重卡充电站)'),
            ('新电途充电站(万安东门充电站)', '新电途充电站(万安西门充电站)'),
            ('新电途充电站(全天一口价站)', '新电途充电站(万安全天一口价站)'),
            ('新电途充电站', '新电途充电站(万安重卡充电站)'),
        )
        for old_name, new_name in cases:
            with self.subTest(old_name=old_name, new_name=new_name):
                station = {**self.station, 'station_name': old_name}
                poi = {**self.poi, 'id': station['amap_poi_id'], 'location': '113.1,34.2',
                       'name': new_name, 'address': '另一条路66号'}
                result = maps.resolve(station, 'AMAP', Mock(return_value={'pois': [poi]}))
                self.assertEqual(('REVIEW', new_name), result[:2])

    def test_write_rechecks_station_address_after_map_lookup(self):
        conn = Mock()
        cursor_context = MagicMock()
        cursor = cursor_context.__enter__.return_value
        conn.cursor.return_value = cursor_context
        cursor.fetchone.side_effect = [self.station, {'id': 11}, {**self.station, 'station_address': '物流园西路88号'}]
        item = {'batchId': 11, 'sourceKey': self.station['source_key'],
                'oldName': self.station['station_name'], 'platform': 'AMAP'}
        with patch.object(maps, 'resolve', return_value=('CHANGED', self.poi['name'], '编号和地址一致')):
            self.assertEqual('SKIPPED', review.check_one(conn, 'history', 'a' * 32, item))
        updates = [c.args[0] for c in cursor.execute.call_args_list if c.args[0].startswith('UPDATE')]
        self.assertEqual(1, len(updates))
        self.assertTrue(updates[0].startswith(f'UPDATE {review.TABLE}'))

    def test_nearby_requires_single_branch_address_and_gcj_input(self):
        def search(*pois):
            lookup = Mock(return_value={'total':len(pois),'results':list(pois)})
            with patch.object(maps,'baidu_uids',return_value={}):
                result = maps.resolve(self.station,'BAIDU',lookup)
            self.assertEqual(('BAIDU','search'),lookup.call_args.args[:2]); self.assertEqual(2,lookup.call_args.args[2]['coord_type'])
            return result[0]
        self.assertEqual('CHANGED',search(self.poi))
        self.assertEqual('REVIEW',search(self.poi,self.poi))
        self.assertEqual('REVIEW',search({**self.poi,'name':'新品牌充电站（物流园西门）'}))
        self.assertEqual('REVIEW',search({**self.poi,'address':'物流园东路89号'}))
        self.assertEqual('REVIEW',search())

    def test_network_error_never_exposes_key_or_url(self):
        with (
            patch.dict(os.environ, {'BAIDU_MAP_AK': 'secret-for-test'}),
            patch.object(requests, 'get', side_effect=requests.Timeout('https://sample.test/?ak=secret-for-test')),
        ):
            with self.assertRaises(maps.MapFailure) as failure:
                maps.fetch('BAIDU','detail',{})
            self.assertNotIn('secret',str(failure.exception))


@unittest.skipUnless(os.environ.get('REVIEW_TEST_MYSQL_PORT'), 'requires fresh, disposable localhost MySQL')
class MysqlTransactions(unittest.TestCase):
    def test_journal_lock_live_receipts_and_task_names(self):
        def connect():
            return pymysql.connect(host='127.0.0.1',port=int(os.environ['REVIEW_TEST_MYSQL_PORT']),
                                   user='review_fixture',password=os.environ['REVIEW_TEST_MYSQL_PASSWORD'],
                                   database='collector_review_fixture',charset='utf8mb4',cursorclass=pymysql.cursors.DictCursor)
        def execute(sql, params=()):
            with closing(connect()) as c, c.cursor() as cur:
                cur.execute(sql, params)
                rows = cur.fetchall()
                c.commit()
                return rows
        # Deliberately CREATE (not IF NOT EXISTS) so a reused database cannot be overwritten.
        execute('CREATE TABLE station_monitor_batch (id INT PRIMARY KEY, scope_key VARCHAR(50) COLLATE utf8mb4_general_ci, status VARCHAR(16),current_round INT) ENGINE=InnoDB')
        execute('CREATE TABLE station_monitor_batch_station (batch_id INT, source_key CHAR(64), station_name VARCHAR(512),sequence_no INT, PRIMARY KEY(batch_id,source_key)) ENGINE=InnoDB')
        execute('CREATE TABLE station_monitor_task (batch_id INT, round_no INT,source_key CHAR(64), station_name VARCHAR(512),status VARCHAR(16), updated_at DATETIME) ENGINE=InnoDB')
        execute('CREATE TABLE history (source_key CHAR(64),received_at BIGINT, INDEX(source_key,received_at)) ENGINE=InnoDB')
        execute("INSERT INTO station_monitor_batch VALUES (10,%s,'ACTIVE',2),(11,%s,'ACTIVE',1)",tuple(monitor.SCOPES))
        execute("INSERT INTO station_monitor_batch_station VALUES (10,'entry','刚入库',1),(11,'rename','旧名字',2),(11,'claimed','已领取',3),(11,'failure','接口异常',4)")
        execute("INSERT INTO station_monitor_task VALUES (11,2,'rename','前轮行','DONE',NULL),(11,1,'rename','旧名字','PENDING',NULL),(11,1,'claimed','已领取','RUNNING',NULL)")
        execute('ALTER TABLE station_monitor_task ADD started_at DATETIME, ADD progress JSON, ADD round_id INT, ADD local_task_id VARCHAR(64) COLLATE utf8mb4_general_ci')
        execute('ALTER TABLE station_monitor_batch ADD station_count INT DEFAULT 1')
        execute('ALTER TABLE history ADD task_id VARCHAR(64) COLLATE utf8mb4_general_ci')
        # Recreate a formal batch from its frozen roster before and after a confirmed name change.
        execute("""CREATE TABLE site_exploration_charging_station_result (
            source_key CHAR(64) PRIMARY KEY, source_station_id VARCHAR(20), city TEXT, district TEXT,
            source_address TEXT, collected_address TEXT, source_latitude DOUBLE, source_longitude DOUBLE,
            result_payload TEXT, matched_station_name TEXT, requested_name TEXT) ENGINE=InnoDB""")
        execute("INSERT INTO site_exploration_charging_station_result (source_key,source_station_id) VALUES ('rename','poi1')")

        # Use the shipped queries on a private MySQL fixture, including a gap and an unstarted row.
        execute("""CREATE TABLE station_monitor_round (id INT AUTO_INCREMENT PRIMARY KEY, batch_id INT,
            round_no INT, status VARCHAR(16), started_at DATETIME, finished_at DATETIME,
            UNIQUE KEY (batch_id,round_no)) ENGINE=InnoDB""")
        execute("""INSERT INTO station_monitor_round(batch_id,round_no,status,started_at,finished_at) VALUES
            (10,1,'COMPLETED','2026-11-01','2026-11-02'),(10,2,'RUNNING',NULL,NULL),
            (10,17,'RUNNING','2026-11-19',NULL),(10,1000071,'COMPLETED','2026-11-20','2026-11-21'),
            (10,1000072,'RUNNING','2026-11-21',NULL),(11,1,'RUNNING','2026-11-01',NULL)""")
        execute("UPDATE station_monitor_batch SET current_round=1000072 WHERE id=10")
        with closing(connect()) as c, c.cursor() as cur:
            labels = {(r['batch_id'],r['round_no']): r['display_number'] for r in monitor.read_rounds(cur)}
        self.assertEqual({(10,1000071):3, (10,1000072):4, (11,1):1}, labels)
        execute("UPDATE station_monitor_batch SET current_round=2 WHERE id=10")
        with closing(connect()) as c, c.cursor() as cur:
            self.assertIsNone(next(r['display_number'] for r in monitor.read_rounds(cur)
                                   if r['batch_id'] == 10 and r['is_current']))
        execute("""CREATE TABLE henan_heavy_truck_charging_station_task (task_key VARCHAR(64) PRIMARY KEY,
            station_name TEXT, address TEXT, city TEXT, district TEXT) ENGINE=InnoDB""")
        with closing(connect()) as c, c.cursor() as cur:
            cur.executemany('INSERT INTO henan_heavy_truck_charging_station_task VALUES(%s,%s,%s,%s,%s)',
                            [(f'id{i:03d}', '同名充电站', f'{i} 号', '郑州市', '中牟县') for i in range(55)])
            cur.execute("UPDATE site_exploration_charging_station_result SET requested_name='档案原名', source_address='档案路'")
            c.commit()
            self.assertEqual({'tasks': 55, 'archive': 1}, monitor.catalog_sizes(cur, monitor.DEFAULT_RESULT_TABLE))
        page = monitor.read_catalog_page(connect, monitor.DEFAULT_RESULT_TABLE, 'tasks', 999, '郑州')
        self.assertEqual((55, 2, 2, 5), (page['total'], page['page'], page['pages'], len(page['items'])))
        self.assertEqual('50 号', page['items'][0]['address'])
        page = monitor.read_catalog_page(connect, monitor.DEFAULT_RESULT_TABLE, 'archive', 1, '档案路')
        self.assertEqual(['档案原名'], [i['name'] for i in page['items']])
        self.assertEqual(0, monitor.read_catalog_page(connect, monitor.DEFAULT_RESULT_TABLE, 'tasks', 1, '%')['total'])

        def rebuilt_name():
            roster = {scopes.BAIDU: {"collector": "BAIDU", "count": 0, "stations": []},
                      scopes.AMAP: {"collector": "AMAP", "count": 1, "stations": [
                          {"source_key": "rename", "source_station_id": "poi1", "station_name": "旧名字"}]}}
            with patch.object(scopes, 'load_scopes', return_value=roster), closing(connect()) as conn:
                return scopes.candidate_rows(conn, scopes.BAIDU)[0]['matched_station_name']

        self.assertEqual('旧名字', rebuilt_name())
        self.assertIsNone(review.latest(connect,1))
        with closing(connect()) as c, c.cursor() as cur:
            _,version = review.eligible_list(cur,'history')
        job,queue,invalidate='a'*32,Mock(),Mock()
        with patch.object(maps,'configured',return_value=False), self.assertRaisesRegex(review.ReviewConflict,'KEY_MISSING'):
            review.submit(connect,'history',version,job,queue,invalidate)
        with patch.object(maps,'configured',return_value=True):
            with self.assertRaisesRegex(review.ReviewConflict,'LIST_CHANGED'):
                review.submit(connect,'history','old-version',job,queue,invalidate)
            review.submit(connect,'history',version,job,queue,invalidate)
            runner, *args = queue.add_task.call_args.args
            try:
                self.assertTrue(review.latest(connect,1)['running'])
                review.submit(connect,'history',version,job,queue,invalidate)
                queue.add_task.assert_called_once()
                with self.assertRaisesRegex(review.ReviewConflict,'BUSY'):
                    review.submit(connect,'history',version,'b'*32,queue,invalidate)
                def resolver(row,platform):
                    if row['source_key']=='entry':
                        execute('INSERT INTO history(source_key,received_at) VALUES (%s, UNIX_TIMESTAMP())',('entry',))
                    if row['source_key']=='failure':
                        raise maps.MapFailure('地图查询失败')
                    return 'CHANGED','新'+row['station_name'],'已核对编号'
                with patch.object(maps,'resolve',side_effect=resolver):
                    runner(*args)
            finally:
                if args[0].open: args[0].close()
            recent=review.latest(connect,99)
            self.assertEqual((4,1,False), (recent['total'],recent['page'],recent['running']))
            self.assertEqual({'CHANGED':2,'SKIPPED':1,'ERROR':1},recent['counts'])
            names={r['source_key']:r['station_name'] for r in execute('SELECT * FROM station_monitor_batch_station')}
            self.assertEqual({'entry':'刚入库','rename':'新旧名字','claimed':'新已领取','failure':'接口异常'},names)
            names={r['status']:r['station_name'] for r in execute('SELECT * FROM station_monitor_task')}
            self.assertEqual({'DONE':'前轮行','PENDING':'新旧名字','RUNNING':'已领取'},names)
            with closing(connect()) as c, c.cursor() as cur:
                self.assertEqual('新旧名字', scopes._verified_names(cur, 'AMAP')['rename'])
            self.assertEqual('旧名字', rebuilt_name())  # no AMap alias in Baidu's unified roster
            self.assertEqual(2,invalidate.call_count)
            with self.assertRaisesRegex(review.ReviewConflict,'LIST_CHANGED'):
                review.submit(connect,'history',version,'c'*32,queue,invalidate)
            with closing(connect()) as c, c.cursor() as cur:
                _,v=review.eligible_list(cur,'history')
            review.submit(connect,'history',v,'d'*32,queue,invalidate)
            queue.add_task.call_args.args[1].close()  # simulate process death before the worker starts
            self.assertTrue(review.latest(connect,1)['interrupted'])
            self.assertEqual({'SKIPPED':3},review.latest(connect,1)['counts'])
            empty = review.latest(connect, 5, 'd' * 32, changed_only=True, history_table='history')
            self.assertEqual((0, 1, [], True), (empty['matched'], empty['pages'], empty['items'], empty['interrupted']))
            self.assertIsNone(review.latest(connect, 1, 'f' * 32))
            original = review.latest(connect, 1, job, changed_only=True, history_table='history')
            self.assertEqual((2, 4, False), (original['matched'], original['total'], original['interrupted']))
            self.assertEqual({'新旧名字', '新已领取'}, {item['mapName'] for item in original['items']})
            paged_job = 'e' * 32
            with closing(connect()) as c, c.cursor() as cur:
                cur.executemany(f'''INSERT INTO {review.TABLE}
                    (job_id,source_key,batch_id,platform,old_name,map_name,status,created_ms)
                    VALUES (%s,%s,%s,%s,%s,%s,%s,1)''',
                    [(paged_job, str(i), 10 if i % 2 else 11, 'BAIDU' if i % 2 else 'AMAP',
                      f'原站{i:03d}', f'新名{i:03d}', 'CHANGED' if i % 3 else 'UNCHANGED') for i in range(81)])
                c.commit()
            pages = [review.latest(connect, p, paged_job, changed_only=True, history_table='history') for p in (1, 200)]
            self.assertEqual([50, 4], [len(p['items']) for p in pages])
            self.assertEqual([1, 2], [p['page'] for p in pages])
            self.assertEqual(54, len({i['before'] for p in pages for i in p['items']}))
            self.assertEqual({'AMAP','BAIDU'}, {i['platform'] for p in pages for i in p['items']})
            self.assertTrue(all(i['status'] == 'CHANGED' for p in pages for i in p['items']))
            self.assertEqual((54, 81), (pages[0]['matched'], pages[0]['total']))
        self.check_recovery_and_queues(connect, execute, job)

    def check_recovery_and_queues(self, connect, execute, job):
        execute(supplements.CREATE_TABLE_SQL)
        execute("ALTER TABLE station_monitor_task ADD finished_at DATETIME, ADD available_at DATETIME, ADD attempt INT DEFAULT 0, ADD max_attempts INT DEFAULT 2, ADD last_error VARCHAR(1000), ADD lease_device_id VARCHAR(64), ADD result_summary JSON")
        execute("ALTER TABLE station_monitor_batch_station ADD city TEXT, ADD station_address TEXT")
        execute("ALTER TABLE history ADD id INT AUTO_INCREMENT PRIMARY KEY, ADD device_id VARCHAR(64), ADD price_json JSON, ADD current_price VARCHAR(64), ADD pile_idle INT, ADD pile_busy INT, ADD pile_json JSON")
        stamp = execute('SELECT UNIX_TIMESTAMP()-45 AS t')[0]['t']
        execute(f'UPDATE {review.TABLE} SET checked_at=%s WHERE job_id=%s', (stamp, job))
        def states():
            return {i['before']:(i['effect'],i['firstRecoveredAt']) for i in
                    review.latest(connect,1,job,changed_only=True,history_table='history')['items']}
        execute("INSERT INTO history(source_key,received_at) VALUES ('rename',%s),('claimed',%s)", (stamp-1,stamp))
        self.assertEqual({'旧名字':('WAITING',None), '已领取':('WAITING',None)}, states())
        # Run the renamed station on a subsequent round, with a concurrent cross-platform failure.
        execute("INSERT INTO station_monitor_round(batch_id,round_no,status,started_at) VALUES (11,2,'RUNNING',UTC_TIMESTAMP())")
        execute("UPDATE station_monitor_round SET status='COMPLETED', finished_at=UTC_TIMESTAMP() WHERE batch_id=11 AND round_no=1")
        execute("UPDATE station_monitor_batch SET current_round=2 WHERE id=11")
        execute("UPDATE station_monitor_task SET local_task_id='origin', round_id=(SELECT id FROM station_monitor_round WHERE batch_id=11 AND round_no=1), status='FAILED', available_at=UTC_TIMESTAMP(),attempt=1 WHERE source_key='rename' AND round_no=1")
        execute("UPDATE station_monitor_task SET local_task_id='later', round_id=(SELECT id FROM station_monitor_round WHERE batch_id=11 AND round_no=2), status='RUNNING', started_at=TIMESTAMPADD(SECOND,%s,'1970-01-01'),available_at=UTC_TIMESTAMP(),attempt=1 WHERE source_key='rename' AND round_no=2",(stamp+1,))
        execute("INSERT INTO station_monitor_supplement_task(local_task_id,origin_task_id,origin_batch_id,origin_round_id,target_scope_key,status,attempt,started_at,finished_at) SELECT 'XPL-next','origin',11,round_id,%s,4,1,%s,%s FROM station_monitor_task WHERE local_task_id='origin'",(tuple(monitor.SCOPES)[0],stamp+3,stamp+4))
        self.assertEqual(('RUNNING',None), states()['旧名字'])
        execute("UPDATE station_monitor_task SET status='FAILED', finished_at=UTC_TIMESTAMP() WHERE local_task_id='later'")
        self.assertEqual(('NO_RECEIPT',None),states()['旧名字'])
        execute("UPDATE station_monitor_supplement_task SET status=2,finished_at=0 WHERE local_task_id='XPL-next'")
        self.assertEqual(('RUNNING',None),states()['旧名字'])
        execute("INSERT INTO history(source_key,received_at,task_id,device_id,price_json,pile_json,pile_busy) VALUES ('rename',%s,'XPL-next','fixture',JSON_OBJECT('priceTrendTitle','全时段统一电价','currentPrice','0.8'),JSON_ARRAY(JSON_OBJECT('status','充电中')),1),('rename',%s,'later','fixture',NULL,NULL,NULL)",(stamp+8,stamp+12))
        self.assertEqual(('RECOVERED',stamp+8),states()['旧名字'])
        stats = monitor.read_ingestion(connect, 'history')
        self.assertEqual(1,stats['queues']['AMAP']['previousCross'])
        self.assertEqual(1,stats['quality']['counts']['COMPLETE'])
        self.assertEqual(1,stats['supplement']['AMAP']['today']['stations'])


if __name__ == '__main__':
    unittest.main()
