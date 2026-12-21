"""离线反例只更改内存副本，禁止把重放、同值或过期误报为另一种结果。"""
import unittest

from point_accounts import PLATFORM, reconcile, verify_archive


class CommissionAccountsTest(unittest.TestCase):
    def archive(self, branch):
        return verify_archive(PLATFORM / "docs/point-commission" / branch)

    def test_wrong_payload_with_same_order(self):
        proof = self.archive("normal")
        proof["receiver"][0]["payload"] = '{"groupId":"G1","meanC":41.5}'
        with self.assertRaisesRegex(AssertionError, "target write mismatch"):
            reconcile(proof)

    def test_an_extra_put_is_not_an_idempotent_reread(self):
        proof = self.archive("replay")
        proof["receiver"].append(proof["receiver"][-2])
        with self.assertRaisesRegex(AssertionError, "extra or missing effects"):
            reconcile(proof)

    def test_reread_must_use_original_offset(self):
        proof = self.archive("replay")
        proof["replay"]["input"]["offset"] = 4
        with self.assertRaisesRegex(AssertionError, "wrong replay receipt"):
            reconcile(proof)

    def test_equal_values_cannot_share_an_attempt(self):
        proof = self.archive("replay")
        self.assertEqual(proof["receiver"][-1]["payload"], proof["receiver"][-2]["payload"])
        proof["receiver"][-1]["attemptId"] = proof["receiver"][-2]["attemptId"]
        with self.assertRaisesRegex(AssertionError, "target write mismatch"):
            reconcile(proof)

    def test_member_is_expired_at_exact_boundary(self):
        proof = self.archive("expiryRefill")
        expired = proof["observations"][-2]
        self.assertEqual("MISSING", expired["cause"])
        member, = [m for m in expired["members"] if m["assetId"] == "P102"]
        member["state"] = "VALID"
        with self.assertRaisesRegex(AssertionError, "member mismatch"):
            reconcile(proof)

    def test_before_expiry_must_publish(self):
        proof = self.archive("beforeExpiry")
        frame = [e["candidate"] for e in proof["entries"] if e["candidate"]][-1]
        frame["update"]["outputs"] = []
        frame["frame"]["outbox"] = []
        with self.assertRaisesRegex(AssertionError, "wrong output count"):
            reconcile(proof)


if __name__ == "__main__":
    unittest.main()
