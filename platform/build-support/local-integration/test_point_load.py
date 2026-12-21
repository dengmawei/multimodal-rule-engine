"""仅修改内存中的归档副本。负载、故障、曲线和目标任一不一致均不能签收。"""
import json
import unittest

from fixture import PLATFORM
from point_load_report import analyze, chart, events, latency, review, sustained_metrics


class LoadReportTest(unittest.TestCase):
    root = PLATFORM / "docs/point-load"

    def setUp(self):
        path = self.root / "batch-2"
        self.run = json.loads((path / "run.json").read_bytes())
        self.monitors = {k: json.loads((path / (k+".json")).read_bytes()) for k in ("backlog", "drained")}

    def test_report_reproduces(self):
        self.assertEqual(review(self.root), json.loads((self.root / "summary.json").read_bytes()))
        runs = [self.run, json.loads((self.root / "batch-16/run.json").read_bytes())]
        self.assertEqual(chart(runs), (self.root / "backlog.svg").read_text(encoding="utf-8"))
        self.assertEqual(events(runs), (self.root / "events.csv").read_text(encoding="utf-8"))
        self.assertEqual(latency(range(1, 101)), dict(p50=50, p99=99))

    def test_sustained_archive_reproduces_and_cannot_fall_back_to_burst_only(self):
        root = self.root / "sustained"
        summary = review(root)
        self.assertEqual(summary, json.loads((root / "summary.json").read_bytes()))
        runs = [json.loads((root / f"batch-{n}/run.json").read_bytes()) for n in (2, 16)]
        self.assertEqual(chart(runs), (root / "backlog.svg").read_text(encoding="utf-8"))
        self.assertEqual(events(runs), (root / "events.csv").read_text(encoding="utf-8"))
        for batch in ("2", "16"):
            self.assertEqual(summary[batch]["sustained"]["acknowledged"], 300)
        self.run["profile"] = "sustained"
        with self.assertRaisesRegex(AssertionError, "incomplete load"):
            analyze(self.run, self.monitors)

    def test_mismatched_message(self):
        self.run["records"][2]["raw"] += " "
        with self.assertRaisesRegex(AssertionError, "different workload"):
            analyze(self.run, self.monitors)

    def test_duplicate_write(self):
        self.run["receiver"].append(self.run["receiver"][-1])
        with self.assertRaisesRegex(AssertionError, "extra or missing effects"):
            analyze(self.run, self.monitors)

    def test_wrong_lookup(self):
        self.run["fault"]["lookups"][-1] = self.run["receiver"][0]["effectId"]
        with self.assertRaisesRegex(AssertionError, "unexpected lookup"):
            analyze(self.run, self.monitors)

    def test_monitor_cannot_treat_unknown_as_zero(self):
        self.monitors["backlog"]["row"]["deliveryBacklog"] = "0"
        with self.assertRaisesRegex(AssertionError, "monitor mismatch"):
            analyze(self.run, self.monitors)

    def test_premature_ack(self):
        self.run["timings"][1]["ack"] -= 1
        with self.assertRaisesRegex(AssertionError, "timing differs"):
            analyze(self.run, self.monitors)

    def test_false_catch_up(self):
        self.run["samples"][-1][-1] -= 1
        with self.assertRaisesRegex(AssertionError, "not drained"):
            analyze(self.run, self.monitors)

    def test_sustained_checks_each_window_and_peak_before_drain(self):
        rows = [dict(broker=i*200_000, ack=i*200_000+100_000) for i in range(300)]
        samples = [[0, 57, 56, 55, 55, 55], [60_000_000, 356, 356, 355, 355, 355]]
        self.assertEqual(sustained_metrics(0, rows, samples)["peakOutstanding"], 1)
        with self.assertRaisesRegex(AssertionError, "sustained backlog"):
            sustained_metrics(0, rows, [[1_100_000, 62, 57, 56, 56, 55], samples[-1]])
        for row in rows[47:50]:
            row["ack"] = 10_100_000
        with self.assertRaisesRegex(AssertionError, "sustained backlog"):
            sustained_metrics(0, rows, samples)
        rows[49]["broker"] = 10_000_000
        with self.assertRaisesRegex(AssertionError, "missed schedule"):
            sustained_metrics(0, rows, samples)


if __name__ == "__main__":
    unittest.main()
