"""仅在内存中驱动固定后端状态机，替换进程、网络、供数和时钟。旧签收只提供字段形状。"""

from contextlib import nullcontext
from copy import deepcopy
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import resident_check as audit
import resident_proxy as proxy
from resident_proxy import resident
from validity_gate import check_gate

HERE = Path(__file__).resolve().parent
CHANNEL = audit.CHANNEL


class Boundary:
    def record(self, name, **facts):
        self.facts[name] = facts

    def route(self, number, token, path, data=None, status=200):
        self.routes.append(["POST" if data else "GET", path, str(status), str(status)])
        if path.endswith("/prepare"):
            return self.facts["signed"]
        if path.endswith("/revoke"):
            if data:
                self.revoked = True
                if self.lost_revoke:
                    raise TimeoutError()
            return {"result": "INTERRUPTED"}
        return self.facts["signed"]["atDecision"] | {"interrupted": self.revoked}


class Host(proxy.ResidentGateway, Boundary):
    def __init__(self, root, mode, temp, fault, lost_revoke):
        self.root, self.routes = root, []
        self.ports = {"nginx": 9123}
        self.tokens = {"reviewer": "test-reviewer", "reader": "test-reader"}
        self.tools = SimpleNamespace(mode=mode, validity=False, fault=fault)
        self.revoked, self.lost_revoke = False, lost_revoke
        self.observe_browser = Mock()
        self.now = 10000
        scenario = "REALTIME" if temp else "PRESSURE"
        folder = HERE.parents[1] / "review/rehearsal/candidate-17cdcc3e"
        old = json.loads((folder / f"{mode}-{scenario}/segmented.json").read_bytes())
        self.facts = {k: old[k] for k in ("snapshot", "signed", "activation", "runtimePlan")}
        self.storage = old["storage"]
        self.base = audit.managed_path(self.storage)
        self.ready = dict(
            phase="READY", generation=1, request={"value": "sha256:" + "a" * 64}, readyAt=5,
            observed=10, emptyPolls=1, nextOffset=0, stages=old["segments"][0]["receipt"]["stages"],
            point=None if temp else {"initial": "MISSING", "position": 0},
            targets=[dict(target=t, revision="7", active=0, confirmed=0, inFlight=0, unknown=0,
                          blocked=False, backlog=0) for t in (["A"] if temp else ["A", "dp"])],
        )
        for stage in self.ready["stages"]:
            stage["head"].update(commitSeq=0, ownerEpoch=0)
            stage.update(next=0)
        (root / "A").mkdir()
        if fault:
            (root / "A/put-requests.log").write_text("one\n")

    def inspect(self, service, stamp):
        storage = self.storage
        self.facts["frozenSource"] = dict(
            spaceId=storage["spaceId"], clusterId=storage["clusterId"], topicId="test",
            sourceInstanceId="kafka." + storage["clusterId"] + ".test", topic=storage["sourceTopic"],
            partition=0, startOffset=0, endOffsetExclusive=50, batch="test", parserRevision="1",
            snapshotDigest="a" * 64, anchorMs=self.facts["anchorMs"],
        )
        self.facts.setdefault("inspections", []).append({"offsets": [0, 0], "start": stamp()})

    def clock(self, sequence, generation=1):
        source, storage = self.facts["frozenSource"], self.facts["approval"]
        due = self.facts["anchorMs"] + 135000
        expired = sequence == 4
        position = 0 if sequence < 3 else 50
        clock = dict(clockId="clock", runId=storage["runId"], validMillis=15000, throughMs=self.now - 1,
                     sourceKey=storage["validitySourceKey"], proofSha256=str(sequence) * 64)
        progress = dict(generation=generation, sequence=sequence, expected=2, valid=2 if sequence == 3 else 0,
                        nextOffset=position, ingressSeq=position, stageSeq=position, partition=0,
                        snapshot=source["snapshotDigest"], source=source["sourceInstanceId"],
                        wakeMs=self.now, submitMs=self.now, confirmedMs=self.now,
                        nextDueMs=due if sequence == 3 else None, expiries=int(expired))
        expiry = dict(sequence=sequence, state="UNKNOWN", dueMs=due, wakeMs=self.now) if expired else None
        return dict(validity=clock, progress=progress, lastExpiry=expiry)

    def responses(self, temp, fault):
        for method, path, status, code in (
            ("GET", CHANNEL, 404, "CHANNEL_NOT_OBSERVED"),
            ("POST", CHANNEL, 403, "FORBIDDEN"),
            ("POST", "/channel", 409, "CHANNEL_APPROVAL_REQUIRED"),
            ("POST", "/channel/segments/1", 409, "CHANNEL_APPROVAL_REQUIRED"),
        ):
            yield method, path, status, {"code": code}
        if fault:
            yield "POST", CHANNEL, 503, {"code": "WORKER_PREPARATION_RESULT_UNKNOWN"}
            yield "GET", CHANNEL, 503, {"code": "CHANNEL_RESULT_UNKNOWN"}
        else:
            yield "POST", CHANNEL, 200, dict(generation=1, phase="STARTING", request=self.ready["request"])
        yield "GET", CHANNEL, 200, self.ready
        if self.tools.validity:
            yield "GET", audit.VALIDITY, 403, {"code": "FORBIDDEN"}
            yield "GET", audit.VALIDITY, 200, self.clock(1)
            yield "GET", audit.VALIDITY, 200, self.clock(2)
        if fault:
            blocked = deepcopy(self.ready)
            blocked.update(nextOffset=18)
            blocked["targets"][0].update(unknown=1, inFlight=1, blocked=True, backlog=17)
            if not temp:
                blocked["targets"][1].update(confirmed=2)
            yield "GET", CHANNEL, 200, blocked
            yield "POST", CHANNEL + "/quiesce/1", 503, {"code": "CHANNEL_RESULT_UNKNOWN"}
            yield "GET", CHANNEL, 200, blocked | {"phase": "STOPPED"}
            yield "POST", CHANNEL + "/reopen/1", 503, {"code": "CHANNEL_RESULT_UNKNOWN"}
            yield "GET", CHANNEL, 200, blocked | {"generation": 2, "request": {"value": "sha256:" + "b" * 64}}
            yield "POST", CHANNEL + "/quiesce/1", 409, {"code": "CHANNEL_GENERATION_CONFLICT"}
        end = deepcopy(self.ready)
        end.update(phase="COMPLETED", nextOffset=67, generation=1 + int(fault))
        if fault:
            end["request"] = {"value": "sha256:" + "b" * 64}
        for item in end["targets"]:
            item["confirmed"] = 67 - int(temp)
        if not temp:
            end["point"]["state"] = "EXPIRED"
        if self.tools.validity:
            end["nextOffset"] = 50
            end["targets"][0]["confirmed"] = 49
            self.now = self.facts["anchorMs"] + 121000
            yield "GET", CHANNEL, 200, end | {"phase": "DRAINING"}
            yield "GET", audit.VALIDITY, 200, self.clock(3, end["generation"])
            self.now = self.facts["anchorMs"] + 135001
        yield "GET", CHANNEL, 200, end
        if self.tools.validity:
            yield "GET", audit.VALIDITY, 200, self.clock(4, end["generation"])
        yield "POST", CHANNEL + "/reopen/" + str(end["generation"]), 409, {"code": "RUN_PREPARATION_REQUIRED"}
        if self.tools.validity:
            yield "GET", audit.VALIDITY, 409, {"code": "RUN_PREPARATION_REQUIRED"}

    def connection(self, address, port, timeout):
        assert (address, port, timeout) == ("127.0.0.1", self.api, 60)
        method, suffix, status, body = next(self.calls)
        path = self.base + suffix

        def request(verb, url, payload, headers):
            assert (verb, url) == (method, path)
            assert payload == (None if method == "GET" else b"")
            assert headers["Authorization"] == "Bearer " + self.tokens["reader" if status == 403 else "reviewer"]
            self.routes.append([method, path, str(status), str(status)])

        response = SimpleNamespace(status=status, read=lambda: json.dumps(body).encode())
        return SimpleNamespace(request=request, getresponse=lambda: response, close=lambda: None)


