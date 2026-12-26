"""冻结答案、输入扰动与外部 CSV 反例。直接运行此文件或使用 unittest discover。"""
import csv
import json
import subprocess
import sys
import tempfile
import unittest
from decimal import Decimal
from pathlib import Path

import reference as ref

LATE = "unit-temperature-late-reading"


def rows(name, source="local"):
    return ref.calculate(ref.load(name), source)


def select(records, **fields):
    return [r for r in records if all(r[key] == value for key, value in fields.items())]


def cli(*args):
    return subprocess.run([sys.executable, "-B", "-X", "utf8", str(ref.ROOT / "reference.py"), *args],
                          capture_output=True, encoding="utf-8")


class SampleTest(unittest.TestCase):
    def test_frozen_sources(self):
        self.assertEqual(len(ref.CASES), 12)
        for name in ref.CASES:
            with self.subTest(name=name):
                local = rows(name)
                external = rows(name, "external")
                self.assertEqual(local, external)
                ref.compare(ref.read_csv(ref.EXPECTED / (name + ".csv")), local)

    def test_replay_preserves_origin_and_takeover(self):
        for source, device, offset in [("local", "D1", 4), ("external", "iot-801", 804)]:
            result = cli("--case", LATE, "--source", source, "--replay")
            self.assertEqual(result.returncode, 0, result.stderr)
            action = json.loads(result.stdout.splitlines()[4])
            self.assertEqual((action["device"], action["position"][-1]), (device, offset))
            self.assertEqual((action["object"], action["sample"], action["at"]), ("P101", 5, 12))

    def test_pressure(self):
        result = rows("pressure")
        self.assertEqual(len(select(result, status="WAIT")), 2)
        self.assertEqual(len(select(result, status="REPLAY")), 1)
        ready = select(result, object="P101", status="FINAL")
        self.assertEqual([(r["result"], r["value"]) for r in ready],
                         [("s3", "0.70"), ("s5", "0.70"), ("s6", "0.70")])
        fixed = rows("pressure-targets")
        self.assertEqual([len(select(fixed, target=t)) for t in ("each", "change", "period")], [5, 4, 2])
        self.assertEqual([r["result"] for r in select(fixed, target="period")], ["s5", "s7"])

    def test_replay_conflict(self):
        case = ref.load("pressure")
        case["actions"][5]["fields"]["inlet"] = "1.50"
        with self.assertRaisesRegex(ValueError, "重放内容冲突"):
            ref.calculate(case, "local")

    def test_window_cutoffs(self):
        timely = rows("unit-temperature-on-time")
        self.assertEqual([r["value"] for r in select(timely, metric="realtime", status="FINAL")],
                         ["25.00", "30.00", "35.00"])
        late = rows(LATE)
        self.assertEqual([(r["at"], r["status"], r["value"]) for r in select(late, metric="held", object="U01")],
                         [("10", "FINAL", "26.00"), ("10", "WAIT", ""), ("12", "WAIT", ""),
                          ("13", "FINAL", "28.00")])
        self.assertEqual(select(late, metric="current")[0]["value"], "30.00")
        self.assertEqual([r["reason"] for r in select(late, target="B")], ["send-B-1", "lookup-B-1"])

    def test_progress_before_end(self):
        case = ref.load(LATE)
        case["actions"] = case["actions"][:6]
        case["actions"][-1]["through"] = 9
        held = select(ref.calculate(case, "local"), metric="held", object="U01")
        self.assertEqual(held[-1]["status"], "WAIT")
        self.assertEqual(len(select(held, status="FINAL")), 1)

    def test_no_resend(self):
        case = ref.load(LATE)
        case["actions"][-1]["action"] = "send"
        with self.assertRaisesRegex(ValueError, "重复发送"):
            ref.calculate(case, "local")

    def test_alarm_and_hourly(self):
        alarm = rows("alarm-interruption")
        self.assertEqual([r["at"] for r in alarm], ["0", "40", "50", "110", "130", "150", "170", "200"])
        self.assertEqual([(r["at"], r["reason"]) for r in select(alarm, metric="alarm")],
                         [("110", "A1"), ("200", "A1")])
        events = rows("hourly-events")

        def counts(left, right):
            return {r["metric"]: int(r["value"]) for r in
                    select(events, unit="count", start=left, end=right)}

        self.assertEqual(counts("0", "3600"), dict(inputs=6, unique=5, triggers=3, recoveries=2,
                                                   pumps=2, opening=1, closing=2))
        self.assertEqual(counts("0", "7200"), dict(inputs=10, unique=9, triggers=4, recoveries=5,
                                                   pumps=2, opening=1, closing=0))

    def test_single_ledger_and_incomplete_energy(self):
        case = ref.load("half-hour")
        for choice in ("meter", "power"):
            case["params"]["primary"] = choice
            result = ref.calculate(case, "local")
            self.assertEqual([r["value"] for r in select(result, metric="ledger")], ["27.50"])
            self.assertEqual(select(result, metric="short-confirmed")[0]["value"], "25.00")
            self.assertEqual(select(result, metric="short-full")[0]["value"], "")

    def test_day_reconciliation(self):
        for kind, allocated, amount in [("missing", "240.00", "20.00"), ("late", "254.00", "6.00")]:
            result = rows("shifts-" + kind)
            self.assertEqual(select(result, metric="assigned")[0]["value"], allocated)
            self.assertEqual([r["value"] for r in select(result, metric="difference")], [amount])
            self.assertEqual(select(result, metric="day-full")[0]["value"], "260.00")
        replaced = rows("shifts-replacement")
        self.assertEqual(select(replaced, metric="day-full")[0]["status"], "UNKNOWN")
        self.assertFalse(select(replaced, metric="difference"))

    def test_joint(self):
        result = rows("two-minutes")
        for obj in ("P101", "P102"):
            self.assertEqual(len(select(result, metric="pressure", object=obj)), 24)
        self.assertEqual(len(select(result, metric="boundary", at="120")), 2)
        self.assertEqual([r["value"] for r in select(result, metric="realtime", at="75")], ["84.50", "79.00"])
        self.assertEqual([r["value"] for r in select(result, metric="held", object="U01")], ["90.00", "81.75"])
        self.assertEqual([r["at"] for r in select(result, metric="alarm")], ["60", "105"])
        self.assertEqual(sum(Decimal(r["value"]) for r in select(result, metric="energy")), 4)
        self.assertEqual(select(result, metric="closing")[0]["value"], "0")

    def test_key_order(self):
        result = rows("two-minutes")
        ref.compare(result, sorted(result, key=lambda r: r["object"]))
        a, b = select(result, metric="realtime", at="75")
        i, j = result.index(a), result.index(b)
        result[i], result[j] = b, a
        with self.assertRaisesRegex(ValueError, "s31"):
            ref.compare(rows("two-minutes"), result)


