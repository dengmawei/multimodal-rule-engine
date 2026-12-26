"""历史归档回归、缺件和时标反例。无需访问服务或共享资源。"""
import csv
import json
import tempfile
import unittest
from pathlib import Path

from capacity_baseline import Attempt, Expected, HOUR, SECOND, account, budgets, history
from capacity_calibration import payload, schedule


class BaselineTest(unittest.TestCase):
    def test_hour(self):
        report = history()
        self.assertEqual(report["exact"], dict(
            planned=18000000, source=17999946, committed=17993500,
            ack={"A": 17993500, "B": 17993400}, both=17993400,
            gap=6600, beforeSource=54, beforeCommit=6446, afterCommit=100,
            rate=4998.17, passed=False))
        self.assertEqual(report["sampledDeadline"]["B"], "17993458")
        self.assertEqual(report["loadPoints"], 3600)
        self.assertEqual(report["peak"], dict(timeUs=1593000231, source=7964950, committed=7908300,
                                             A=7908200, B=7908100, gap=56850,
                                             beforeCommit=56650, afterCommit=200))
        self.assertEqual(report["finalGap"], 0)
        self.assertEqual(report["drainAfterLastSendUs"], 1224746)
        self.assertEqual(report["reportedBSendToAckP99Us"], 10526406)
        self.assertFalse(report["individuallyRechecked"])

    def test_sample_not_original(self):
        with self.assertRaisesRegex(ValueError, "回执原件"):
            history(receipts=HOUR / "sample.csv")

    def test_phase_and_clock(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / "summary.json").write_bytes((HOUR / "summary.json").read_bytes())
            with (HOUR / "curve.csv").open() as data:
                rows = list(csv.reader(data))
            for col, value, reason in ((1, "cooldown", "计量阶段"), (0, "1", "采样时序")):
                old = rows[100][col]
                rows[100][col] = value
                with (folder / "curve.csv").open("w", newline="") as data:
                    csv.writer(data).writerows(rows)
                with self.assertRaisesRegex(ValueError, reason):
                    history(folder)
                rows[100][col] = old

    def test_formulas_and_burst(self):
        self.assertEqual(budgets(), dict(
            inputsPerHour=18000000, temperature=18000000,
            mixed=dict(pressure=18000000, snapshot=72000, energy=600000),
            mixedTotal=18672000, minutePeak=15100, legacyResponsibilities=36000000))
        for mode in ("source-single", "source-mixed"):
            frame = payload(mode, "input", 123)
            self.assertEqual(len(frame), 1000)
            self.assertEqual(len(json.loads(frame)["properties"]), 4 if mode.endswith("mixed") else 1)
        plan = list(schedule("target-mixed", 62))
        self.assertEqual(sum(n for _, _, _, n, t in plan if t // SECOND == 60), 15100)
        self.assertEqual(sum(n for _, b, _, n, t in plan if b != "pressure" and t == 60 * SECOND), 10100)

    def test_holes_and_missing_receipt(self):
        events = [Expected(t, "pressure", i, (0, 100)) for t in "AB" for i in "12"]
        attempts = [Attempt("A", "pressure", "1", 110, 120), Attempt("B", "pressure", "2", 110, 120)]
        report = account(iter(events), attempts, error_ns=0)
        for target in "AB":
            stats = report[target, "pressure"]
            self.assertEqual(stats["unconfirmed"], 1)
            self.assertEqual(stats["onTimeFraction"], 0.5)
            self.assertEqual(stats["confirmedP99Ns"], 20)
        with self.assertRaisesRegex(ValueError, "重复确认"):
            account(events, attempts * 2, error_ns=0)

    def test_retry_does_not_reset_clock(self):
        rows = [Attempt("A", "temperature", "1", 1, None, True),
                Attempt("A", "temperature", "1", SECOND, SECOND + 1)]
        stats = account([Expected("A", "temperature", "1", (0,))], rows, error_ns=0)["A", "temperature"]
        self.assertEqual((stats["retries"], stats["timeouts"], stats["onTime"]), (1, 1, 0))

    def test_due_and_external(self):
        for due, external in [(10, 30), (30, 10)]:
            for branch, limit in [("snapshot", 1), ("energy", 5)]:
                expected = [Expected("T", branch, "k", due=due, external=external)]
                attempts = [Attempt("T", branch, "k", 40, 30 + limit * SECOND)]
                stats = account(expected, attempts, error_ns=0)["T", branch]
                self.assertEqual(stats["onTime"], 1)
                self.assertEqual(stats["fromDueNs"], [30 + limit * SECOND - due])
                for error in [None, 100]:
                    stats = account(expected, attempts, error_ns=error)["T", branch]
                    self.assertEqual((stats["uncertain"], stats["onTime"]), (1, 0))

    def test_clock_reversal(self):
        with self.assertRaisesRegex(ValueError, "时钟倒退"):
            account([Expected("A", "pressure", "x", (10, 20))],
                    [Attempt("A", "pressure", "x", 50, 49)], error_ns=1)


if __name__ == "__main__":
    unittest.main()
