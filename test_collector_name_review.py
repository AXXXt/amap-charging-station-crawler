"""Offline resolver/HTTP regressions, plus a disposable MySQL transaction check when enabled."""
import os
import unittest
from contextlib import closing
from unittest.mock import Mock, patch

from fastapi import FastAPI
from fastapi.testclient import TestClient
import pymysql
import requests

import api_server as api
import collector_map_names as maps
import collector_monitor as monitor
import collector_name_review as review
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
            latest.assert_called_with(api._henan_mysql_conn, 2, params['jobId'], True)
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
        execute('CREATE TABLE station_monitor_batch (id INT PRIMARY KEY, scope_key VARCHAR(50), status VARCHAR(16),current_round INT) ENGINE=InnoDB')
        execute('CREATE TABLE station_monitor_batch_station (batch_id INT, source_key CHAR(64), station_name VARCHAR(512),sequence_no INT, PRIMARY KEY(batch_id,source_key)) ENGINE=InnoDB')
        execute('CREATE TABLE station_monitor_task (batch_id INT, round_no INT,source_key CHAR(64), station_name VARCHAR(512),status VARCHAR(16), updated_at DATETIME) ENGINE=InnoDB')
        execute('CREATE TABLE history (source_key CHAR(64),received_at BIGINT, INDEX(source_key,received_at)) ENGINE=InnoDB')
        execute("INSERT INTO station_monitor_batch VALUES (10,%s,'ACTIVE',2),(11,%s,'ACTIVE',1)",tuple(monitor.SCOPES))
        execute("INSERT INTO station_monitor_batch_station VALUES (10,'entry','刚入库',1),(11,'rename','旧名字',2),(11,'claimed','已领取',3),(11,'failure','接口异常',4)")
        execute("INSERT INTO station_monitor_task VALUES (11,2,'rename','前轮行','DONE',NULL),(11,1,'rename','旧名字','PENDING',NULL),(11,1,'claimed','已领取','RUNNING',NULL)")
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

        def rebuilt_name(platform):
            roster = {"scope": {"collector": platform, "count": 1, "stations": [
                {"source_key": "rename", "source_station_id": "poi1", "station_name": "旧名字"}]}}
            with patch.object(scopes, 'load_scopes', return_value=roster), closing(connect()) as conn:
                return scopes.candidate_rows(conn, 'scope')[0]['matched_station_name']

        self.assertEqual('旧名字', rebuilt_name('AMAP'))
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
                        execute('INSERT INTO history VALUES (%s, UNIX_TIMESTAMP())',('entry',))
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
            self.assertEqual('新旧名字', rebuilt_name('AMAP'))
            self.assertEqual('旧名字', rebuilt_name('BAIDU'))
            self.assertEqual(2,invalidate.call_count)
            with self.assertRaisesRegex(review.ReviewConflict,'LIST_CHANGED'):
                review.submit(connect,'history',version,'c'*32,queue,invalidate)
            with closing(connect()) as c, c.cursor() as cur:
                _,v=review.eligible_list(cur,'history')
            review.submit(connect,'history',v,'d'*32,queue,invalidate)
            queue.add_task.call_args.args[1].close()  # simulate process death before the worker starts
            self.assertTrue(review.latest(connect,1)['interrupted'])
            self.assertEqual({'SKIPPED':3},review.latest(connect,1)['counts'])
            empty = review.latest(connect, 5, 'd' * 32, changed_only=True)
            self.assertEqual((0, 1, [], True), (empty['matched'], empty['pages'], empty['items'], empty['interrupted']))
            self.assertIsNone(review.latest(connect, 1, 'f' * 32))
            original = review.latest(connect, 1, job, changed_only=True)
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
            pages = [review.latest(connect, p, paged_job, changed_only=True) for p in (1, 200)]
            self.assertEqual([50, 4], [len(p['items']) for p in pages])
            self.assertEqual([1, 2], [p['page'] for p in pages])
            self.assertEqual(54, len({i['before'] for p in pages for i in p['items']}))
            self.assertEqual({'AMAP','BAIDU'}, {i['platform'] for p in pages for i in p['items']})
            self.assertTrue(all(i['status'] == 'CHANGED' for p in pages for i in p['items']))
            self.assertEqual((54, 81), (pages[0]['matched'], pages[0]['total']))


if __name__ == '__main__':
    unittest.main()
