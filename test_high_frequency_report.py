"""Pure offline checks for archive boundaries, report statistics and external calls."""
import json
import os
import unittest
from unittest.mock import patch

import requests

import high_frequency as hf
import high_frequency_history as history
import high_frequency_report as reports


class RoundTests(unittest.TestCase):
    def test_bounded_archive_excludes_private_or_withdrawn_fields(self):
        state = dict(number=0, jobs={})
        for i in range(16):
            hf._open(state, {'A': {'name': 'test', 'poiId': 'A'}}, 1000+i)
            state['jobs']['A'].update(stage=None, status='STOPPED', receipts={'sensitive': True}, lease={'secret': 1})
            state['jobs']['B'] = {'withdrawn': True}
            state.update(finishedAt=1001+i, stopped=True)
        self.assertEqual(list(range(15, 15-history.LIMIT, -1)), [r['number'] for r in state['history']])
        self.assertTrue(all(r['stopped'] and list(r['jobs']) == ['A'] for r in state['history']))
        for key in ('history', 'lease', 'receipts', 'station', 'secret'):
            self.assertNotIn(key, json.dumps(state['history']))

    def test_tariff_range_valid_periods_and_confirmed_uniform_only(self):
        price = history.tariff({'fastPrices': [{'time': '00:00-08:00', 'totalPrice': '￥0.55'},
                                  {'time': '08:00-24:00', 'elecFee': '0.7', 'serviceFee': '0.2'},
                                  {'time': '当前时段', 'totalPrice': '99'}],
                                  'priceScheduleMode': 'REUSED'}, 'AMAP', 54)
        self.assertEqual((0.55, 0.9, True), (price['low'], price['high'], price['reused']))
        self.assertNotIn('low', history.tariff({'currentPrice': 6}, 'AMAP', 54))
        self.assertEqual(0.0, history.tariff({'currentPrice': '0', 'uniformPriceConfirmed': True}, 'BAIDU', 1)['low'])

    def test_period_uses_round_start_beijing_not_upload_time_and_rejects_ambiguous_rows(self):
        start = 20000 * 86400  # 08:00 Beijing
        schedule = [{'time': '22:00–08:00', 'totalPrice': '0.55'},
                    {'time': '08：00至22：00', 'elecFee': '￥ 0.605元/度', 'serviceFee': '0/kWh'},
                    {'time': '当前时段', 'totalPrice': '99'}]
        before = history.tariff({'fastPrices': schedule}, 'BAIDU', start+60, start-1)
        after = history.tariff({'fastPrices': schedule}, 'BAIDU', start+60, start)
        self.assertEqual(0.55, before['rates']['快充']['totalPrice'])
        self.assertEqual({'period': '08:00–22:00', 'totalPrice': 0.605, 'elecFee': 0.605, 'serviceFee': 0},
                         after['rates']['快充'])
        self.assertNotIn('swing', after)
        conflict = history.tariff({'fastPrices': schedule + [dict(time='全天', totalPrice='1.2')]}, 'BAIDU', start)
        self.assertTrue(conflict['ambiguous'])
        self.assertNotIn('rates', conflict)
        self.assertNotIn('rates', history.tariff({'fastPrices': schedule}, 'BAIDU', start+86400, start))

    def test_station_spread_day_spread_and_round_delta_have_separate_drivers(self):
        start = 20000 * 86400 + 7200
        def job(service, stamp, center='A', platform='BAIDU'):
            periods = [dict(time='00:00-08:00', elecFee='0.30', serviceFee=service, totalPrice=round(0.3+service, 2)),
                       dict(time='08:00-24:00', elecFee='0.60', serviceFee=service, totalPrice=round(0.6+service, 2))]
            return dict(status='COMPLETE', centerIds=[center], tariff=history.tariff({'fastPrices': periods}, platform, stamp))
        old = dict(jobs={'A': job(.20, start-1800)})
        current = dict(startedAt=start, jobs={'A': job(.26, start), 'B': job(.16, start),
                                             'C': job(.02, start, center='other'), 'D': job(.55, start, platform='AMAP')})
        pricing, stats = reports._pricing(current, old, [], dict(A='站甲', B='站乙', C='异地站', D='高德站'))
        self.assertEqual(0.10, stats['同区域同端同类型最大站间总价差'])
        self.assertEqual('服务费', stats['最大站间价差主因'])
        self.assertEqual(0.30, stats['完整价表最大单站日内时段差'])
        self.assertEqual('电费', stats['日内最大价差主因'])
        self.assertEqual(0.06, stats['最大单条总价变化（有符号）'])
        self.assertEqual('服务费', stats['最大变化主因'])
        self.assertIn('「站甲」比「站乙」总价高 0.10', pricing['summary'])
        self.assertIn('08:00–24:00 比 00:00–08:00 总价高 0.30', pricing['summary'])
        self.assertIn('总价高 0.06，电费持平、服务费高 0.06', pricing['rows'][0]['change'])
        self.assertNotIn('站甲', str(stats))
        self.assertNotIn('other', str(stats))

    def test_reuse_cross_period_and_missing_components_never_invent_a_change(self):
        start = 20000 * 86400
        periods = [dict(time='00:00-08:00', elecFee=.3, serviceFee=.1, totalPrice=.4),
                   dict(time='08:00-24:00', elecFee=.6, serviceFee=.1, totalPrice=.7)]
        def price(stamp, rows=periods):
            return history.tariff({'fastPrices': rows}, 'BAIDU', stamp)
        current = dict(startedAt=start, jobs={'A': dict(tariff=price(start)),
            'B': dict(tariff=dict(price(start), reused=True)),
            'C': dict(tariff=price(start, [dict(time='全天', totalPrice=1.2)])),
            'D': dict(tariff=price(start, [dict(time='全天', totalPrice=1.1, elecFee=.5, serviceFee=.9)]))})
        old = dict(jobs={'A': dict(tariff=price(start-1)), 'B': dict(tariff=price(start, periods))})
        pricing, stats = reports._pricing(current, old, [], {})
        self.assertNotIn('上轮同站同端同类型同时段对比', stats)
        self.assertEqual([.1, .1], stats['服务费范围'])
        a, b, c, d = pricing['rows']
        self.assertIn('时段不同', a['change'])
        self.assertIn('本轮复用', b['change'])
        self.assertIsNone(c['serviceFee'])
        self.assertEqual('分项与总价不符', d['issue'])
        self.assertIn('不推算', pricing['summary'])
        self.assertEqual('无法归因', reports._difference(c, d)[2])

    def test_equal_totals_can_hide_a_change_in_service_fee_and_tencent_types_are_not_merged(self):
        def job(stamp, elec, service):
            rows = [dict(time='全天', totalPrice=.9, elecFee=elec, serviceFee=service)]
            payload = dict(fastPrices=rows, tencentPriceGroups={'超充价格': rows})
            return dict(tariff=history.tariff(payload, 'TENCENT', stamp))
        pricing, stats = reports._pricing(dict(startedAt=900, jobs={'a': job(900, .8, .1)}),
                                           dict(jobs={'a': job(500, .7, .2)}), [], {})
        row, = pricing['rows']
        self.assertEqual('超充', row['kind'])
        self.assertIn('电费高 0.10、服务费低 0.10', row['change'])
        self.assertIn('反向变化', pricing['summary'])
        self.assertEqual(1, stats['总价持平且分项变动相抵条数'])

    def test_valid_zero_idle_and_same_station_capacity_only(self):
        current = dict(jobs={
            'A': dict(status='PARTIAL', piles=dict(idle=0, total=10, platform='TENCENT')),
            'B': dict(status='COMPLETE', piles=dict(idle=5, total=12), tariff=dict(low=0.5, high=1.2, reused=True)),
            'C': dict(status='PENDING', stage='AMAP'), 'D': dict(status='STOPPED')})
        previous = dict(jobs={'A': dict(piles=dict(idle=3, total=10)), 'B': dict(piles=dict(idle=8, total=15))})
        _, facts, text = reports._summary(current, previous, dict(A='第一站', B='第二站'))
        self.assertEqual(1, facts['处理结束仍缺项站数'])
        self.assertEqual(1, facts['与上轮同站同容量站数'])
        self.assertEqual(-3, facts['可比站空闲枪数净变化'])
        self.assertIn('空闲 5 / 22', text)
        self.assertIn('第一站（缺分时电价）', text)
        self.assertNotIn('第一站', str(facts))

    def test_server_controls_model_and_only_aggregates_leave_the_service(self):
        station = dict(name='private-station', poiId='private-id', address='private-address')
        data = dict(round=dict(number=11, startedAt=1234, jobs={'private-id': dict(status='PARTIAL', attempts=['private-log'],
                        tariff=history.tariff({'fastPrices': [dict(time='全天', elecFee=.4, serviceFee=.2)]}, 'BAIDU', 1244))}),
                    checkedAt=1478, centers=[dict(competitors=[station], excluded=[])])
        params = reports.ReportRequest(number=11, startedAt=1234)
        with patch.dict(os.environ, HF_REPORT_API_KEY='test-secret'), patch.object(reports, '_cache', {}), \
                patch.object(reports.requests, 'post') as post:
            post.return_value.status_code = 200
            post.return_value.json.return_value = {'choices': [{'message': {'content': '核实数据。'}}]}
            result = reports.generate(data, params)
            self.assertEqual('核实数据。', result['analysis'])
            self.assertEqual(result, reports.generate(data, params))
            post.assert_called_once()
            args, kwargs = post.call_args
            self.assertEqual(('https://vip.moma.cmecloud.cn/v1/chat/completions',), args)
            self.assertEqual('deepseek-v4.1-flash-1017', kwargs['json']['model'])
            self.assertFalse(kwargs['allow_redirects'])
            self.assertEqual('Bearer test-secret', kwargs['headers']['Authorization'])
            self.assertNotIn('private-', str(kwargs['json']))
            self.assertIn('服务费范围', kwargs['json']['messages'][1]['content'])
            self.assertIn('电费 0.40，服务费 0.20，总价 0.60', result['pricing']['summary'])
            self.assertNotIn('test-secret', str(result))
            self.assertIn('private-station', result['summary'])

    def test_model_failure_never_returns_a_secret_or_implies_ai_success(self):
        with patch.dict(os.environ, HF_REPORT_API_KEY='test-secret'), patch.object(reports, '_cache', {}), \
                patch.object(reports.requests, 'post') as post:
            post.return_value.status_code = 200
            post.return_value.json.return_value = {'choices': [{'message': {'content': 'test-secret'}}]}
            self.assertEqual('', reports._interpret({})[0])
            post.return_value.json.return_value = {'choices': []}
            self.assertEqual('', reports._interpret({})[0])
            post.side_effect = requests.Timeout('test-secret')
            text, notice = reports._interpret({})
            self.assertFalse(text)
            self.assertIn('本地统计', notice)
            self.assertNotIn('test-secret', notice)


if __name__ == '__main__':
    unittest.main()
