"""在归档副本上造错，不动同版本服务或原始记录。"""

import hashlib
import json
import unittest
from copy import deepcopy
from pathlib import Path

from check import cell, matrix
from same_source import reference
from source import RATE, SECOND, curve, due, payload

EVIDENCE = Path(__file__).resolve().parents[2] / "review/rehearsal"


class ScheduleTest(unittest.TestCase):
    def test_archived_input(self):
        # 从冻结生成器重新计算全部原报字节，独立核对临时卷销毁前留下的读回摘要。
        for mode in ("local", "external", "single", "mixed"):
            report = json.loads((EVIDENCE / "source" / (mode + ".json")).read_bytes())
            self.assertIsNone(report["worker"])
            self.assertIsNone(report["target"])
            digest = hashlib.sha256()
            if mode in ("local", "external"):
                data = reference.load("two-minutes")
                for row in reference.replay(data, mode):
                    if row["action"] == "sample":
                        digest.update(json.dumps(row, separators=(",", ":")).encode())
                self.assertEqual((report["interval"], report["boundary"], report["oracleRows"]), (48, 2, 116))
                reference.compare(
                    reference.read_csv(reference.EXPECTED / "two-minutes.csv"),
                    reference.calculate(data, mode),
                )
            else:
                seconds = 10 if mode == "single" else 62
                size = (seconds + 4) * RATE
                self.assertEqual(
                    (len(report["curve"]), report["measured"], report["readbackIncludingWarm"]),
                    (seconds, seconds * RATE, size),
                )
                for n in range(size):
                    digest.update(payload("source-" + mode, "input", n))
                previous = 0
                for second, row in enumerate(report["curve"]):
                    self.assertEqual(
                        (row["second"], row["plan"], row["expected"]),
                        (second, (second + 1) * RATE, due(mode, second)),
                    )
                    self.assertTrue(previous <= row["callback"] <= row["sent"] <= row["plan"])
                    self.assertEqual(row["notSent"], row["plan"] - row["sent"])
                    self.assertEqual(row["pending"], row["sent"] - row["callback"])
                    previous = row["callback"]
            self.assertEqual(report["sha256"], digest.hexdigest())

    def test_minute_phase(self):
        counts = [sum(due("mixed", n).values()) for n in range(1, 3601)]
        self.assertEqual(sum(counts), 18672000)
        self.assertEqual(counts.count(15100), 60)
        self.assertEqual(counts[58:61], [5000, 15100, 5000])
        self.assertEqual(due("single", 60), {"temperature": 5000})

    def test_cutoff_is_not_drain(self):
        send = [1] * RATE
        ack = [SECOND] * (RATE - 1) + [SECOND + 1]
        (row,) = curve("single", 1, send, ack)
        self.assertEqual((row["callback"], row["pending"]), (RATE - 1, 1))
        with self.assertRaisesRegex(AssertionError, "denominator"):
            curve("single", 1, send, ack[:-1])
        with self.assertRaisesRegex(AssertionError, "clock"):
            curve("single", 1, send, [0] * RATE)


class EvidenceTest(unittest.TestCase):
    def test_all_cells(self):
        rows = matrix(EVIDENCE)
        self.assertEqual(len(rows), 10)
        self.assertEqual(sum(r["terminal"] == "AUDIT" for r in rows), 6)

    def test_reject_tampering(self):
        sample = json.loads((EVIDENCE / "local-PRESSURE.json").read_bytes())

        def duplicate(data):
            effects = data["channel"]["effects"]
            effects[-1] = effects[-2]

        for reason, change in (
            ("reviewer", lambda d: d["gateway"].update(actor="reader")),
            ("revision", lambda d: d["draft"].update(revision="2")),
            ("original", lambda d: d["browser"]["receipts"][1].update(effectiveOperation="other")),
            ("proxy", lambda d: d["gateway"]["routes"][0].__setitem__(-1, "502")),
            ("source", lambda d: d["catalog"].update(sourceInstanceId="foreign")),
            ("result", lambda d: d["verified"].update(values=[0.7, 0.7])),
            ("progress sample", lambda d: d["curve"].pop()),
            (
                "progress invented",
                lambda d: next(r for r in d["curve"] if r["status"] == 404).update(targets={}),
            ),
            (
                "progress target",
                lambda d: next(r for r in d["curve"] if r.get("targets"))["targets"].update(A=[3, 0, 0]),
            ),
            (
                "channel history",
                lambda d: d["gateway"]["routes"].remove(
                    next(r for r in d["gateway"]["routes"] if r[1].endswith("/channel") and r[2] == "409")
                ),
            ),
            ("resend", duplicate),
            ("revocation", lambda d: d["parent"].update(actions=["START"])),
        ):
            with self.subTest(reason=reason):
                bad = deepcopy(sample)
                change(bad)
                with self.assertRaisesRegex(ValueError, reason):
                    cell(bad, "local", "PRESSURE")

    def test_audit_cannot_claim_delivery(self):
        data = json.loads((EVIDENCE / "hybrid-WINDOW.json").read_bytes())
        data["verified"]["deliveryVerified"] = True
        with self.assertRaisesRegex(ValueError, "audit"):
            cell(data, "hybrid", "WINDOW")


if __name__ == "__main__":
    unittest.main()
