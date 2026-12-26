"""构造的最小账本只验证拒绝语义，不计作网络或容量结果。"""
import unittest
from unittest.mock import patch

import mixed_capacity
from mixed_report import phase, proof_ids, target, windows


class MixedReportTest(unittest.TestCase):
    def setUp(self):
        self.start = dict(seconds=6, rate=5000, profile="MIXED", cooldown=3, source="fixture")
        b = dict(effects=3, confirmed=3, unknown=0, queries=1, pending=17, gap=29997)
        self.end = dict(accepted=30000, committed=20, B=b)
        self.rows = [dict(offset=i, pump=2 if not i else 1, dp=50+i, sendUs=0, commitUs=100,
                          beginUs=200+i*2000000, endUs=300+i*2000000+200000*(i == 1),
                          method="PUT", state="UNKNOWN" if i == 1 else "ACKNOWLEDGED",
                          receipt=f"saved-B-{i+1}", delayMs=200*(i == 1))
                     for i in range(3)]
        for row in self.rows:
            row["effect"], row["attempt"] = proof_ids("fixture", row["offset"], row["pump"], "B")
        self.rows.insert(2, self.rows[1] | dict(method="GET", state="ACKNOWLEDGED", beginUs=2300000, endUs=2500000))

    def account(self):
        return target(self.start, self.end, "B", self.rows, [100])

    def test_boundaries(self):
        self.assertEqual([phase(self.start, t) for t in (1999999, 2000000, 4000000, 6000000)],
                         ["normal", "slow", "recovery", "cooldown"])
        with self.assertRaises(ValueError):
            windows(self.start | dict(rate=4999))

    def test_effect_once(self):
        slow = self.account()["slow"]
        self.assertEqual([slow[k] for k in ("puts", "unknown", "queries", "confirmed")], [1] * 4)

    def test_reject_wrong_proof(self):
        for change in (dict(method="PUT"), dict(attempt="new"), dict(receipt="saved-A-2"), dict(effect="other"),
                       dict(dp=15), dict(offset=21), dict(delayMs=0), dict(endUs=2300001)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                target(self.start, self.end, "B", self.rows[:2] + [self.rows[2] | change] + self.rows[3:], [100])

    def test_unresolved(self):
        del self.rows[2]
        with self.assertRaises(ValueError):
            self.account()

    def test_missing_stage(self):
        self.rows.pop()
        self.end["B"].update(effects=2, confirmed=2, pending=18, gap=29998)
        with self.assertRaisesRegex(ValueError, "stage"):
            self.account()

    def test_wrong_gap(self):
        self.end["B"]["gap"] = 0
        with self.assertRaisesRegex(ValueError, "balance"):
            self.account()

    def test_archive_conflict(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        with TemporaryDirectory() as td, patch.object(mixed_capacity, "sql", return_value="plant-a\ts\t0\t0\te30=\n"):
            root = Path(td)
            (root / "start.json").write_text('{"source":"s"}')
            (root / "end.json").write_text('{"raw":1,"accepted":1}')
            with self.assertRaisesRegex(ValueError, "archive mismatch"):
                mixed_capacity.verify_archive(1, "db", root, True)


if __name__ == "__main__":
    unittest.main()
