"""Regression checks for Redis CLI decoding without requiring Docker."""
import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('fixture', Path(__file__).with_name('profile-packaged-transaction.py'))
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)


class RedisCliDecodingTest(unittest.TestCase):
    def test_info_text_is_preserved(self):
        text = '# Commandstats\ncmdstat_get:calls=1\n'
        with patch.object(fixture, 'command', return_value=SimpleNamespace(stdout=text)):
            self.assertEqual(text, fixture.redis('INFO', 'commandstats'))

    def test_structured_values_still_decode_as_json(self):
        for wire, expected, args in [
            ('[0,null,null,null]', [0,None,None,None], ['XPENDING','stream.orders','g1']),
            ('"0"', '0', ['GET','seckill:stock:970600']),
            ('["appendfsync","always"]', ['appendfsync','always'], ['CONFIG','GET','appendfsync'])
        ]:
            with self.subTest(args=args), patch.object(fixture, 'command', return_value=SimpleNamespace(stdout=wire)):
                self.assertEqual(expected, fixture.redis(*args))


class FulfillmentTimingsTest(unittest.TestCase):
    def test_stream_id_read_batches_and_preserves_order(self):
        order_ids = [str(i) for i in range(401)]
        with patch.object(fixture, 'redis', side_effect=lambda *args: list(args[3:])) as redis:
            result = fixture.read_stream_ids(order_ids)
        self.assertEqual(['seckill:request:' + order_id for order_id in order_ids], result)
        self.assertEqual([200, 200, 1], [call.args[2] for call in redis.call_args_list])

    def test_reports_missing_and_out_of_order_sent_writeback(self):
        rows = '101\t110\t112\tNULL\t130\n102\t210\t211\t245\t240'
        with patch.object(fixture, 'sql', return_value=rows), patch.object(
                fixture, 'redis', return_value=['100-0,105-0', '200-1']):
            report = fixture.fulfillment_timings(970601, {'101', '102'})
        stages = report['stages']
        self.assertEqual(10, stages['streamAdmissionToReservationInsert']['p95Ms'])
        self.assertEqual(1, stages['sentWritebackToConsumeUpdate']['missing'])
        self.assertEqual(1, stages['sentWritebackToConsumeUpdate']['negative'])
        self.assertEqual(-5, stages['sentWritebackToConsumeUpdate']['p50Ms'])
        self.assertEqual(40, stages['streamAdmissionToConsumeUpdate']['p95Ms'])


if __name__ == '__main__':
    unittest.main()
