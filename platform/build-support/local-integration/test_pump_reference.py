"""用手算锚点和故意改坏的副本检查离线对账，不能依靠总数或均值碰巧相等。"""
import json
import unittest
from collections import defaultdict
from contextlib import redirect_stdout
from decimal import Decimal
from io import StringIO

from pump_reference import EXPECTED, SAMPLES, calculate, compare, confirm, read_csv, replay, verify


class PumpReferenceTest(unittest.TestCase):
    def setUp(self):
        self.rows = read_csv(SAMPLES / "pumps.csv")
        self.scope = json.loads((SAMPLES / "scope.json").read_bytes())

    def test_frozen_tables(self):
        with redirect_stdout(StringIO()):
            verify(EXPECTED, replay())

    def test_temperature_boundaries_and_same_value(self):
        rows = replay()["temperature.csv"][1:]
        self.assertEqual([(r[2], r[-1]) for r in rows if r[0] == "timeline" and r[3] == "READY"],
                         [(101, 25), (102, 30), (103, 35), (104, 35), (107, 37)])
        self.assertEqual(rows[4][2:], [103, "REPLAY", 0, 9000, ""])
        self.assertEqual(rows[6][2:], [106, "EXPIRED", 0, 15000, ""])
        self.assertEqual(rows[-1][2:], [105, "READY", 0, 14999, 36])

    def test_effects_by_recipient_and_cursor(self):
        received = defaultdict(list)
        rows = replay()["effects.csv"][1:]
        for step, kind, recipient, number, position, mean in rows:
            received[kind, recipient].append(number)
        self.assertEqual(received, {
            ("target", "A"): [1, 2, 3, 4, 5],
            ("target", "B"): [2, 3, 4, 5],
            ("target", "C"): [4, 5],
            ("subscription", "resident"): [1, 2, 3, 4, 5],
            ("subscription", "first"): [5],
            ("subscription", "restored"): [1, 2, 3, 4, 5],
        })
        self.assertEqual([(r[0], r[4]) for r in rows if r[2] == "restored"],
                         [(2, 101), (4, 102), (11, 103), (11, 104), (13, 107)])

    def test_duplicate_missing_and_equal_value_substitution(self):
        rows = replay()["effects.csv"]
        altered = [row[:] for row in rows]
        # 把第 4 笔的来源换成第 3 笔，收件人、总数和温度均不变。
        next(r for r in altered if r[2:4] == ["A", 4])[4] = 103
        for observed in (rows + rows[-1:], rows[:-1], altered):
            with self.assertRaisesRegex(ValueError, "effects.csv"):
                compare("effects.csv", rows, observed)

    def test_repair_and_scope(self):
        pumps, points, groups = confirm(self.rows, self.scope)
        self.assertEqual(self.rows[60]["outlet"], "")
        self.assertEqual(pumps["P061"]["outlet"], "D061.outlet")
        bindings = [(p, field) for p, field in points.values() if field in ("inlet", "outlet")]
        self.assertEqual(len(bindings), 198)
        self.assertEqual(len({p for p, _ in bindings}), 99)
        self.assertEqual([p for p, field in points.values() if field == "direct"], ["P062"])
        self.assertEqual([len(groups[g]) for g in ("G1", "G2")], [60, 40])

    def test_reject_unconfirmed_or_wrong_scope(self):
        for change in ({"confirmedProducerRanges": []},
                       {"confirmedProducerRanges": [["P001", "P060"], ["P062", "P100"]]},
                       {"confirmedConsumers": {"G1": ["P001", "P060"], "G2": ["P060", "P099"]}},
                       {"repair": dict(self.scope["repair"], point="")}):
            with self.assertRaises(ValueError):
                confirm(self.rows, self.scope | change)

    def test_reject_swapped_pumps_and_duplicate_member(self):
        first, second = self.rows[:2]
        first["outlet"], second["outlet"] = second["outlet"], first["outlet"]
        with self.assertRaisesRegex(ValueError, "串泵"):
            confirm(self.rows, self.scope)
        with self.assertRaisesRegex(ValueError, "重复"):
            confirm([first, first, *self.rows[2:]], self.scope)

    def test_interleaving_and_late_reading(self):
        rows = list(calculate("pressure", read_csv(SAMPLES / "pressure.csv"), confirm(self.rows, self.scope)))
        self.assertEqual([r[5] for r in rows], [
            "MISSING", "MISSING", "WAIT", "REPLAY", "READY", "LATE", "READY", "READY"])
        self.assertEqual(rows[2][6], Decimal("0.70"))
        self.assertEqual(rows[4][-1], Decimal("0.79"))
        self.assertEqual(rows[-1][-1], Decimal("0.84"))

    def test_load_by_pump_and_invalid_rating(self):
        rows = list(calculate("load", read_csv(SAMPLES / "load.csv"), confirm(self.rows, self.scope)))
        self.assertEqual([row[7] for row in rows], [80, 50, "", "", 80, 80, 50])
        self.rows[0]["ratedKw"] = "0"
        with self.assertRaisesRegex(ValueError, "额定功率"):
            confirm(self.rows, self.scope)

    def test_reject_changed_replay(self):
        arrivals = read_csv(SAMPLES / "pressure.csv")
        arrivals[3]["value"] = "1.01"
        with self.assertRaisesRegex(ValueError, "重读内容改变"):
            list(calculate("pressure", arrivals, confirm(self.rows, self.scope)))

    def test_wait_for_distinct_members_in_each_group(self):
        rows = list(calculate("hundred", read_csv(SAMPLES / "hundred.csv"), confirm(self.rows, self.scope)))
        self.assertEqual(rows[-4][8:], ["G2", "39/40", ""])
        self.assertEqual(rows[-3][5], "REPLAY")
        self.assertEqual([(r[3], r[9], r[10]) for r in rows if r[5] == "READY"], [
            ("P060", "60/60", Decimal("0.79")),
            ("P061", "40/40", Decimal("0.79")),
            ("P062", "40/40", Decimal("0.79")),
        ])

    def test_new_direct_sample_cannot_replace_missing_pump(self):
        arrivals = read_csv(SAMPLES / "hundred.csv")
        # 跳过 P061 补齐，保留 P062 新位置。即便已收到 40 笔也仍然只覆盖 39 台。
        del arrivals[-2]
        rows = list(calculate("hundred", arrivals, confirm(self.rows, self.scope)))
        self.assertEqual(rows[-1][5:], ["WAIT", Decimal("0.88"), "", "G2", "39/40", ""])


if __name__ == "__main__":
    unittest.main()
