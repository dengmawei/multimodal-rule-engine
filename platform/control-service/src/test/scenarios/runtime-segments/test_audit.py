"""只在内存副本上改动隔离实测原件，检查核账能发现同数错笔。"""
import copy
import json
from pathlib import Path
import sys
import unittest

from audit import reconcile


class AuditTest(unittest.TestCase):
    def setUp(self):
        self.report = json.loads(path.read_bytes())
        self.raw = json.loads(path.with_suffix(".private.json").read_bytes())

    def test_original(self):
        reconcile(self.report, self.raw)

    def test_repeated_post(self):
        row = self.report["requests"][4]
        row.update(method="POST", purpose="advance")
        with self.assertRaisesRegex(ValueError, "dispatch|unknown"):
            reconcile(self.report, self.raw)

    def test_resend_after_unknown(self):
        first, retry = self.report["requests"][3:5]
        first.update(status=503, code="WORKER_PREPARATION_RESULT_UNKNOWN")
        retry.update(method="POST", purpose="advance")
        with self.assertRaisesRegex(ValueError, "unknown must only query"):
            reconcile(self.report, self.raw)

    def test_drain(self):
        self.report["receipts"][1]["nextOffset"] += 1
        with self.assertRaisesRegex(ValueError, "segment range"):
            reconcile(self.report, self.raw)

    def test_segment_offset(self):
        self.report["progress"][0]["lanes"][0]["next"] += 1
        with self.assertRaisesRegex(ValueError, "progress"):
            reconcile(self.report, self.raw)

    def test_attempt(self):
        self.report["puts"][0] = self.report["puts"][1]
        with self.assertRaisesRegex(ValueError, "attempt"):
            reconcile(self.report, self.raw)

    def test_source_offset(self):
        self.report["source"][1][0] = 0
        with self.assertRaisesRegex(ValueError, "source"):
            reconcile(self.report, self.raw)

    def test_replaced_upstream(self):
        inputs = self.raw["inputs"]
        refs = [key for key, body in inputs.items() if "upstream" in json.loads(body)]
        inputs[refs[0]] = inputs[refs[1]]
        with self.assertRaisesRegex(ValueError, "input archive"):
            reconcile(self.report, self.raw)

    def test_cross_run(self):
        self.report["approval"]["runId"] = "another"
        with self.assertRaisesRegex(ValueError, "scope"):
            reconcile(self.report, self.raw)

    def test_wrong_receipt(self):
        for record in self.raw["records"]:
            item = json.loads(record[-1])
            if item.get("kind") == "CONFIRM":
                proof = json.loads(item["message"])
                if proof["target"]["targetId"] == "A":
                    proof["confirmation"]["receiptId"] = "wrong"
                    item["message"] = json.dumps(proof)
                    record[-1] = json.dumps(item)
                    break
        with self.assertRaisesRegex(ValueError, "receiver"):
            reconcile(self.report, self.raw)

    def test_same_size_different_receiver(self):
        target = self.raw["received"]
        first, second = list(target)[:2]
        target[first] = copy.deepcopy(target[second])
        with self.assertRaisesRegex(ValueError, "receiver"):
            reconcile(self.report, self.raw)


if __name__ == "__main__":
    path = Path(sys.argv.pop(1))
    unittest.main()
