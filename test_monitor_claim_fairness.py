"""Offline regressions for fair Amap primary/supplement dispatch across devices."""
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta
from threading import Barrier
import unittest
from unittest.mock import patch

import cross_platform_monitor as extra
import monitor_scheduler as scheduler
import test_cross_platform_monitor as fixtures


class AmapClaimFairnessTests(unittest.TestCase):
    setUp = fixtures.CrossPlatformTests.setUp
    seed = fixtures.CrossPlatformTests.seed
    sql = fixtures.CrossPlatformTests.sql
    tick = fixtures.CrossPlatformTests.tick

    def primary_tasks(self, count=4):
        self.sql("UPDATE station_monitor_task SET status='PENDING',attempt=0,lease_device_id='',lease_token='' WHERE batch_id=11")
        for index in range(1, count):
            self.sql("INSERT INTO station_monitor_task(local_task_id,batch_id,round_id,round_no,source_key,amap_poi_id,station_name,status,available_at) VALUES(?,11,110,1,?,?,?,'PENDING',?)",
                     (f'amap-{index}', f'amap-source-{index}', f'amap-poi-{index}', f'Amap station {index}', self.now))

    def supplements(self, count=4, origin_batch=10):
        conn = scheduler._conn({})
        try:
            with conn.cursor() as cursor:
                for index in range(count):
                    task_id = f'origin-{origin_batch}-{index}'
                    cursor.execute("INSERT INTO station_monitor_task(local_task_id,batch_id,round_id,round_no,source_key,amap_poi_id,station_name,status,attempt,available_at) VALUES(%s,%s,%s,1,%s,%s,%s,'COMPLETED',1,%s)",
                                   (task_id, origin_batch, origin_batch*10, f'origin-source-{origin_batch}-{index}', f'origin-poi-{index}', f'Origin station {index}', self.now))
                    cursor.execute('SELECT * FROM station_monitor_task WHERE local_task_id=%s', (task_id,))
                    extra.enqueue(cursor, cursor.fetchone(), 'NO_VALID_RESULT', self.now)
            conn.commit()
        finally:
            conn.close()

    def claim(self, device='amap-device', scope='AMAP_MIN240_647'):
        return scheduler.claim({}, {'id': device}, scope)

    def set_turn(self, kind):
        self.sql('INSERT OR REPLACE INTO station_monitor_dispatch_turn(scope_key,next_kind,updated_at) VALUES(?,?,?)',
                 ('AMAP_MIN240_647', kind, self.now))

    def turn(self):
        return self.sql("SELECT next_kind FROM station_monitor_dispatch_turn WHERE scope_key='AMAP_MIN240_647'")[0]['next_kind']

    def test_alternates_globally_across_devices_and_fresh_connections(self):
        self.primary_tasks()
        self.supplements()
        results = [self.claim(f'amap-device-{index}') for index in range(8)]
        self.assertEqual(['MONITOR_CLAIMED', 'CROSS_PLATFORM_CLAIMED']*4, [reason for _, reason in results])
        self.assertEqual(8, len({task['id'] for task, _ in results}))
        self.assertEqual('PRIMARY', self.turn())
        self.assertTrue(all(task['attempt'] == 1 for task, _ in results))

    def test_primary_turn_falls_back_to_supplement_when_primary_is_busy(self):
        self.supplements(2)
        for _ in range(2):
            task, reason = self.claim()
            self.assertEqual('CROSS_PLATFORM_CLAIMED', reason)
            self.assertTrue(task['id'].startswith(extra.PREFIX))
            self.assertEqual('PRIMARY', self.turn())

    def test_supplement_turn_falls_back_to_primary_without_idling(self):
        self.primary_tasks(3)
        self.set_turn('SUPPLEMENT')
        for _ in range(3):
            self.assertEqual('MONITOR_CLAIMED', self.claim()[1])
            self.assertEqual('SUPPLEMENT', self.turn())

    def test_delayed_primary_retry_does_not_block_supplement(self):
        self.primary_tasks(1)
        self.supplements(1)
        later = (scheduler._as_utc(self.now) + timedelta(minutes=2)).strftime('%Y-%m-%d %H:%M:%S')
        self.sql("UPDATE station_monitor_task SET attempt=1,available_at=? WHERE batch_id=11", (later,))
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])
        self.assertEqual('PENDING', self.sql("SELECT status FROM station_monitor_task WHERE local_task_id='task-11'")[0]['status'])
        self.tick(121)
        task, reason = self.claim()
        self.assertEqual('MONITOR_CLAIMED', reason)
        self.assertEqual(2, task['attempt'])

    def test_unavailable_supplement_does_not_block_primary(self):
        self.primary_tasks(2)
        self.supplements(1)
        self.sql('UPDATE station_monitor_supplement_task SET available_at=available_at+120')
        self.set_turn('SUPPLEMENT')
        self.assertEqual('MONITOR_CLAIMED', self.claim()[1])
        self.assertEqual('MONITOR_CLAIMED', self.claim()[1])
        self.tick(121)
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])

    def test_empty_poll_does_not_consume_the_turn(self):
        self.set_turn('SUPPLEMENT')
        self.assertEqual((None, 'QUEUE_EMPTY'), self.claim())
        self.assertEqual('SUPPLEMENT', self.turn())
        self.primary_tasks(1)
        self.supplements(1)
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])

    def test_supplement_is_available_without_eligible_primary_batch(self):
        self.supplements(1)
        with patch.object(scheduler, '_ensure_active_batch', side_effect=RuntimeError('NO_ELIGIBLE_MONITOR_STATIONS')):
            self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])
            self.assertEqual((None, 'ALL_BATCHES_COMPLETED'), self.claim())

    def test_supplement_is_available_after_finite_primary_batch_finishes(self):
        self.supplements(1)
        self.sql('UPDATE station_monitor_batch SET target_rounds=1 WHERE id=11')
        self.sql("UPDATE station_monitor_task SET status='COMPLETED' WHERE batch_id=11")
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])
        self.assertEqual('COMPLETED', self.sql('SELECT status FROM station_monitor_batch WHERE id=11')[0]['status'])

    def test_round_rollover_preserves_turn_and_old_round_supplements(self):
        self.primary_tasks(1)
        self.supplements(2)
        primary, reason = self.claim()
        self.assertEqual('MONITOR_CLAIMED', reason)
        self.sql("UPDATE station_monitor_task SET status='COMPLETED' WHERE local_task_id=?", (primary['id'],))
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])
        self.assertEqual(2, self.sql('SELECT current_round FROM station_monitor_batch WHERE id=11')[0]['current_round'])
        self.assertEqual('MONITOR_CLAIMED', self.claim()[1])
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])

    def test_failed_dispatch_rolls_back_both_lease_and_turn(self):
        self.primary_tasks(1)
        self.supplements(1)
        for kind in ('PRIMARY', 'SUPPLEMENT'):
            with self.subTest(kind=kind):
                self.set_turn(kind)
                original = fixtures.Cursor.execute
                def fail_after_turn_update(cursor, sql, args=()):
                    result = original(cursor, sql, args)
                    if sql.startswith('UPDATE station_monitor_dispatch_turn'):
                        raise RuntimeError('dispatch write failed')
                    return result
                with patch.object(fixtures.Cursor, 'execute', fail_after_turn_update):
                    with self.assertRaisesRegex(RuntimeError, 'dispatch write failed'):
                        self.claim()
                self.assertEqual(kind, self.turn())
                main = self.sql("SELECT status,attempt FROM station_monitor_task WHERE local_task_id='task-11'")[0]
                self.assertEqual({'status': 'PENDING', 'attempt': 0}, main)
                supplement = self.sql('SELECT status,attempt FROM station_monitor_supplement_task')[0]
                self.assertEqual({'status': extra.PENDING, 'attempt': 0}, supplement)

    def test_concurrent_devices_share_one_turn_without_duplicate_claims(self):
        self.primary_tasks(8)
        self.supplements(8)
        barrier = Barrier(8)
        def claim_at_once(index):
            barrier.wait(timeout=10)
            return self.claim(f'parallel-amap-{index}')
        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(claim_at_once, range(8)))
        self.assertEqual(4, sum(reason == 'MONITOR_CLAIMED' for _, reason in results))
        self.assertEqual(4, sum(reason == 'CROSS_PLATFORM_CLAIMED' for _, reason in results))
        self.assertEqual(8, len({task['id'] for task, _ in results}))
        self.assertEqual('PRIMARY', self.turn())

    def test_baidu_keeps_existing_supplement_priority(self):
        self.supplements(1, origin_batch=11)
        self.sql("UPDATE station_monitor_task SET status='PENDING',attempt=0 WHERE local_task_id='task-10'")
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim(scope='BAIDU_MIN240_499')[1])
        self.assertEqual('MONITOR_CLAIMED', self.claim(scope='BAIDU_MIN240_499')[1])
        self.assertFalse(self.sql('SELECT * FROM station_monitor_dispatch_turn'))


if __name__ == '__main__':
    unittest.main()
