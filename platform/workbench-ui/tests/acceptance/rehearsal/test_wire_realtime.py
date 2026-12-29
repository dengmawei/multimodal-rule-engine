"""仅在内存假服务上检查挂接时序。替身摘要没有签发能力，禁止用其驱动真实入口。"""

import threading
import unittest
from contextlib import contextmanager
from copy import deepcopy
from unittest.mock import patch

import same_source
import test_wire_live
import wire_live
import wire_realtime
from test_four_points import ANCHOR


def digest(name):
    return same_source.sha(str(name).encode())


class Observations:
    """脱敏回包的结构替身。只随受控时钟移动，不接收现场配置。"""

    def __init__(self, error, advance):
        self.error = error
        self.advance = advance
        self.round = 0
        self.threads = []

    def receipt(self, scope, key):
        return {
            "sourceKey": scope["sourceKey"],
            "proofSha256": digest(key),
            "issuedMs": ANCHOR - 9500,
            "expiresMs": ANCHOR + 180000,
        }

    def read_grants(self, scope):
        self.round += 1
        self.threads.append(threading.get_ident())
        grants = {
            branch: self.receipt(scope, branch)
            | {"graph": pin, "instance": "RUNNING", "phase": "CONFIRMED", "endOffsetExclusive": 50}
            for branch, pin in scope["graphs"].items()
        }
        if self.error == "expired":
            grants["WINDOW"]["expiresMs"] = ANCHOR
        if self.error == "reissued" and self.round == 2:
            grants["WINDOW"]["proofSha256"] = digest("replacement")
        if self.error == "wrong":
            grants["REALTIME"]["graph"]["version"] = "other"
        return grants

    def read_subscription(self, scope):
        return self.receipt(scope, "subscriber") | {
            "route": scope["subscription"],
            "state": "ATTACHED",
            "startAfter": 0,
            "confirmed": 1 if self.error == "advanced" else 0,
            "head": 0,
        }

    def read_frontiers(self, scope):
        rows = {
            branch: self.receipt(scope, "head-" + branch)
            | {
                "runId": pin["runId"],
                "partition": 0,
                "nextOffset": 0,
                "epoch": 1,
                "headSha256": digest(pin["runId"]),
                "state": "ACTIVE",
            }
            for branch, pin in scope["graphs"].items()
        }
        if self.error == "absent":
            rows.pop("ENERGY")
        if self.error == "moved" and self.round == 2:
            rows["ALARM"]["nextOffset"] = 1
        return rows

    def read_validity(self, scope):
        value = wire_live.stamp()[0]
        if self.error == "stale":
            value -= 15000
        return {
            "sourceKey": scope["sourceKey"],
            "runId": scope["graphs"]["REALTIME"]["runId"],
            "clockId": "controlled",
            "throughMs": value,
            "validMillis": 15000,
            "proofSha256": digest("clock" + str(self.round)),
        }

    def verify_originals(self, scope, views):
        if self.error == "flag":
            return True
        if self.error == "late" and self.round == 2:
            self.advance(5)
        return {
            "checkedMs": wire_live.stamp()[0],
            "verificationSha256": digest(self.round),
            "evidenceSha256": digest(same_source.canonical({"scope": scope, "views": views})),
        }


