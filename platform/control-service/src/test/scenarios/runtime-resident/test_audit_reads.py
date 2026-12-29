"""离线反例只使用合成原件，不启动服务。"""
from copy import deepcopy
from hashlib import sha256
import json
import unittest

from audit_resident import audit_reads, timed_http
from validity_gate import scope_key


class AuditReadsTest(unittest.TestCase):
    def setUp(self):
        source = dict(spaceId="s", clusterId="c", topic="t", topicId="id", batch="b", parserRevision="1",
                      snapshotDigest="a" * 64, partition=0, startOffset=0, endOffsetExclusive=50,
                      sourceInstanceId="kafka.c.id")
        key = scope_key(source)
        self.data = dict(frozenSource=source, approval=dict(validitySourceKey=key, runId="run", validMillis=15000),
                         requests=[], views=[], validityReads=[], revisionTimings=[])
        self.entries, self.logs, self.reports = [], [], []
        self.origin = "b" * 64
        for n in range(1, 5):
            generation = 1 if n <= 2 else 2
            request = "sha256:" + (self.origin if generation == 1 else "c" * 64)
            progress = dict(request=request, generation=generation, snapshot=source["snapshotDigest"],
                            source=source["sourceInstanceId"], partition=0, nextOffset=0, ingressSeq=0,
                            ingressDigest="inlet", stage="join", stageSeq=0, stageDigest="stage", expected=2,
                            valid=0, nextDueMs=None, sequence=n, digest="commit-" + str(n), wakeMs=n * 100,
                            submitMs=n * 100 + 1, confirmedMs=n * 100 + 2, expiries=int(n == 4))
            through = n * 100 - 1
            expiry = dict(sequence=4, dueMs=390, wakeMs=400, state="UNKNOWN") if n == 4 else None
            # 固定 Java 记录的声明次序。HTTP 端可以重排对象字段。
            material = ["sampling-validity-v1", self.origin, through, progress, expiry]
            proof = sha256(json.dumps(material, separators=(",", ":")).encode()).hexdigest()
            clock = dict(clockId=self.origin, runId="run", sourceKey=key, throughMs=through, validMillis=15000,
                         proofSha256=proof)
            self.reports.append(dict(validity=clock, progress=dict(reversed(progress.items())), lastExpiry=expiry))
            head = dict(commitSeq=n, frameDigest=dict(value=progress["digest"]))
            state = dict(throughMs=through, active=[], lastExpiry=deepcopy(expiry), expiries=int(n == 4))
            entry = dict(clock=True, origin="sha256:" + self.origin, generation=generation, state=state,
                         sourceKey=key, wakeMs=progress["wakeMs"], submitMs=progress["submitMs"],
                         cut=dict(sequence=0, nextOffset=0, ingress="inlet", stage="stage"))
            self.entries.append((dict(head=head), entry))
            self.logs.append(dict(request=request, generation=str(generation), confirmed=str(progress["confirmedMs"])))

        self.view(1)
        self.get(1)
        self.get(2)
        self.view(2)
        self.get(None)
        self.get(3)
        self.get(3)
        self.get(4)

    def view(self, generation):
        self.data["requests"].append(dict(method="GET", path="/channel/resident", view=len(self.data["views"])))
        self.data["views"].append(dict(generation=generation, request=dict(value=self.logs[2 * generation - 2]["request"])))

    def get(self, seq):
        i = len(self.data["requests"])
        self.data["requests"].append(dict(method="GET", path="/channel/resident/validity", expected=200,
                                          status=503 if seq is None else 200, startNs=i * 10 + 1, finishNs=i * 10 + 2))
        self.data["validityReads"].append(dict(request=i, start=[500, i * 10], finish=[501, i * 10 + 3],
                                               report=None if seq is None else deepcopy(self.reports[seq - 1])))
        self.data["revisionTimings"].append("resident-validity-check run=run revisionNanos=1")

    def audit(self):
        return audit_reads(self.data, self.entries, self.logs, "join")

    def test_repeat_is_counted_per_get_and_503_is_not_a_commit(self):
        costs = self.audit()
        self.assertEqual([1, 2, None, 3, 3, 4], [c["sequence"] for c in costs])
        self.assertEqual([1, 2, 4, 5, 6, 7], [c["request"] for c in costs])
        self.assertEqual(5, sum(c["status"] == 200 for c in costs))

    def test_unmatched_missing_reordered_and_cross_generation(self):
        reads = self.data["validityReads"]
        for seq in (0, -1, 5, 100, True):
            with self.subTest(seq=seq), self.assertRaises(ValueError):
                reads[3]["report"]["progress"]["sequence"] = seq
                self.audit()
        reads[3]["report"] = deepcopy(self.reports[1])
        with self.assertRaises(ValueError):
            self.audit()
        reads[3]["report"] = deepcopy(self.reports[3])
        with self.assertRaises(ValueError):
            self.audit()
        reads[3]["report"] = deepcopy(self.reports[2])
        reads[3], reads[4] = reads[4], reads[3]
        with self.assertRaises(ValueError):
            self.audit()

    def test_missing_request_cannot_hide_a_successful_get(self):
        self.data["validityReads"].pop(3)
        self.data["revisionTimings"].pop(3)
        with self.assertRaises(ValueError):
            self.audit()

    def test_same_sequence_changed_content_and_replaced_hash(self):
        first = self.data["validityReads"][3]
        first["report"]["progress"]["ingressDigest"] = "different"
        with self.assertRaises(ValueError):
            self.audit()
        first["report"] = deepcopy(self.reports[2])
        first["report"]["validity"]["proofSha256"] = "e" * 64
        with self.assertRaises(ValueError):
            self.audit()
        first["report"] = deepcopy(self.reports[2])
        self.data["validityReads"][-1]["report"]["lastExpiry"]["dueMs"] -= 1
        with self.assertRaises(ValueError):
            self.audit()

    def test_rehashed_foreign_head_still_fails(self):
        bad = self.data["validityReads"][3]["report"]
        bad["progress"]["stageDigest"] = "foreign"
        material = ["sampling-validity-v1", self.origin, bad["validity"]["throughMs"],
                    dict(reversed(bad["progress"].items())), None]
        bad["validity"]["proofSha256"] = sha256(json.dumps(material, separators=(",", ":")).encode()).hexdigest()
        with self.assertRaises(ValueError):
            self.audit()

    def test_unsuccessful_or_non_clock_cannot_satisfy_read(self):
        self.data["validityReads"][2]["report"] = self.reports[2]
        with self.assertRaises(ValueError):
            self.audit()
        self.data["validityReads"][2]["report"] = None
        self.data["requests"][4]["status"] = 200
        with self.assertRaises(ValueError):
            self.audit()
        self.data["requests"][4]["status"] = 503
        self.entries[2][1]["clock"] = False
        with self.assertRaises(ValueError):
            self.audit()

    def test_timed_groups_keep_unconfirmed_in_denominator(self):
        rows = [dict(index=n, target="A", delay=20 if n != 48 else None) for n in range(1, 50)]
        groups = timed_http(rows)
        self.assertEqual(0, groups["waitingOffset"])
        self.assertEqual(list(range(1, 48)), groups["interval"]["offsets"])
        self.assertEqual([48, 49], groups["boundary"]["offsets"])
        self.assertEqual(47, groups["interval"]["metrics"]["confirmed"])
        self.assertEqual(1, groups["boundary"]["metrics"]["confirmed"])
        self.assertEqual(2, groups["boundary"]["metrics"]["total"])
        self.assertEqual(49, groups["total"]["total"])
        self.assertEqual(48, groups["total"]["confirmed"])
        self.assertIsNone(groups["boundary"]["metrics"]["p99Millis"])
        rows[47]["delay"] = 33
        self.assertEqual(49, timed_http(rows)["total"]["confirmed"])
        with self.assertRaises(ValueError):
            timed_http(rows + [dict(index=50, target="A", delay=0)])
