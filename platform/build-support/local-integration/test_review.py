"""首页必须定位到本轮真实运行。篡改内存副本，保留原始归档。"""
import json
import unittest

from fixture import PLATFORM
from point_accounts import verify_archive
from verify_review import home_link, transfer_commands


class HomeEvidenceTest(unittest.TestCase):
    def setUp(self):
        folder = PLATFORM / "docs/m1-review/expiryRefill"
        self.proof = verify_archive(folder)
        self.page = json.loads((folder / "monitor-home.json").read_bytes())

    def test_wait_and_return(self):
        home_link(self.proof, self.page)

    def test_other_run_of_same_group(self):
        self.page["target"]["operation"] = "other"
        with self.assertRaisesRegex(AssertionError, "changed operation"):
            home_link(self.proof, self.page)

    def test_expired_event_cannot_prove_recovery(self):
        self.page["recovered"] = self.page["target"]["event"]
        with self.assertRaisesRegex(AssertionError, "home link mismatch"):
            home_link(self.proof, self.page)

    def test_wrong_observation_time(self):
        self.page["target"]["observedAt"] = "2000-01-01T00:00:00Z"
        with self.assertRaisesRegex(AssertionError, "outside waiting interval"):
            home_link(self.proof, self.page)


class TransferEvidenceTest(unittest.TestCase):
    def test_wrong_terminal_state_with_same_request_id(self):
        folder = PLATFORM / "docs/m1-review/transfer"
        proof = json.loads((folder / "results.json").read_bytes())
        transfer_commands(folder, proof)
        proof["commands"][0]["phase"] = "PENDING"
        with self.assertRaisesRegex(AssertionError, "receipt mismatch"):
            transfer_commands(folder, proof)
