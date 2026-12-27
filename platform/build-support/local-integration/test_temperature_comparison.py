"""独立构造双端时间线，特别检验每端有空洞时的共同确认。"""
import unittest

from temperature_comparison import SECOND, expected, identity, reconcile


class ComparisonTest(unittest.TestCase):
    def setUp(self):
        self.spec = dict(run="test", mode="steady", partitions=2, limit=50, planned=200, releaseNs=0,
                         A=dict(writes=4, unknown=0, queries=0), B=dict(writes=4, unknown=0, queries=0))
        self.records = []
        for i, (group, value, output) in enumerate(expected("test", False, 200)):
            for target in "AB":
                effect = identity("effect", "delivery-effect-v1", output, target, "1")
                attempt = identity("attempt", "delivery-attempt-v1", effect, "1")
                # 后一百笔分键乱序。A 的偶数和 B 的奇数恰好截止确认。
                late = i >= 100 and ((i % 2 == 1) == (target == "A"))
                self.records.append(dict(target=target, index=i, group=group, lane=i % 2, mean=value,
                                         effect=effect, receipt=f"saved-{target}-{i + 101}", attempt=attempt,
                                         operation="PUT", sendNs=i, appendNs=i + 5, ackNs=SECOND + int(late)))

    def test_intersection_includes_deadline_excludes_distinct_holes(self):
        result = reconcile(self.spec, reversed(self.records))
        for k in "AB":
            self.assertEqual(150, result[k]["deadline"])
            self.assertEqual(200, result[k]["confirmed"])
        self.assertEqual(100, result["deadlineBoth"])
        self.assertEqual(100, result["deadlineGap"])
        self.assertEqual(SECOND - 2, result["A"]["sendToAckP99Ns"])

    def test_missing_or_duplicate(self):
        for records in (self.records[:-1], self.records + self.records[:1]):
            with self.assertRaises(ValueError):
                reconcile(self.spec, records)

    def test_wrong_identity_timing_or_routing(self):
        for change in (dict(appendNs=0), dict(sendNs=1), dict(ackNs=3), dict(mean=0),
                       dict(lane=1), dict(attempt="other"), dict(effect="other"),
                       dict(receipt="saved-B-101"), dict(operation="GET")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                reconcile(self.spec, [dict(self.records[0], **change), *self.records[1:]])

    def test_same_key_receipt_reversal(self):
        first, next_key = self.records[0], self.records[200]
        first["receipt"], next_key["receipt"] = next_key["receipt"], first["receipt"]
        with self.assertRaisesRegex(ValueError, "越序"):
            reconcile(self.spec, self.records)

    def test_fault_must_be_observed(self):
        self.spec["partitions"] = 1
        for row in self.records:
            row["lane"] = 0
        for mode in ("slow", "lost"):
            self.spec["mode"] = mode
            with self.assertRaises(ValueError):
                reconcile(self.spec, self.records)


if __name__ == "__main__":
    unittest.main()
