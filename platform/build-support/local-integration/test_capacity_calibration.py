"""对归档副本注入故障，不触碰实测原件，也不启动接收端。"""
import csv
import gzip
import json
import shutil
import tempfile
import unittest
from pathlib import Path

from capacity_calibration import COLUMNS, review

ARCHIVE = Path(__file__).resolve().parents[2] / "docs/capacity-baseline/calibration"


class CalibrationTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for name in ("run.json", "host.csv"):
            shutil.copyfile(ARCHIVE / "source-single" / name, self.root / name)
        with gzip.open(ARCHIVE / "source-single/frames.csv.gz", "rt", newline="") as data:
            self.rows = list(csv.DictReader(data))

    def verify(self):
        with gzip.open(self.root / "frames.csv.gz", "wt", newline="") as data:
            writer = csv.DictWriter(data, COLUMNS)
            writer.writeheader()
            writer.writerows(self.rows)
        return review(self.root, "source-single", 10)

    def test_missing_last_ack(self):
        self.rows.pop()
        with self.assertRaisesRegex(ValueError, "漏回执"):
            self.verify()

    def test_wrong_phase(self):
        self.rows[0]["phase"] = "measure"
        with self.assertRaisesRegex(ValueError, "阶段"):
            self.verify()

    def test_clock(self):
        self.rows[0]["ackNs"] = str(int(self.rows[0]["receiveNs"]) - 1)
        with self.assertRaisesRegex(ValueError, "时钟倒退"):
            self.verify()

    def test_content(self):
        self.rows[0]["sha256"] = self.rows[1]["sha256"]
        with self.assertRaisesRegex(ValueError, "正文不符"):
            self.verify()

    def test_confirmed_after_cutoff(self):
        self.rows[-1]["ackNs"] = "10000000001"
        report = self.verify()
        measure = report["phases"]["measure/input"]
        self.assertEqual(measure["unconfirmedAtCutoff"], 50)
        self.assertEqual(measure["finalAck"], 50000)
        self.assertEqual(report["perSecond"][-1], [10, 0, 0, 0, 0, 0, 50])

    def test_burst_scheduled_together(self):
        path = ARCHIVE / "target-mixed/summary.json"
        rows = json.loads(path.read_text(encoding="utf8"))["perSecond"]
        self.assertEqual([row[1] for row in rows if row[0] in (59, 60, 61)], [5000, 15100, 5000])


if __name__ == "__main__":
    unittest.main()
