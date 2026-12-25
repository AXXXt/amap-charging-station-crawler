"""Offline regressions for exclusive Baidu primary / AMap fallback dispatch across devices."""
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
import unittest
from unittest.mock import patch

import cross_platform_monitor as extra
import monitor_scheduler as scheduler
import test_cross_platform_monitor as fixtures


class FixedClaimTests(unittest.TestCase):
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
                    extra.enqueue(cursor, cursor.fetchone(), 'TX_GAP_2', self.now, after_tencent=True)
            conn.commit()
        finally:
            conn.close()

    def claim(self, device='amap-device', scope='AMAP_MIN240_647'):
        return scheduler.claim({}, {'id': device}, scope)

    def test_amap_never_creates_or_leases_a_primary_even_with_legacy_backlog(self):
        self.primary_tasks()
        with patch.object(scheduler, '_ensure_active_batch') as create:
            self.assertEqual((None, 'AMAP_WAITING_FOR_TENCENT'), self.claim())
            create.assert_not_called()
        self.assertEqual(4, len(self.sql("SELECT id FROM station_monitor_task WHERE status='PENDING'")))

    def test_baidu_takes_legacy_amap_primary_but_never_a_supplement(self):
        self.primary_tasks(1)
        self.supplements(1)
        conn = scheduler._conn({})
        try:
            selected = scheduler._drain_formal_batches(conn)
            self.assertEqual(11, selected)
        finally:
            conn.close()
        with patch.object(scheduler, '_ensure_active_batch', return_value=selected):
            task, reason = self.claim('baidu', 'BAIDU_MIN240_499')
            self.assertEqual(('task-11', 'MONITOR_CLAIMED'), (task['id'], reason))
            self.assertIsNone(self.claim('baidu', 'BAIDU_MIN240_499')[0])
        self.assertEqual('CROSS_PLATFORM_CLAIMED', self.claim()[1])

    def test_unmigrated_and_paused_handoffs_are_not_claimable(self):
        self.supplements(1)
        self.sql("UPDATE station_monitor_supplement_task SET reason='NO_VALID_RESULT'")
        self.assertIsNone(self.claim()[0])
        self.sql("UPDATE station_monitor_supplement_task SET reason='TX_GAP_1'")
        self.sql("UPDATE station_monitor_batch SET status='PAUSED' WHERE id=10")
        self.assertIsNone(self.claim()[0])
        self.sql("UPDATE station_monitor_batch SET status='DRAINED' WHERE id=10")
        task, reason = self.claim()
        self.assertEqual('CROSS_PLATFORM_CLAIMED', reason)
        self.assertEqual(1, task['crossPlatform']['missing'])
        self.assertIsNone(self.claim()[0])

    def test_legacy_partitions_drain_together_and_keep_last_round(self):
        self.sql("UPDATE station_monitor_task SET status='COMPLETED' WHERE batch_id=10")
        conn = scheduler._conn({})
        try:
            self.assertEqual(11, scheduler._drain_formal_batches(conn))
            self.sql("UPDATE station_monitor_task SET status='FAILED' WHERE batch_id=11")
            self.assertIsNone(scheduler._drain_formal_batches(conn))
            conn.commit()
        finally:
            conn.close()
        self.assertEqual(2, len(self.sql("SELECT id FROM station_monitor_batch WHERE status='DRAINED'")))
        self.assertEqual(2, len(self.sql("SELECT id FROM station_monitor_round WHERE status='COMPLETED'")))
        self.assertEqual(2, len(self.sql('SELECT id FROM station_monitor_task')))

    def test_failed_dispatch_rolls_back_lease(self):
        self.supplements(1)
        original = extra.claim
        def fail_after_lease(*args):
            self.assertIsNotNone(original(*args))
            raise RuntimeError('write failed')
        with patch.object(extra, 'claim', fail_after_lease), self.assertRaisesRegex(RuntimeError, 'write failed'):
            self.claim()
        self.assertEqual([{'status': extra.PENDING, 'attempt': 0}], self.sql('SELECT status,attempt FROM station_monitor_supplement_task'))

    def test_concurrent_amap_devices_only_consume_fallback_once(self):
        self.primary_tasks(8)
        self.supplements(8)
        barrier = Barrier(8)
        def claim_at_once(index):
            barrier.wait(timeout=10)
            return self.claim(f'parallel-amap-{index}')
        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(claim_at_once, range(8)))
        self.assertEqual(['CROSS_PLATFORM_CLAIMED'] * 8, [reason for _, reason in results])
        self.assertEqual(8, len({task['id'] for task, _ in results}))
        self.assertEqual(8, len(self.sql("SELECT id FROM station_monitor_task WHERE status='PENDING'")))
