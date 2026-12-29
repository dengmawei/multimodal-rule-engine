from copy import deepcopy
import unittest

from validity_gate import approve, check_gate, scope_key


class ValidityGateTest(unittest.TestCase):
    def setUp(self):
        self.source = dict(spaceId="s", topic="t", clusterId="c", topicId="id", batch="b", partition=0,
                           sourceInstanceId="kafka.c.id", startOffset=0, endOffsetExclusive=50, parserRevision="1",
                           snapshotDigest="a" * 64, directoryRevision="1", anchorMs=60000)
        self.storage = dict(spaceId="s", runId="r", sourceTopic="t", clusterId="c", sourcePartition=0,
                            startOffset=0, endOffsetExclusive=50, validMillis=15000, subscriber=None, resident=True,
                            validitySourceKey=scope_key(self.source))

    def test_scope_binds_whole_manifest_and_topic(self):
        self.assertEqual(approve(self.source, self.storage, "id"), self.storage["validitySourceKey"])
        for key in ("directoryRevision", "batch", "parserRevision"):
            self.assertNotEqual(scope_key(self.source | {key: "new"}), self.storage["validitySourceKey"])
        for key in ("sourcePartition", "endOffsetExclusive", "validMillis"):
            with self.assertRaises(ValueError):
                approve(self.source, self.storage | {key: 1}, "id")
        with self.assertRaises(ValueError):
            approve(self.source, self.storage, "new")

    def test_two_originals_do_not_permit_stale_or_reused_evidence(self):
        def view(n, wall):
            clock = dict(clockId="id", runId="r", sourceKey=scope_key(self.source), throughMs=wall - 1,
                         validMillis=15000, proofSha256=str(n) * 64)
            progress = dict(sequence=n, generation=1, source="kafka.c.id", partition=0, expected=2, valid=0,
                            stageSeq=0, ingressSeq=0, nextOffset=0, wakeMs=wall, submitMs=wall, confirmedMs=wall,
                            snapshot="a" * 64, expiries=0)
            return dict(start=[wall, wall], finish=[wall + 1, wall + 1],
                        report=dict(validity=clock, progress=progress, lastExpiry=None))

        facts = dict(approval=self.storage, frozenSource=self.source, anchorMs=60000, gate=[view(1, 50000), view(2, 55000)])
        check_gate(facts)
        for change in [dict(throughMs=45000), dict(throughMs=49998), dict(clockId="other"),
                       dict(proofSha256="1" * 64), dict(throughMs=55001), dict(observed=55000)]:
            bad = deepcopy(facts)
            bad["gate"][1]["report"]["validity"].update(change)
            with self.assertRaises(ValueError):
                check_gate(bad)