class Realtime(unittest.TestCase):
    def exercise(self, mode="local", error=None):
        self.lab = test_wire_live.Capture()

        def run(env, service, docs, advance, data):
            authority = Observations(error, advance)
            folder = env.tools.output

            @contextmanager
            def environment(name, output, schedule):
                self.assertEqual((name, output), (mode, folder))
                wire_live.save(folder, "schedule", schedule)
                docs["schedule"] = schedule
                yield env, service, {}, docs

            def stack(owner, api, registry, db, space, endpoint, topic):
                self.assertIs(owner, env)
                self.assertIs(api, service)
                self.assertEqual((space, endpoint, topic), ("space-lab", "isolated", "pumps-one"))
                self.assertFalse(self.lab.records)
                return 9001, service.identities.return_value[1]

            with (
                patch.object(wire_live, "isolated_environment", environment),
                wire_realtime.realtime_source(
                    mode,
                    folder,
                    anchor_ms=ANCHOR,
                    authority=authority,
                    start_stack=stack if mode == "hybrid" else None,
                ) as feed,
            ):
                self.assertFalse(self.lab.records)
                if mode == "hybrid":
                    self.assertEqual(feed.control, 9001)
                self.assertEqual(feed.source["anchorMs"], ANCHOR)
                self.assertEqual(feed.endpoint, "isolated")
                self.assertEqual(feed.empty, docs["capture"]["empty"])
                self.assertTrue((folder / "freeze.json").is_file())
                self.assertEqual(docs["capture"]["empty"]["watermarks"], [[0, 0], [0, 0]])
                self.assertEqual(feed.source["endOffsetExclusive"], 50)
                self.assertEqual(feed.plan["sourceKey"], same_source.scope_key(feed.source))
                self.assertTrue((folder / "plan.json").is_file())
                if error == "never":
                    return None
                if error == "directory":
                    data["/assets"]["directoryRevision"] = "13"
                if error == "schedule":
                    (folder / "schedule.json").write_text("{}")
                if error == "freeze":
                    (folder / "freeze.json").write_text("{}")
                if error == "proxy":
                    (folder / "review/logs/review.log").write_text("")
                advance(5 if error == "cutoff" else 1)
                pins = {
                    name: {
                        "runId": "run-" + name,
                        "graphId": "graph-" + name,
                        "graphRevision": "1",
                        "version": "1",
                        "planFingerprint": digest(name),
                        "endpoint": name,
                        "bindingRevision": "1",
                    }
                    for name in same_source.BRANCHES
                }
                sub = {
                    "producerRunId": "run-PRESSURE",
                    "subscriberRunId": "consumer",
                    "pointId": "dp",
                    "bindingRevision": "1",
                }
                if error == "same":
                    sub["subscriberRunId"] = "run-REALTIME"
                feed.start(pins, sub)
                with self.assertRaisesRegex(ValueError, "already settled"):
                    feed.start(pins, sub)
                result = feed.finish()
                self.assertEqual(authority.round, 2)
                self.assertNotEqual(*authority.threads)
                self.assertIs(result, feed.finish())
                self.assertFalse(result.report["currentStateVerified"] or result.report["readinessVerified"])
                return result

        return self.lab.exercise(mode, error, realtime=run)

    def test_early_attach_and_fixed_plan(self):
        for mode in ("local", "hybrid"):
            docs = self.exercise(mode)
            capture = docs["capture"]
            gate = docs["readiness"]
            self.assertLess(gate["first"]["finish"][0], gate["inspect"][0])
            self.assertLess(capture["armed"][0], ANCHOR)
            self.assertEqual(
                [e["send"][0] for e in capture["events"]],
                [ANCHOR + i // 2 * 5000 + i % 2 * 2 for i in range(50)],
            )
            self.assertEqual(len(self.lab.records), 50)

    def test_refuse_before_first_write(self):
        for error in (
            "expired",
            "reissued",
            "wrong",
            "advanced",
            "absent",
            "moved",
            "stale",
            "flag",
            "late",
            "never",
            "directory",
            "schedule",
            "proxy",
            "freeze",
            "launch",
            "clock-drift",
            "cutoff",
            "same",
            "drift",
        ):
            with self.subTest(error=error), self.assertRaises(ValueError):
                self.exercise(error=error)
            self.assertEqual(self.lab.records, [])

    def test_no_implicit_authority_or_schedule(self):
        with (
            patch.object(wire_live, "stamp", return_value=[ANCHOR - 10000, 0]),
            patch.object(wire_live, "isolated_environment") as env,
        ):
            for anchor, authority in (
                (ANCHOR, None),
                (ANCHOR, {"ready": True}),
                (ANCHOR + 1, Observations(None, None)),
                (ANCHOR - 60000, Observations(None, None)),
            ):
                with (
                    self.assertRaises(ValueError),
                    wire_realtime.realtime_source("local", None, anchor_ms=anchor, authority=authority),
                ):
                    self.fail("untrusted attachment")
            env.assert_not_called()

    def test_archive_drift(self):
        docs = self.exercise()
        for change in (
            lambda d: d["schedule"].update(anchorMs=ANCHOR + 60000),
            lambda d: d["capture"].update(armed=[ANCHOR, 10000000000]),
            lambda d: d["readiness"]["scope"].update(sourceKey="foreign"),
            lambda d: d["readiness"]["final"]["views"]["frontiers"]["REALTIME"].update(nextOffset=3),
            lambda d: d["readiness"]["final"].update(verification=d["readiness"]["first"]["verification"]),
        ):
            damaged = deepcopy(docs)
            change(damaged)
            with self.assertRaises(ValueError):
                same_source.verify_wire(damaged.__getitem__)


if __name__ == "__main__":
    unittest.main()