class ResidentTest(unittest.TestCase):
    def drive(self, mode="local", temp=False, fault=True, lost_revoke=False, timed=False):
        with TemporaryDirectory() as folder:
            env = Host(Path(folder), mode, temp, fault, lost_revoke)
            env.tools.validity = timed
            env.calls = env.responses(temp, fault)

            def prepare(host):
                host.record("runtimePlan", **host.facts["runtimePlan"])
                resident.service.encode([host.storage])
                signed = resident.service.call(host.api, "test-reviewer", host.base + "/commands/prepare", {"initial": 1})
                resident.service.call(host.api, "test-reviewer", host.base + "/commands/prepare")
                resident.service.call(host.api, "test-reviewer", host.base)
                host.record("signed", **signed)

            def feed(host, ready):
                if timed:
                    check_gate(host.facts)
                host.facts["expected"] = list(range(49 if timed else 67 - int(temp)))

            with (
                patch.object(resident.service, "exercise", prepare),
                patch.object(resident.service, "REALTIME", temp, create=True),
                patch.object(resident.service, "topic_instance", return_value="test"),
                patch.object(resident, "stamp", lambda: [env.now, env.now * 1_000_000]),
                patch.object(resident, "wait_until", lambda _, __, row: setattr(env, "now", row["due"])),
                patch.object(resident, "inspect_scope", Host.inspect),
                patch.object(resident, "feed", side_effect=feed) as supply,
                patch.object(resident, "ReceiverWatch", return_value=nullcontext()),
                patch.object(resident.http.client, "HTTPConnection", env.connection),
                patch.object(resident.time, "sleep"),
            ):
                if lost_revoke:
                    with self.assertRaises(TimeoutError):
                        proxy.exercise(env)
                else:
                    proxy.exercise(env)
                    self.assertIsNone(next(env.calls, None))
                supply.assert_called_once_with(env, env.ready)
                env.observe_browser.assert_called_once()
            return env.facts, env.routes

    def test_normal_and_original_only_fault(self):
        for mode in ("local", "hybrid"):
            for temp in (False, True):
                for fault in (False, True):
                    with self.subTest(mode=mode, temp=temp, fault=fault):
                        data, routes = self.drive(mode, temp, fault)
                        audit.check_session(data)
                        audit.check_managed(data, routes)
                        self.assertEqual(data["approval"]["endOffsetExclusive"], 67)

    def test_unknown_revoke_only_queries_original(self):
        data, _ = self.drive(lost_revoke=True)
        self.assertEqual([(r["method"], r["status"]) for r in data["managed"] if r["path"].endswith("revoke")],
                         [("POST", None), ("GET", 200)])
        self.assertNotIn("revoked", data)

    def test_worker_ready_precedes_recovery(self):
        data, _ = self.drive()
        data["timing"] = []
        for key in ("ready", "restored"):
            view = data[key]
            heads = [[r["head"]["partition"]["stageId"]["value"], "p0", 0,
                      r["head"]["frameDigest"]["value"], 0] for r in view["stages"]]
            data["timing"].append(
                f"resident-ready request={view['request']['value']} generation={view['generation']} "
                f"sourcePartition=0 at=5 next={view['nextOffset']} heads={json.dumps(heads)}"
            )
        audit.check_ready_logs(data)
        data["stopped"]["stages"][0]["head"].update(commitSeq=1)
        with self.assertRaisesRegex(ValueError, "changed ready prefix"):
            audit.check_ready_logs(data)

    def test_two_reads_before_feed_and_expiry(self):
        for fault in (False, True):
            data, routes = self.drive("hybrid", temp=True, fault=fault, timed=True)
            audit.check_session(data)
            audit.check_managed(data, routes)
            check_gate(data)
            self.assertEqual(len(data["validityReads"]), 4)
            self.assertEqual(data["expiryRead"]["report"]["lastExpiry"]["state"], "UNKNOWN")
            self.assertEqual(data["expiryRead"]["report"]["lastExpiry"]["dueMs"], data["anchorMs"] + 135000)
            data["schedule"] = [{"sentMillis": data["anchorMs"]}]
            data["source"] = [
                [i, 0, {"deviceId": "D102" if i % 2 else "D101", "timestamp": data["anchorMs"] + i // 2 * 5000}]
                for i in range(50)
            ]
            expiry = data["expiryRead"]["report"]["lastExpiry"]
            audit.check_expiry(data, expiry)
            for mutate in (
                lambda d: d["expiryRead"]["report"]["progress"].update(expiries=2),
                lambda d: d["expiryRead"]["report"]["progress"].update(confirmedMs=100),
                lambda d: d["expiryRead"]["report"]["lastExpiry"].update(wakeMs=100),
                lambda d: d["liveRead"]["finish"].__setitem__(0, d["anchorMs"] + 135000),
                lambda d: d["source"][48][2].update(deviceId="D102"),
            ):
                bad = deepcopy(data)
                mutate(bad)
                with self.assertRaises(ValueError):
                    audit.check_expiry(bad, expiry)
            for mutate in (
                lambda d: d["gate"][1]["report"]["validity"].update(proofSha256="1" * 64),
                lambda d: d["gate"][1]["finish"].__setitem__(0, d["anchorMs"]),
                lambda d: d["gate"][0]["report"]["progress"].update(nextOffset=1),
            ):
                bad = deepcopy(data)
                mutate(bad)
                with self.assertRaises(ValueError):
                    check_gate(bad)

    def test_waiting_and_boundary_do_not_change_denominator(self):
        rows = [dict(target="A", index=i, delay=7 if i != 49 else None) for i in range(1, 50)]
        timed = audit.audit_resident.timed_http(rows)
        self.assertEqual(timed["interval"]["offsets"], list(range(1, 48)))
        self.assertEqual(timed["boundary"]["offsets"], [48, 49])
        self.assertEqual((timed["total"]["total"], timed["total"]["confirmed"]), (49, 48))
        with self.assertRaises(ValueError):
            audit.audit_resident.timed_http(rows + [dict(target="A", index=50, delay=0)])

    def test_ready_cut(self):
        data, _ = self.drive()
        for change in (dict(generation=2), dict(emptyPolls=0), dict(phase="STARTING"), dict(nextOffset=1),
                       dict(stages=[]), dict(targets=[]), dict(point={"initial": "MISSING", "position": 1})):
            with self.assertRaises(ValueError):
                audit.check_ready(data, data["ready"] | change)

    def test_reject_changed_history(self):
        data, _ = self.drive()
        for mutate in (
            lambda d: d["requests"][5].update(method="POST"),
            lambda d: d["requests"][2].update(code="UNKNOWN"),
            lambda d: d["requests"][6].update(view=1),
            lambda d: d["requests"].pop(),
            lambda d: d["stopped"].update(nextOffset=19),
            lambda d: d["restored"].update(generation=1),
            lambda d: d["final"]["targets"][0].update(backlog=1),
        ):
            bad = deepcopy(data)
            mutate(bad)
            with self.assertRaises(ValueError):
                audit.check_session(bad)

    def test_proxy_failure_and_foreign_grant(self):
        data, routes = self.drive()
        for mutate in (
            lambda r: r.pop(),
            lambda r: r[3].__setitem__(3, "-"),
            lambda r: r[4].__setitem__(2, "499"),
            lambda r: r[5].__setitem__(1, "/channel"),
        ):
            bad = deepcopy(routes)
            mutate(bad)
            with self.assertRaisesRegex(ValueError, "gateway managed"):
                audit.check_managed(data, bad)
        data["managed"][-1]["reply"] = {"result": "START"}
        with self.assertRaisesRegex(ValueError, "grant"):
            audit.check_managed(data, routes)

    def test_actual_move_and_lookup(self):
        row = dict(target="A", effect="e", attempt="a",
                   actions=[dict(operation="SEND"), dict(operation="LOOKUP", finding="CONFIRMED")])
        event = dict(target="A", effect="e", attempt="a", payloadDigest="sha256:" + sha256(b"x").hexdigest())
        events = [event | dict(outcome="MOVE", beforeMoveMs=12, afterMoveMs=14), event | dict(outcome="FOUND")]
        raw = {"received": {"e": {"payload": "x"}}}
        audit.check_moves([row], events, raw)
        self.assertEqual(row["moveMs"], [12, 14])
        for change in (dict(attempt="b"), dict(outcome="MOVE"), dict(payloadDigest="wrong")):
            with self.assertRaises(ValueError):
                audit.check_moves([row], [events[0], events[1] | change], raw)


if __name__ == "__main__":
    unittest.main()
