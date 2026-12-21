"""仅修改内存中的归档副本。负载、故障、曲线和目标任一不一致均不能签收。"""
import json
import unittest

from fixture import PLATFORM
from point_load_report import analyze, chart, events, latency, review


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


if __name__ == "__main__":
    unittest.main()
