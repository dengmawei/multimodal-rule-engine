"""纯内存分段收据及反例。不会连接 Kafka、浏览器、代理或服务。"""

import json
import runpy
import unittest
from copy import deepcopy
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

import segment_host
from ledger import batch_owners, reconcile
from segment_host import verify_segments
from segments import Segments, canonical, terminal
from target_evidence import EVENTS, FIELDS, at_cutoff, verify_events

HERE = Path(__file__).resolve().parent


def fingerprint(n):
    return "sha256:" + format(n, "064x")


def contract():
    storage = {
        "spaceId": "lab",
        "runId": "run-1",
        "planFingerprint": fingerprint(10),
        "clusterId": "lab-cluster",
        "sourceTopic": "readings",
        "sourcePartition": 1,
        "startOffset": 7,
        "endOffsetExclusive": 13,
        "maxRecords": 1,
        "subscriber": "independent",
    }
    plan = {
        "version": "V1",
        "operationId": "run-1",
        "planFingerprint": fingerprint(10),
        "stages": [{"stageId": "compute", "partitions": 1}],
    }
    origins = [{"stage": "compute", "partition": "p0", "epoch": "2", "inheritedSequence": "0"}]
    source = [{"offset": p, "sha256": format(p, "064x")} for p in (6, 9, 12, 13)]
    return storage, plan, origins, source


def effect(n, lookup=False, confirmed=1, target="A"):
    return {
        "operation": "LOOKUP" if lookup else "SEND",
        "effect": "effect-" + sha256(f"{target}{n}".encode()).hexdigest(),
        "attempt": "attempt-" + sha256(f"send-{target}{n}".encode()).hexdigest(),
        "payloadDigest": fingerprint(n + 20),
        "elapsedNanos": 47,
        "target": target,
        "confirmed": confirmed,
    }


def snapshot(n, seq, offset, backlog, ops=(), values=()):
    part = {
        k: {"value": v}
        for k, v in zip(
            ("spaceId", "runScope", "version", "stageId", "partitionId"),
            ("lab", "run-1", "V1", "compute", "p0"),
            strict=True,
        )
    }
    head = {
        "partition": part,
        "ownerEpoch": 2 if seq else 0,
        "commitSeq": seq,
        "frameDigest": {"value": fingerprint(seq)},
    }
    return {
        "request": {"value": fingerprint(100 + n)},
        "nextOffset": offset,
        "stages": [{"head": head, "next": seq, "evidence": None}],
        "effects": list(ops),
        "subscribed": len(values),
        "values": list(values),
        "unresolved": backlog,
        "started": 10 * n,
        "observed": 10 * n + 3,
        "lanes": [],
    }


def receipts():
    return [
        snapshot(1, 0, 7, 0),
        snapshot(2, 1, 10, 1, [effect(1, False, 0), effect(1, True, 0), effect(1, target="dp")], ["0.7"]),
        snapshot(3, 1, 10, 1, [effect(1, True, 0)]),
        snapshot(4, 1, 10, 0, [effect(1, True)]),
        snapshot(5, 2, 13, 0, [effect(2), effect(2, target="dp")], ["0.8"]),
    ]


def receiver():
    puts = [
        {k: effect(n)[k] for k in ("effect", "attempt", "payloadDigest")} | {"value": value}
        for n, value in enumerate((0.7, 0.8), 1)
    ]
    first, second = (p["effect"] for p in puts)
    events = []
    for n, outcome, start, before, after, end in (
        (1, "MOVE", 20, 21, 22, 22),
        (1, "BLOCKED", 22, None, None, 23),
        (1, "BLOCKED", 31, None, None, 32),
        (1, "FOUND", 41, None, None, 42),
        (2, "MOVE", 50, 51, 51, 52),
    ):
        p = puts[n - 1]
        events.append(
            dict(
                zip(
                    FIELDS,
                    (
                        "PUT" if outcome == "MOVE" else "GET",
                        outcome,
                        "A",
                        p["effect"],
                        p["attempt"],
                        p["payloadDigest"],
                        start,
                        before,
                        after,
                        end,
                    ),
                    strict=True,
                )
            )
        )
    return {
        "puts": puts,
        "gets": [first] * 3,
        "applied": [first, second],
        "lost": first,
        "blocked": [first] * 2,
        "events": events,
    }


