import unittest
from unittest.mock import patch

from feed_clock import check_send, wait_until


class FeedClockTest(unittest.TestCase):
    def test_wall_lags_and_frozen_schedule(self):
        origin = [100, 0]
        row = dict(index=2, tick=500000000, due=600)
        facts = dict(originClock=origin)
        with patch("feed_clock.stamp", side_effect=[[599, 500000000], [600, 501000000]]), \
                patch("feed_clock.time.sleep") as sleep:
            wait_until(facts, origin, row)
            sleep.assert_called_once()
        self.assertEqual(check_send(origin, origin, row, 500, 600), [600, 501000000])
        for mutation in [dict(sentMillis=599), dict(sentNs=499999999), dict(due=599), dict(sentNs=601000000)]:
            with self.assertRaises(ValueError):
                check_send(origin, origin, row | mutation, 500, 600)
        with self.assertRaises(ValueError):
            check_send(origin, origin, row, 500, 599)
        with patch("feed_clock.stamp", return_value=[600, 700000000]), self.assertRaises(ValueError):
            wait_until(facts, origin, row)
        self.assertEqual(facts["feedRejected"]["index"], 2)
