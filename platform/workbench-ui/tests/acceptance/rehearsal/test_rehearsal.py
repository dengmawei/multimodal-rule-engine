"""在归档副本上造错，不动同版本服务或原始记录。"""
from copy import deepcopy
import json
from pathlib import Path
import unittest

from check import cell, matrix
from source import RATE, SECOND, curve, due

EVIDENCE = Path(__file__).resolve().parents[2] / "review/rehearsal"


class ScheduleTest(unittest.TestCase):
    def test_minute_phase(self):
        counts = [sum(due("mixed", n).values()) for n in range(1,3601)]
        self.assertEqual(sum(counts),18672000)
        self.assertEqual(counts.count(15100),60)
        self.assertEqual(counts[58:61],[5000,15100,5000])
        self.assertEqual(due("single",60),dict(temperature=5000))

    def test_cutoff_is_not_drain(self):
        send = [1]*RATE
        ack = [SECOND]*(RATE-1)+[SECOND+1]
        row, = curve("single",1,send,ack)
        self.assertEqual((row["callback"],row["pending"]),(RATE-1,1))
        with self.assertRaisesRegex(AssertionError,"denominator"):
            curve("single",1,send,ack[:-1])
        with self.assertRaisesRegex(AssertionError,"clock"):
            curve("single",1,send,[0]*RATE)


class EvidenceTest(unittest.TestCase):
    def test_all_cells(self):
        rows = matrix(EVIDENCE)
        self.assertEqual(len(rows),10)
        self.assertEqual(sum(r["terminal"]=="AUDIT" for r in rows),6)

    def test_reject_tampering(self):
        sample = json.loads((EVIDENCE/"local-PRESSURE.json").read_bytes())

        def duplicate(data):
            effects = data["channel"]["effects"]
            effects[-1] = effects[-2]

        for reason, change in (
            ("reviewer",lambda d:d["gateway"].update(actor="reader")),
            ("revision",lambda d:d["draft"].update(revision="2")),
            ("original",lambda d:d["browser"]["receipts"][1].update(effectiveOperation="other")),
            ("proxy",lambda d:d["gateway"]["routes"][0].__setitem__(-1,"502")),
            ("source",lambda d:d["catalog"].update(sourceInstanceId="foreign")),
            ("result",lambda d:d["verified"].update(values=[.7,.7])),
            ("resend",duplicate),
            ("revocation",lambda d:d["parent"].update(actions=["START"])),
        ):
            with self.subTest(reason=reason):
                bad = deepcopy(sample)
                change(bad)
                with self.assertRaisesRegex(ValueError,reason):
                    cell(bad,"local","PRESSURE")

    def test_audit_cannot_claim_delivery(self):
        data = json.loads((EVIDENCE/"hybrid-WINDOW.json").read_bytes())
        data["verified"]["deliveryVerified"] = True
        with self.assertRaisesRegex(ValueError,"audit"):
            cell(data,"hybrid","WINDOW")


if __name__ == "__main__":
    unittest.main()
