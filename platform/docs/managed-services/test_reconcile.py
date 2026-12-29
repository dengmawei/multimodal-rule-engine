"""只在内存副本中置换已归档的字段，验证离线核账能检出跨运行、跨尝试和历史冒充准时。"""
import json
import unittest
from pathlib import Path

from reconcile import verify


class Receipts(unittest.TestCase):
    def sample(self, name):
        sample = json.loads((Path(__file__).with_name("samples") / (name + ".json")).read_bytes())
        verify(sample)
        return sample

    def test_frozen_version_and_progress_context(self):
        for name in ("pressure-backup", "realtime-channel", "window-channel", "alarm-final", "meter-history"):
            for keys in (("runtimePlan", "graphRevision"), ("signed", "atDecision", "origins", 0, "epoch"),
                         ("progress", "items", 0, "progress", "compute", "runId"),
                         ("progress", "items", 0, "progress", "window", "context", "runId")):
                with self.subTest(name=name, field=keys):
                    sample = self.sample(name)
                    row = sample
                    for key in keys[:-1]:
                        row = row[key]
                    row[keys[-1]] = "2" if keys[-1] in ("graphRevision", "epoch") else "another-run"
                    with self.assertRaises(ValueError):
                        verify(sample)

    def test_original_attempt_timing_and_resend(self):
        for name in ("pressure-backup", "realtime-channel"):
            sample = self.sample(name)
            sample["attempts"]["receipts"][0]["original"]["attemptId"] = "another-attempt"
            with self.assertRaisesRegex(ValueError, "attempt mismatch"):
                verify(sample)
            sample = self.sample(name)
            sample["channel"]["effects"][0]["elapsedNanos"] = 0
            with self.assertRaisesRegex(ValueError, "timing"):
                verify(sample)
            sample = self.sample(name)
            sample["channel"]["effects"].append(sample["channel"]["effects"][0])
            with self.assertRaisesRegex(ValueError, "resend"):
                verify(sample)

    def test_cannot_hide_late_input_or_move_deadline(self):
        sample = self.sample("meter-history")
        sample["channel"]["pending"][0].update(entries=0, firstTakenAtMillis=None)
        with self.assertRaisesRegex(ValueError, "historical settlement"):
            verify(sample)
        sample = self.sample("meter-history")
        sample["meterEvidence"]["cutoffs"][-1]["plannedMillis"] += 1
        with self.assertRaisesRegex(ValueError, "cutoff"):
            verify(sample)


if __name__ == "__main__":
    unittest.main()
