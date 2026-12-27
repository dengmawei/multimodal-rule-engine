"""对账口径反例，全部是离线样本。"""
import unittest
from copy import deepcopy

from temperature_report import batch_progress, batch_reconcile, check_curve, expected, p99, profile, reconcile, timings


class TemperatureReportTest(unittest.TestCase):
    def setUp(self):
        self.start = dict(run="run-833de0ad-c9d2-4c34-9fd3-7180248f3026", scenario="steady",
                          seconds=1, cooldown=1)
        self.end = {"committed": 100}
        self.rows = []
        for target, suffix in zip("AB", [
                "172ae6cdd13619532acf6371665feff2c57eac95a8bad3890f9feed75c0037c9",
                "203ac60ebb8bd80f5afb4ce144019a5ad5b472bfc53af7d851ca19f51e16253b"]):
            self.end[target] = dict(effects=1, confirmed=1, pending=99, gap=4999, held=0, unknown=0)
            self.rows.append(dict(target=target, effect="effect-" + suffix, receipt=f"saved-{target}-101",
                                  index=0, group="G0", mean=36.67, sendUs=10, commitUs=20,
                                  ackUs=30 if target == "A" else 1100000))
        self.curve = [dict(timeUs=at, phase=phase, issued=sent, broker=sent, committed=done, A=a, B=b, heapBytes=1)
                      for at, phase, sent, done, a, b in [
                          (0, "load", 0, 0, 0, 0), (1000000, "deadline", 5000, 100, 1, 0),
                          (2000000, "cooldown", 5000, 100, 1, 1), (2000010, "final", 5000, 100, 1, 1)]]

    def test_ack_after_deadline_does_not_count_in_window(self):
        result = reconcile(self.rows, self.start, self.end, 5000)
        self.assertEqual(1, result["A"]["deadlineAck"])
        self.assertEqual(0, result["B"]["deadlineAck"])
        self.assertEqual(1099990, result["B"]["sendToAckP99Us"])
        self.assertEqual(4900, check_curve(self.curve, self.start, self.end, 5000)["peakBrokerMinusCommit"])

    def test_parallel_receipt_numbers_may_swap_but_cannot_repeat(self):
        data = deepcopy(self.rows)
        end = deepcopy(self.end)
        for row in data:
            row["receipt"] = f"saved-{row['target']}-102"
            end[row["target"]].update(effects=2, confirmed=2, pending=98, gap=4998)
        from temperature_report import identity
        group, mean, output = list(expected(self.start["run"], False, 2))[1]
        for row in self.rows:
            data.append(dict(row, index=1, mean=mean, group=group,
                             effect=identity("effect", "delivery-effect-v1", output, row["target"], "1")))
        self.assertEqual(2, batch_reconcile(data, self.start, end, 5000)["A"]["deadlineAck"])
        for field, value in [("receipt", "saved-B-102"), ("effect", "invalid"), ("commitUs", 21)]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                batch_reconcile([*data[:-1], dict(data[-1], **{field: value})], self.start, end, 5000)

    def test_drain_requires_both_complete_prefixes(self):
        targets = batch_reconcile(self.rows, self.start, self.end, 5000)
        progress = batch_progress(targets, self.start, self.end, 5000)
        self.assertEqual((0, 4999, None), (progress["deadlineBoth"], progress["finalGap"],
                                        progress["drainAfterLastSendUs"]))
        complete = batch_progress(targets, self.start, dict(lastSendUs=10), 1)
        self.assertEqual(1099990, complete["drainAfterLastSendUs"])
        self.assertEqual(0, complete["deadlinePerSecond"])

    def test_measured_transactions_exclude_warmup_and_grants(self):
        targets = batch_reconcile(self.rows, self.start, self.end, 5000)
        end = dict(self.end, deadlineReceived=5000, deadlineCommitted=100,
                   costs=dict(computeRecords=1, computeTransactions=1, deliveryRecords=4, deliveryTransactions=4))
        hot = dict(self.start, scenario="hot")
        batch_progress(targets, hot, end, 5000)
        for field in end["costs"]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                batch_progress(targets, hot, dict(end, costs=dict(end["costs"], **{field: 2})), 5000)

    def test_one_combined_transaction_must_match_each_join(self):
        targets = {k: dict(confirmed=200, deadlineAck=100) for k in "AB"}
        costs = dict(computeRecords=2, computeTransactions=2, deliveryRecords=800,
                     deliveryTransactions=6, joinedA=1, joinedB=1)
        end = dict(committed=200, deadlineReceived=5000, deadlineCommitted=100, costs=costs)
        self.assertEqual(100, batch_progress(targets, self.start, end, 5000)["deadlineBoth"])
        for a, b in [(2, 0), (1, 0), (0, 0)]:
            with self.subTest(a=a, b=b), self.assertRaises(ValueError):
                batch_progress(targets, self.start, dict(end, costs=dict(costs, joinedA=a, joinedB=b)), 5000)

    def test_duplicate_and_missing_receipts(self):
        for bad in [self.rows[:1], self.rows * 2]:
            with self.assertRaises(ValueError):
                reconcile(bad, self.start, self.end, 5000)

    def test_wrong_group_mean_attempt_or_effect(self):
        for k, v in dict(group="G1", mean=36.68, receipt="saved-B-102", effect=self.rows[0]["effect"],
                         index=1, ackUs=9).items():
            rows = deepcopy(self.rows)
            rows[1][k] = v
            with self.subTest(k=k), self.assertRaises(ValueError):
                reconcile(rows, self.start, self.end, 5000)

    def test_unknown_or_mismatched_totals(self):
        for k in ["pending", "held", "effects", "gap", "unknown", "confirmed"]:
            end = deepcopy(self.end)
            end["B"][k] += 1
            with self.subTest(k=k), self.assertRaises(ValueError):
                reconcile(self.rows, self.start, end, 5000)

    def test_curve_holes_and_regression(self):
        for bad in (self.curve[1:], self.curve[:-1], self.curve[:2] + [dict(self.curve[2], A=0)] + self.curve[-1:]):
            with self.assertRaises(ValueError):
                check_curve(bad, self.start, self.end, 5000)

    def test_warmup_and_extra_cost(self):
        batches = [dict(phase="warm" if i < 100 else "measure", rows=100, nextPosition=(i + 1) * 100,
                        computeUs=100 if i < 100 else 1, commitUs=2, extraUs=0, deliveryUs=3,
                        pending=0 if i < 100 else 99) for i in range(101)]
        self.assertEqual("deliveryUs", timings(batches, self.start, self.end)["limitingStage"])
        with self.assertRaises(ValueError):
            timings(batches, dict(self.start, scenario="trial"), self.end)

    def test_hot_group_keeps_updating_members(self):
        hot = list(expected("run", True, 101))
        self.assertEqual({"G0"}, {r[0] for r in hot})
        self.assertNotEqual(hot[0][1], hot[-1][1])
        self.assertEqual(99, p99(range(1, 101)))
        self.assertIsNone(p99([]))

    def test_phase_clock_and_transaction_cross_check(self):
        start = dict(seconds=1, rate=100)
        end = dict(committed=100, costs=dict(computeKafkaNs=20, computeRecheckNs=3))
        source = dict(first=0, plannedNs=0, firstSendNs=1, lastSendNs=990000001,
                      lastCallbackNs=990000009)
        batch = dict(first=0, fetchedNs=990000004, savedNs=990000100, rotationNs=0, drainNs=0,
                     writeNs=25, kafkaNs=20, recheckNs=3)
        # 取数比生产者收到回调早 5 ns，仍以实际发送至取齐的 3 ns 计。
        result = profile([source], iter([batch]), start, end)
        self.assertEqual(3, result["lastToFetchNs"]["max"])
        for bad in ([], [batch, batch], [dict(batch, first=100)], [dict(batch, kafkaNs=19)],
                    [dict(batch, drainNs=1)], [dict(batch, writeNs=22)], [dict(batch, fetchedNs=0)]):
            with self.assertRaises(ValueError):
                profile([source], iter(bad), start, end)
        with self.assertRaises(ValueError):
            profile([dict(source, lastCallbackNs=1)], iter([batch]), start, end)


if __name__ == "__main__":
    unittest.main()
