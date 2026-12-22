"""用小样本检验边界，复核阶梯负载和两轮调度短测归档。"""
import gzip
import json
import unittest

from fixture import PLATFORM
from point_staircase import SECOND, SHORT_PLAN, overload
from point_staircase_report import analyze, backlog, report, timeline


class Measurements(unittest.TestCase):
    def test_missing_first_member_and_different_queues(self):
        self.assertEqual((0, 0, 0), backlog([0, 1, 1, 1, 0, 0]))
        self.assertEqual((11, 4, 2), backlog([0, 22, 11, 7, 5, 4]))

    def test_strict_boundary_and_drain_do_not_hide_growth(self):
        phase = dict(start=0, seconds=30, rate=10)
        rows = [[9*SECOND, 90, 90, 90, 89, 89], [10*SECOND, 100, 90, 90, 89, 89],
                [29*SECOND, 290, 279, 279, 278, 278], [30*SECOND, 300, 300, 300, 299, 299]]
        self.assertTrue(overload(rows, phase))
        rows[2][1] -= 1
        self.assertFalse(overload(rows, phase))

    def trace(self):
        commit = dict(candidate=True)
        reserve = dict(candidate=None, delivery=dict(reply=None))
        ack = dict(candidate=None, delivery=dict(reply=dict(finding="APPLIED")))
        return dict(records=[{}, {}], entries=[dict(grant=True), commit, commit, reserve, ack],
                    producer=[[1, 2], [5, 6]], batch=2, batches=[[7, 0, 2]],
                    samples=[[3, 1, 0, 0, 0, 0], [7, 2, 2, 1, 0, 0], [9, 2, 2, 2, 1, 1]])

    def test_same_sample_does_not_require_positive_stage_delay(self):
        self.assertEqual([[1, 2, 7, 7], [5, 6, 7, 9, 9, 9]], timeline(self.trace()))

    def test_wrong_reader_offset_size_or_time(self):
        for batch in [[7, 1, 2], [7, 0, 3], [9, 0, 2]]:
            with self.subTest(batch=batch), self.assertRaises(AssertionError):
                timeline(self.trace() | dict(batches=[batch]))

    def test_early_confirmation(self):
        data = self.trace()
        data["samples"][1][-1] = 1
        with self.assertRaises(AssertionError):
            timeline(data)

    def test_commit_cannot_be_moved_to_next_poll(self):
        data = self.trace()
        data["samples"][1][3] = 2
        data["entries"][2], data["entries"][3] = data["entries"][3], data["entries"][2]
        with self.assertRaises(AssertionError):
            timeline(data)


class Archive(unittest.TestCase):
    root = PLATFORM / "docs/point-load/staircase/data"

    def test_both_runs(self):
        report(self.root)

    def test_old_minute_not_accepted(self):
        old = PLATFORM / "docs/point-load/sustained/batch-2/run.json"
        with self.assertRaisesRegex(AssertionError, "wrong profile"):
            analyze(json.loads(old.read_bytes()), 2)

    def test_wrong_rate_and_duration(self):
        with gzip.open(self.root / "batch-2/run.json.gz", "rb") as fp:
            proof = json.load(fp)
        proof["periods"][1].update(seconds=60, rate=50)
        with self.assertRaisesRegex(AssertionError, "wrong phase"):
            analyze(proof, 2)


class Scheduling(unittest.TestCase):
    root = PLATFORM / "docs/point-load/scheduling"

    def test_pair(self):
        runs = []
        environments = []
        for name, commit in (("before", "c212a9482c0f002c477b5296e0e5bbd645b948e6"),
                             ("after", "274f69fd7311201f4845d3b759cbc5ed24427427")):
            report(self.root / name, short_commit=commit)
            environments.append(json.loads((self.root / name / "environment.json").read_bytes()))
            with gzip.open(self.root / name / "batch-2/run.json.gz", "rb") as stream:
                runs.append(json.load(stream))
        # 两次独立构建的服务 JAR 各有摘要，输入生成器、探针、算子包及 UI 必须一致。
        for key in ("driver", "probe", "loopback"):
            self.assertEqual(environments[0][key], environments[1][key])
        assets = [{k: v for k, v in env["artifacts"].items() if not k.endswith(".jar")} for env in environments]
        self.assertTrue(assets[0])
        self.assertEqual(*assets)
        before, after = runs
        for key in ("operation", "graph", "sourceInstance", "topic"):
            self.assertNotEqual(before[key], after[key])
        self.assertEqual([r["raw"] for r in before["records"]], [r["raw"] for r in after["records"]])

    def test_foreign_lookup_duplicate_put_and_early_release(self):
        for error in ("lookup", "put", "release"):
            with gzip.open(self.root / "after/batch-2/run.json.gz", "rb") as stream:
                proof = json.load(stream)
            if error == "lookup":
                proof["fault"]["lookups"][-1] = proof["receiver"][-1]["effectId"]
            elif error == "put":
                proof["receiver"].append(proof["receiver"][551])
            else:
                proof["fault"]["resume"] = proof["fault"]["lost"]
            with self.subTest(error=error), self.assertRaises(AssertionError):
                analyze(proof, 2, SHORT_PLAN)


if __name__ == "__main__":
    unittest.main()