def write_events(folder, rows):
    (folder / EVENTS).write_bytes(
        "".join(
            "\t".join("-" if row[k] is None else str(row[k]) for k in FIELDS) + "\n" for row in rows
        ).encode("ascii")
    )


def replay(rows):
    state = Segments(*contract())
    for n, row in enumerate(rows, 1):
        state.accept(n, row)
    return state


class Protocol(unittest.TestCase):
    def test_fixed_backend_request_audit(self):
        # 后端专项另有负向探测。只用序号当作受控前后点，直接走固定版本的只读审计函数。
        audit = HERE.parents[3] / "control-service/src/test/scenarios/runtime-segments/audit.py"
        verify = runpy.run_path(str(audit))["verify_requests"]
        requests = []

        def add(number, purpose, status=200, code=None):
            point = len(requests)
            requests.append(
                {
                    "method": "GET" if purpose in ("lookup", "readback") else "POST",
                    "startNs": point,
                    "finishNs": point,
                    "segment": number,
                    "purpose": purpose,
                    "status": status,
                    "code": code,
                }
            )

        add(1, "negative-reader", 403, "FORBIDDEN")
        add(None, "negative-reviewer", 409, "CHANNEL_APPROVAL_REQUIRED")
        add(2, "negative-reviewer", 409, "CHANNEL_SEGMENT_CONFLICT")
        for n in range(1, 7):
            if n == 4:
                add(n, "advance", 503, "WORKER_PREPARATION_RESULT_UNKNOWN")
                add(n, "lookup", 503, "CHANNEL_RESULT_UNKNOWN")
                add(n, "lookup")
            else:
                add(n, "advance")
            add(n, "readback")
            if n == 3:
                add(1, "negative-reviewer", 409, "CHANNEL_SEGMENT_CONFLICT")
        add(7, "negative-reviewer", 409, "CHANNEL_COMPLETE")
        add(7, "negative-reviewer", 409, "RUN_PREPARATION_REQUIRED")
        verify(requests, 6)
        lookup = next(r for r in requests if r["purpose"] == "lookup")
        for change in ({"method": "POST", "purpose": "advance"}, {"segment": 5}, {"code": "OTHER"}):
            with self.assertRaises(ValueError):
                verify([r | change if r is lookup else r for r in requests], 6)

    def test_unexpected_dispatch_code(self):
        state = Segments(*contract())
        with self.assertRaisesRegex(ValueError, "unexpected dispatch failure"):
            state.step(lambda *_: (503, {"code": "OTHER"}))
        self.assertFalse(state.history)

    def test_probe_and_saved_originals(self):
        args = contract()
        state = Segments(*args)
        rows = receipts()
        calls = []

        def exchange(url, body):
            n = int(url.rsplit("/", 1)[1])
            require_body = (b"", None, None)[len(calls) % 3]
            self.assertEqual(body, require_body)
            self.assertEqual(
                url,
                "/api/control/spaces/lab/rules/stage-planner-v1/managed-runs/run-1/channel/segments/"
                + str(len(calls) // 3 + 1),
            )
            raw = rows[n - 1]
            calls.append(
                {
                    "method": "GET" if body is None else "POST",
                    "path": url,
                    "status": 200,
                    "sha256": sha256(canonical(raw).encode()).hexdigest(),
                }
            )
            return 200, deepcopy(raw)

        saved = []
        state.drive(exchange, 8, saved.append)
        self.assertTrue(state.complete)
        self.assertEqual([s["offsets"] for s in saved], [[], [9], [], [], [12]])
        self.assertEqual([s["drain"] for s in saved], [False, False, True, True, False])
        self.assertEqual(len(calls), 15)
        with self.assertRaisesRegex(ValueError, "complete"):
            state.step(exchange)
        result = terminal(state, receiver(), [0.7, 0.8])
        self.assertEqual((result["httpPuts"], result["httpGets"]), (2, 3))
        self.assertIn("p99", result["unverified"])
        self.assertNotIn("cutoff", result)
        data = {
            "storage": args[0],
            "runtimePlan": args[1],
            "signed": {"atDecision": {"origins": args[2]}},
            "input": args[3],
            "segments": saved,
            "segmentExchanges": calls,
            "receiver": receiver(),
            "activation": {"scenario": "PRESSURE"},
            "revoked": {"result": "INTERRUPTED"},
            "verified": result,
            "gateway": {"routes": [[r["method"], r["path"], "200", "200"] for r in calls]},
        }
        self.assertEqual(verify_segments(data, args[3]), result)
        for mutate in (
            lambda d: d["gateway"]["routes"].pop(),
            lambda d: d["segments"][1].update(first=9),
            lambda d: d["segments"][0].update(reads=1),
            lambda d: d["segmentExchanges"][0].update(sha256="forged"),
            lambda d: d["verified"].update(cutoff=True),
            lambda d: d["receiver"]["applied"].reverse(),
        ):
            bad = deepcopy(data)
            mutate(bad)
            with self.assertRaises(ValueError):
                verify_segments(bad, args[3])

    def test_delay_and_lookup_only(self):
        state = Segments(*contract())
        replies = iter([TimeoutError(), (503, None), (200, receipts()[0]), (200, receipts()[0])])
        calls = []

        def exchange(path, body):
            calls.append((path, body))
            value = next(replies)
            if isinstance(value, Exception):
                raise value
            return value

        with self.assertRaisesRegex(ValueError, "lookup unavailable"):
            state.step(exchange)
        self.assertEqual(state.history, [])
        state.step(exchange)
        self.assertEqual([b for _, b in calls], [b"", None, None, None])
        self.assertEqual(len({p for p, _ in calls}), 1)
        self.assertIsNone(state.history[0]["postStatus"])

    def test_mismatch_and_refusal(self):
        first = receipts()[0]
        for status, post, read in (
            (409, None, first),
            (200, first | {"observed": 99}, first),
            (200, first, first | {"unresolved": 1}),
        ):
            state = Segments(*contract())
            replies = iter([(status, post), (200, first), (200, read)])
            with self.assertRaises(ValueError):
                state.step(lambda *_, replies=replies: next(replies))
            self.assertEqual(state.history, [])

    def test_preparation_unknown_never_resubmits(self):
        state = Segments(*contract())
        calls = []

        def exchange(path, body):
            code = "WORKER_PREPARATION_RESULT_UNKNOWN" if body is not None else "CHANNEL_RESULT_UNKNOWN"
            calls.append((path, body, code))
            return 503, {"code": code}

        for _ in range(2):
            with self.assertRaisesRegex(ValueError, "lookup unavailable"):
                state.drive(exchange, 3, lambda _: self.fail("unknown segment advanced"))
        self.assertEqual(
            calls,
            [
                (state.path + "1", b"", "WORKER_PREPARATION_RESULT_UNKNOWN"),
                (state.path + "1", None, "CHANNEL_RESULT_UNKNOWN"),
                (state.path + "1", None, "CHANNEL_RESULT_UNKNOWN"),
            ],
        )
        self.assertEqual((state.cursor, state.history), (7, []))

    def test_authorized_end_still_drains(self):
        rows = receipts()
        rows[-1]["effects"][0]["confirmed"] = 0
        rows[-1]["unresolved"] = 1
        self.assertFalse(replay(rows).complete)
        rows.append(snapshot(6, 2, 13, 0, [effect(2, True)]))
        self.assertTrue(replay(rows).complete)
        with self.assertRaisesRegex(ValueError, "segment number"):
            replay(rows + [snapshot(7, 2, 13, 0)])

    def test_unclaimed_responsibility_may_send_after_lookup(self):
        rows = receipts()[:2]
        rows[1]["unresolved"] = 2
        rows.append(snapshot(3, 1, 10, 0, [effect(1, True), effect(2)]))
        self.assertEqual(replay(rows).cursor, 10)

    def test_empty_read_budget(self):
        state = Segments(*contract())
        with self.assertRaisesRegex(ValueError, "budget"):
            state.drive(lambda p, b: (200, snapshot(int(p.split("/")[-1]), 0, 7, 0)), 3, lambda _: None)
        self.assertEqual((state.cursor, state.complete, len(state.history)), (7, False, 3))

    def test_invalid_effect_stops_driver(self):
        state = replay(receipts()[:1])
        with self.assertRaisesRegex(ValueError, "backlog"):
            state.accept(2, receipts()[1] | {"unresolved": 0})
        with self.assertRaisesRegex(ValueError, "invalid segment"):
            state.step(lambda *_: self.fail("must not submit"))

    def test_crossed_segment(self):
        for n, change in (
            (0, lambda r: r.update(nextOffset=9)),
            (0, lambda r: r.update(nextOffset=13)),
            (1, lambda r: r.update(nextOffset=11)),
            (1, lambda r: r.update(unresolved=0)),
            (1, lambda r: r.update(stages=[])),
            (1, lambda r: r.update(subscribed=2)),
            (2, lambda r: r.update(nextOffset=13)),
            (2, lambda r: r.update(request={"value": fingerprint(102)})),
            (2, lambda r: r.update(started=19)),
            (2, lambda r: r["effects"][0].update(attempt="different")),
            (2, lambda r: r["effects"][0].update(payloadDigest=fingerprint(999))),
            (2, lambda r: r["effects"][0].update(operation="SEND")),
            (2, lambda r: r["stages"][0]["head"].update(frameDigest={"value": fingerprint(33)})),
            (2, lambda r: r["stages"][0]["head"].update(commitSeq=2)),
            (3, lambda r: r["effects"].append(effect(1, True))),
            (4, lambda r: r.update(nextOffset=14)),
            (4, lambda r: r.update(nextOffset=7)),
            (4, lambda r: r["stages"][0]["head"]["partition"]["runScope"].update(value="other")),
            (4, lambda r: r["stages"][0]["head"].update(ownerEpoch=3)),
            (4, lambda r: r["stages"][0].update(next=0)),
            (4, lambda r: r["effects"][0].update(attempt=effect(1)["attempt"])),
        ):
            with self.subTest(segment=n + 1, mutation=change):
                rows = receipts()
                change(rows[n])
                with self.assertRaises(ValueError):
                    replay(rows)

    def test_receiver_loss_or_duplicates(self):
        state = replay(receipts())
        for change in (
            lambda r: r["gets"].pop(),
            lambda r: r["puts"].append(r["puts"][0]),
            lambda r: r["puts"][1].update(attempt=effect(1)["attempt"]),
            lambda r: r["puts"][0].update(payloadDigest=fingerprint(999)),
            lambda r: r["puts"][0].update(value=0.8),
        ):
            raw = receiver()
            change(raw)
            with self.assertRaises(ValueError):
                terminal(state, raw, [0.7, 0.8])

    def test_captured_dto_shapes_only(self):
        # 仅锁定旧通道与分段通道共用的序列化字段。历史样本并非分段实测。
        for scenario in ("PRESSURE", "REALTIME"):
            raw = json.loads((HERE.parents[1] / "review/rehearsal" / f"local-{scenario}.json").read_bytes())
            storage = contract()[0] | {
                "runId": raw["runtimePlan"]["operationId"],
                "spaceId": raw["browser"]["space"],
                "planFingerprint": raw["runtimePlan"]["planFingerprint"],
                "startOffset": 0,
                "maxRecords": 4,
                "endOffsetExclusive": len(raw["input"]),
                "subscriber": None if scenario == "REALTIME" else "observer",
            }
            state = Segments(
                storage, raw["runtimePlan"], raw["signed"]["atDecision"]["origins"], raw["input"]
            )
            state.accept(1, raw["channel"])
            self.assertTrue(state.complete)


class Host(unittest.TestCase):
    def test_move_boundaries(self):
        data = receiver()
        verify_events(replay(receipts()).history, data)
        events = data["events"]
        first, second = data["applied"]
        self.assertEqual(at_cutoff(events, 20)["afterCutoff"], [first, second])
        self.assertEqual(at_cutoff(events, 21)["uncertain"], [first])
        self.assertEqual(at_cutoff(events, 22)["byCutoff"], [first])
        self.assertEqual(at_cutoff(events, 51)["byCutoff"], [first, second])
        self.assertEqual(at_cutoff(events, 51)["uncertain"], [])

    def test_target_evidence_conflicts(self):
        state = replay(receipts())
        for change in (
            lambda d: d.pop("events"),
            lambda d: d["events"].pop(),
            lambda d: d["events"].append(d["events"][0]),
            lambda d: d["events"][0].update(beforeMoveMs=None),
            lambda d: d["events"][0].update(afterMoveMs=20),
            lambda d: d["events"][0].update(receivedMs=19),
            lambda d: d["events"][1].update(beforeMoveMs=22, afterMoveMs=22),
            lambda d: d["events"][1].update(outcome="FOUND"),
            lambda d: d["events"][2].update(attempt=effect(2)["attempt"]),
            lambda d: d["events"][2].update(effect=effect(2)["effect"]),
            lambda d: d["events"][3].update(target="B"),
            lambda d: d["events"][4].update(payloadDigest=fingerprint(999)),
            lambda d: d["events"][4].update(decidedMs=54),
            lambda d: d["events"][4].update(outcome="REPEAT", beforeMoveMs=None, afterMoveMs=None),
        ):
            data = receiver()
            change(data)
            with self.assertRaises(ValueError):
                segment_host.audit_target(state, data, "PRESSURE")

    def test_receiver_files(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            key = "effect-" + "a" * 64
            (root / "put-requests.log").write_text(key + " original\n")
            (root / "lookup-requests.log").write_text((key + "\n") * 2)
            for name in ("blocked.log", "lost-receipt", "applied.log"):
                (root / name).write_text(key)
            raw = b'{"fields":{"value":0.7}}'
            (root / (key + ".effect")).write_bytes(raw)
            with self.assertRaises(FileNotFoundError):
                segment_host.receiver(root)
            events = receiver()["events"][:2] + receiver()["events"][3:4]
            for row in events:
                row.update(effect=key, attempt="original", payloadDigest="sha256:" + sha256(raw).hexdigest())
            write_events(root, events)
            actual = segment_host.receiver(root)
            self.assertEqual(actual["gets"], [key, key])
            self.assertEqual(
                actual["puts"],
                [
                    {
                        "effect": key,
                        "attempt": "original",
                        "value": 0.7,
                        "payloadDigest": "sha256:" + sha256(raw).hexdigest(),
                    }
                ],
            )
            (root / "applied.log").write_text((key + "\n") * 2)
            with self.assertRaisesRegex(ValueError, "independent effect"):
                segment_host.receiver(root)

    def test_isolated_entry(self):
        # 用保存的代理身份和受控的分段回执走现场入口。只替换进程、协议和文件边界。
        for mode in ("local", "hybrid"):
            with self.subTest(mode=mode), TemporaryDirectory() as folder:
                self.run_fake(mode, Path(folder))

    def test_unknown_proxy_codes(self):
        with TemporaryDirectory() as folder:
            self.run_fake("local", Path(folder), unknown=True)

    def test_unknown_recovers_only_by_get(self):
        with TemporaryDirectory() as folder:
            self.run_fake("local", Path(folder), unknown="recover")

    def run_fake(self, mode, folder, unknown=False):
        data = json.loads((HERE.parents[1] / "review/rehearsal" / f"{mode}-PRESSURE.json").read_bytes())
        plan = data["runtimePlan"]
        _, cluster, topic_id = data["catalog"]["sourceInstanceId"].split(".")
        storage = contract()[0] | {
            "spaceId": data["browser"]["space"],
            "runId": plan["operationId"],
            "planFingerprint": plan["planFingerprint"],
            "startOffset": 0,
            "maxRecords": 2,
            "clusterId": cluster,
            "journalId": "journal",
            "reserveBytes": 1,
        }
        del storage["endOffsetExclusive"]
        source = {
            "topic": "readings",
            "topicId": topic_id,
            "partition": 1,
            "end": 2,
            "rows": [{k: r[k] for k in ("offset", "sha256")} for r in data["input"]],
        }
        routes = data["gateway"]["routes"]
        routes[:] = [r for r in routes if not r[1].endswith("/channel")]
        rows = receipts()
        for row, cursor in zip(rows, (0, 1, 1, 1, 2), strict=True):
            row["nextOffset"] = cursor
            (stage,) = row["stages"]
            row["stages"] = deepcopy(data["channel"]["stages"])
            for item in row["stages"]:
                item["next"] = stage["next"]
                item["head"].update(
                    commitSeq=stage["next"],
                    ownerEpoch=min(stage["next"], 1),
                    frameDigest=stage["head"]["frameDigest"],
                )
        del data["channel"], data["verified"], data["revoked"]
        env = SimpleNamespace(
            facts=data,
            tools=SimpleNamespace(output=folder),
            space=storage["spaceId"],
            tokens={"reviewer": "fake"},
            ports={"nginx": 1},
            root=folder,
            record=lambda name, **fields: data.update({name: fields}),
        )
        (folder / "A").mkdir()
        (folder / "A/blocked.log").touch()

        def start(env):
            (approved,) = json.loads(service.encode([storage]))
            self.assertEqual(approved, storage | {"maxRecords": 1, "endOffsetExclusive": 2})
            env.record("signed", **data["signed"])
            self.fail("must not enter legacy channel")

        class ApiFailure(Exception):
            def __init__(self, code):
                self.status, self.code = 503, code

        revoked = False

        def request(port, token, path, body):
            nonlocal revoked
            self.assertEqual((port, token), (1, "fake"))
            if path.endswith("/commands/revoke"):
                revoked = True
                return {"result": "INTERRUPTED"}
            if path.endswith("/commands/prepare"):
                return data["signed"]
            if path.endswith(storage["runId"]):
                return {"interrupted": revoked}
            if unknown is True or unknown == "recover" and len(data["segmentExchanges"]) <= 2:
                raise ApiFailure(
                    "WORKER_PREPARATION_RESULT_UNKNOWN" if body is not None else "CHANNEL_RESULT_UNKNOWN"
                )
            routes.append(["GET" if body is None else "POST", path, "200", "200"])
            return rows[int(path.split("/")[-1]) - 1]

        service = SimpleNamespace(
            exercise=start,
            encode=json.dumps,
            REALTIME=False,
            SCENARIO="PRESSURE",
            call=request,
            ApiFailure=ApiFailure,
            topic_instance=lambda *_: topic_id,
        )
        with (
            patch.object(segment_host, "provision"),
            patch.object(segment_host, "read_source", return_value=source),
            patch.object(segment_host, "receiver", side_effect=lambda _: receiver()),
            patch.object(segment_host.time, "time_ns", return_value=data["input"][0]["append"] * 1_000_000),
            patch.object(segment_host.time, "sleep") as pause,
        ):
            if unknown is True:
                with self.assertRaisesRegex(ValueError, "lookup unavailable"):
                    segment_host.exercise(env, service)
                path = (
                    f"/api/control/spaces/{env.space}/rules/stage-planner-v1/managed-runs/"
                    f"{storage['runId']}/channel/segments/1"
                )
                self.assertEqual(
                    data["segmentExchanges"],
                    [
                        {
                            "method": "POST",
                            "path": path,
                            "status": 503,
                            "code": "WORKER_PREPARATION_RESULT_UNKNOWN",
                        },
                        *[{"method": "GET", "path": path, "status": 503, "code": "CHANNEL_RESULT_UNKNOWN"}]
                        * 3,
                    ],
                )
                self.assertEqual([c.args[0] for c in pause.call_args_list], [1, 2, 5])
                self.assertEqual(data["segments"], [])
                self.assertNotIn("verified", data)
                self.assertEqual(data["revoked"]["result"], "INTERRUPTED")
                return
            segment_host.exercise(env, service)
            if unknown == "recover":
                calls = data["segmentExchanges"]
                self.assertEqual(
                    [(r["method"], r["status"]) for r in calls[:4]],
                    [("POST", 503), ("GET", 503), ("GET", 200), ("GET", 200)],
                )
                self.assertEqual(len({c["path"] for c in calls[:4]}), 1)
                self.assertEqual([c.args[0] for c in pause.call_args_list], [1, 2])
                self.assertEqual(sum(c["method"] == "POST" for c in calls), 5)
                self.assertEqual(data["segments"][0]["postStatus"], 503)
                with self.assertRaisesRegex(ValueError, "segment confirmation"):
                    segment_host.verify(data)
                return
        self.assertTrue((folder / "A/lookup-resumed").exists())
        self.assertEqual(len(list(folder.glob("segment-*.json"))), 5)
        self.assertTrue(segment_host.verify(data)["terminalConsistent"])
        report = folder / "segmented.json"
        report.write_text(json.dumps(data))
        write_events(folder, data["receiver"]["events"])
        result = segment_host.replay_report(report, 21)
        self.assertEqual(result["httpMoveIntervals"]["uncertain"], [effect(1)["effect"]])
        self.assertIn("appliedAt", result["unverified"])
        self.assertEqual(len(result["frozenObservation"]["byCutoff"]), 2)
        for key, message in (("observation", "cutoff drift"), ("segmentClocks", "exchange clock")):
            bad = deepcopy(data)
            if key == "observation":
                bad[key]["cutoffMs"] += 1
            else:
                bad[key][1]["startMs"] -= 1
            report.write_text(json.dumps(bad))
            with self.assertRaisesRegex(ValueError, message):
                segment_host.replay_report(report)
        report.write_text(json.dumps(data))
        other = receiver()["events"]
        other[0].update(beforeMoveMs=22)
        write_events(folder, other)
        with self.assertRaisesRegex(ValueError, "saved receiver"):
            segment_host.replay_report(report, 21)
        (folder / EVENTS).write_bytes(b"PUT\tMOVE")
        with self.assertRaisesRegex(ValueError, "partial"):
            segment_host.replay_report(report, 21)
        for mutate in (
            lambda d: d["browser"].update(operationId="foreign"),
            lambda d: d["sourceRead"].update(topicId="replacement"),
            lambda d: d["sourceRead"]["rows"][0].update(sha256="0" * 64),
            lambda d: d["gateway"].update(actor="writer"),
            lambda d: d["gateway"]["routes"].append(["POST", "/channel", "200", "200"]),
        ):
            bad = deepcopy(data)
            mutate(bad)
            with self.assertRaises(ValueError):
                segment_host.verify(bad)


class FrameLedger(unittest.TestCase):
    def test_cross_segment_parent_and_sparse_input(self):
        plan, raw = [
            json.loads((HERE / "fixtures" / (name + ".json")).read_bytes())
            for name in ("expected", "observed")
        ]
        for d in (plan, raw):
            d["scope"].update(sourcePartition=0, startOffset=7, endOffsetExclusive=20, maxRecords=2)
            d["batches"] = [
                {
                    "batch": label,
                    "number": n,
                    "partition": 0,
                    "first": a,
                    "next": b,
                    "offsets": positions,
                    "drain": False,
                    "unresolved": 0,
                }
                for n, (label, a, b, positions) in enumerate(
                    (("empty", 7, 7, []), ("first", 7, 11, [9, 10]), ("second", 11, 20, [15, 19])), 1
                )
            ]
            d["input"][2]["offset"] = 15
            d["input"][3]["offset"] = 19
            for stage in d["stages"][2:]:
                stage["inputs"] = [[0, 15], [0, 19]]
            d["stages"][2]["parents"] = [["calculate", 0, 4]]
            d["stages"][3]["inputs"] = []
        raw["stages"][2]["committed"] = 131
        raw["stages"][3]["committed"] = 132
        raw["operations"][2].update(at=133, observed=140)
        raw["receiver"][2]["applied"] = 137
        self.assertEqual(reconcile(plan, raw)["drained"]["received"], 4)
        raw["stages"][0]["committed"] = raw["stages"][1]["committed"]
        for d in (plan, raw):
            d["stages"][0]["parents"] = [["out", 0, 8]]
        with self.assertRaisesRegex(ValueError, "cyclic"):
            reconcile(plan, raw)
        for d in (plan, raw):
            d["stages"][0]["parents"] = [["calculate", 0, 5]]
        with self.assertRaisesRegex(ValueError, "dependency"):
            reconcile(plan, raw)

    def test_explicit_drain_and_wrong_boundaries(self):
        args = contract()
        batches = [s | {"partition": 1, "batch": s["number"]} for s in replay(receipts()).history]
        self.assertEqual(batch_owners(args[0], batches), {(1, 9): 2, (1, 12): 5})
        for n, change in (
            (2, {"drain": False}),
            (2, {"offsets": [12], "next": 13}),
            (1, {"offsets": []}),
            (4, {"offsets": [13], "next": 14}),
            (4, {"unresolved": 1}),
            (4, {"number": 6}),
        ):
            bad = deepcopy(batches)
            bad[n].update(change)
            with self.assertRaises(ValueError):
                batch_owners(args[0], bad)


if __name__ == "__main__":
    unittest.main()