class ExternalTest(unittest.TestCase):
    """真实调用命令行，反例均在临时文件中，退出码及首差同时断言。"""

    def verify(self, name, actual, message=None):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "actual.csv"
            with path.open("w", encoding="utf-8", newline="") as stream:
                writer = csv.DictWriter(stream, fieldnames=ref.COLUMNS)
                writer.writeheader()
                writer.writerows(actual)
            result = cli("--case", name, "--actual", str(path))
            self.assertEqual(result.returncode, 1 if message else 0, result.stderr)
            if message:
                self.assertIn(message, result.stderr)
                print("预期拒绝", result.stderr.strip())

    def test_good_export(self):
        result = cli("--case", LATE, "--source", "external", "--csv")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.verify(LATE, csv.DictReader(result.stdout.splitlines()))

    def test_cross_pump(self):
        data = ref.load("pressure")
        data["actions"][1]["external"][0] = "iot-801"
        self.verify("pressure", ref.calculate(data, "external"), "P101/pressure/business 第 2 笔 s3")

    def test_missing_and_duplicate(self):
        result = rows("two-minutes")
        first, _, third, *_ = select(result, metric="pressure")
        result[result.index(third)] = first.copy()
        self.verify("two-minutes", result, "result='s3' -> 's1'")

    def test_wrong_boundary(self):
        result = rows("hourly-events")
        select(result, result="E5")[0].update(start="0", end="3600")
        self.verify("hourly-events", result, "start='3600' -> '0', end='7200' -> '3600'")


if __name__ == "__main__":
    unittest.main()
