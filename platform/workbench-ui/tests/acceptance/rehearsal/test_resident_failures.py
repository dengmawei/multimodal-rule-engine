"""固定后端的受控失败账。只读写临时文件，不连接服务或 Kafka。"""

from base64 import b64encode
from contextlib import chdir, redirect_stdout
from copy import deepcopy
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import resident_check as proxy
import resident_proxy as host
from resident_check import audit_resident as backend


def encode(item):
    return json.dumps(item, separators=(",", ":"))


def packed(item):
    return b64encode(encode(item).encode()).decode()


def checksum(text):
    return sha256(text.encode()).hexdigest()


def pressure():
    """完整 67 笔和哨兵。接管前三笔，dp 第一笔确认、第二笔仅存迟到原件。"""
    names = ["s" + str(i) for i in range(5)]
    data = dict(
        mode="normal", round="offline", activation=dict(operationId="run"), originClock=[100000, 0],
        approval=dict(runId="run", spaceId="space", subscriber="observer", planFingerprint="plan",
                      resident=True, endOffsetExclusive=67, maxRecords=17, validMillis=15000, clusterId="c"),
        signed=dict(atDecision=dict(origins=[dict(stage=k, partition="p0") for k in names])),
        runtimePlan=dict(planFingerprint="plan", stages=[dict(stageId=k, partitions=1) for k in names]),
        views=[dict(request=dict(value="req"), generation=1)], timing=[], source=[], schedule=[], expected=[],
    )
    raw = dict(round="offline", eof={}, records=[], inputs={})

    def append(part, record, stamp=116000):
        offset = raw["eof"].get(str(part), 0)
        raw["records"].append([part, offset, 2, stamp, encode(record)])
        raw["eof"][str(part)] = offset + 1

    # 布局独立于被测推导。原头、后续批次都必须匹配本运行的物理分区。
    def batch(part, step=None, attempt=None):
        stage = {10: "channel-points", 11: "channel-subscription", 12: "channel-ingress"}[part]
        owner = "observer" if part == 11 else "run"
        scope = dict(stageId=dict(value=stage), partitionId=dict(value="p0"),
                     runScope=dict(value=owner), spaceId=dict(value="space"))
        n = raw["eof"].get(str(part), 0)
        row = dict(format="worker-partition-v1", writer=dict(partition=scope),
                   head=dict(partition=scope, commitSeq=n, nextPosition=n, frameDigest=dict(value=str(n))))
        if step:
            row["batch"] = dict(steps=[step], attemptId=dict(value=attempt))
        append(part, row)

    for part in (10, 11, 12):
        batch(part)
    previous = None
    for i in range(68):
        sample = 100500 + i * 200
        event = dict(deviceId="D101", timestamp=sample, properties=dict(inlet=0.5, outlet=1.0 + i / 4))
        digest = checksum(encode(event))
        tick = (sample - 100000) * 1000000
        data["source"].append([i, sample, event])
        data["schedule"].append(dict(index=i, due=sample, sentMillis=sample, sentNs=tick, tick=tick, sha256=digest))
        if i == 67:
            continue
        data["expected"].append(dict(index=i, inputs=[i], value=0.5 + i / 4))
        if i >= 3:
            continue
        reading = dict(timeSource="SAMPLE", report=dict(timestampMillis=sample), validForMillis=15000)
        batch(12, dict(
            source=packed(dict(source=packed(event), firstReceivedAtMillis=sample, takenAtMillis=sample)),
            trigger=dict(offset=i, sourceInstance=dict(value="kafka.c.t")),
            downstream=[dict(payload=packed(dict(readingJson=encode(reading))))],
        ))
        if i == 2:
            continue

        position = dict(stream=dict(sourceInstanceId="kafka.c.t"), position=i, partition=0)
        report = dict(position=position, payloadDigest="sha256:" + digest, timestampMillis=sample)
        text = encode(dict(reports=[report]))
        token = "sha256:" + checksum(text)
        raw["inputs"][token] = text
        output = "out" + str(i)
        update = "sha256:" + checksum(encode(["publication-point-v1", [output, "out1", "dp", "7", "VALUE"]]))
        payload = dict(outputId=output, updateId=update, objectId="P101", kind="VALUE", nodeId="out1",
                       fields=dict(value=0.5 + i / 4), eventTime=dict(epochSeconds=100, nanoAdjustment=tick))
        target = dict(targetId="dp", bindingVersion="7", payloadDigest="sha256:" + checksum(encode(payload)))
        scope = dict(stageId="s0", runScope="run", spaceId="space", partitionId="p0")
        frame = dict(commitSeq=i + 1, predecessor=dict(partition=scope, commitSeq=i, frameDigest=previous),
                     inputs=[dict(inputDigest=token)], handoffs=[], calculations=[dict(results=[dict(targets=[target])])])
        append(0, frame)
        previous = "sha256:" + checksum(encode(frame))
        attempt = dict(effectId="e" + str(i), attemptId="a" + str(i), outputId=output, target=target,
                       committed=dict(frameDigest=previous, commitSeq=i + 1))
        append(1, dict(kind="RESERVE", message=encode(attempt)))
        scope_text = f"request=req generation=1 sourcePartition=0 stage=s0 seq={i + 1}"
        finding = "CONFIRMED" if i == 0 else "NOT_APPLIED"
        data["timing"].extend([
            "resident-stage " + scope_text,
            f"resident-delivery {scope_text} target=dp operation=SEND finding={finding}",
        ])
        point = dict(point=dict(value="dp"), binding=dict(value="7"), payload=packed(payload))
        if i == 0:
            batch(10, dict(kind="INPUT", points=[point], source=packed(attempt),
                           trigger=dict(sourceInstance=dict(value="real"))))
            proof = dict(receiptId=update, confirmedAtMillis=sample + 4)
            append(1, dict(kind="CONFIRM", message=encode(attempt | dict(confirmation=proof))))
            batch(11, dict(kind="INPUT", source=packed(payload | {"value": 0.5})))
            timer = dict(invalidReason="EXPIRED", value=None, sampleTime="1970-01-01T00:01:40.500Z",
                         effectiveAt="1970-01-01T00:01:55.500Z")
            batch(10, dict(kind="TIMER", source=packed({}), points=[dict(payload=packed(timer))]))
            batch(11, dict(kind="INPUT", source=packed(timer)))
        else:
            trigger = dict(sourceInstance=dict(value="resident-point-late-v1"), itemId=dict(value="e1"), offset=2)
            batch(10, dict(kind="INPUT", changes=[], deliveries=[], downstream=[], trigger=trigger, points=[point],
                           source=packed(dict(original=packed(attempt), checkedAt=115701))), "a1")
    return data, raw


class FailureLedger(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory())).resolve()
        self.enterContext(chdir(self.root))
        self.enterContext(patch.object(proxy, "PLATFORM", self.root))
        self.folder = self.root / "target/round"
        self.folder.mkdir(parents=True)
        self.data, self.raw = pressure()

    def read(self, name):
        return json.loads((self.folder / name).read_bytes())

    def compare(self, message):
        report = self.folder / "resident.json"
        if not report.exists():
            report.write_text(encode(self.data), encoding="utf8")
            report.with_suffix(".private.json").write_text(encode(self.raw), encoding="utf8")
            with self.assertRaisesRegex(ValueError, message):
                proxy.replay(self.folder, save_ledger=True)
        # 直接调用固定版 CLI 写出的失败账，不由代理拼装预期。
        with patch.object(sys, "argv", ["audit_resident.py", str(report)]), redirect_stdout(StringIO()):
            with self.assertRaisesRegex(ValueError, message):
                backend.main()
        result = self.read("proxy-ledger.json")
        self.assertEqual(result, self.read("resident.ledger.json"))
        self.assertNotIn("reconciled", result)
        return result

    def test_unsettled_original_and_full_denominator(self):
        result = self.compare("point not applied")
        self.assertEqual(result["layout"], {"channel-points": 10, "channel-subscription": 11, "channel-ingress": 12})
        self.assertEqual(len(result["rows"]), 134)
        self.assertEqual(result["gaps"]["dp"], dict(total=67, confirmed=1, unsettled=2, notTaken=64,
                                                   expiredNotApplied=[1]))
        self.assertEqual(result["gaps"]["A"], dict(total=67, confirmed=0, unsettled=3, notTaken=64,
                                                  expiredNotApplied=[]))
        self.assertEqual(result["observedPoints"]["values"], 1)
        self.assertIsNone(result["metrics"]["dp"]["p99Millis"])
        late, = [r for r in result["rows"] if "expiredOriginal" in r]
        self.assertEqual((late["attempt"], late["delay"], late["expiredOriginal"]["checkedAt"]), ("a1", None, 115701))
        self.assertFalse({"confirmation", "pointCommit", "confirmedOffset"} & late.keys())

    def test_wrong_ingress_origin(self):
        self.raw["records"][2][0] = 10
        self.assertNotIn("layout", self.compare("wrong auxiliary partition"))

    def test_wrong_point_batch(self):
        late, = [r for r in self.raw["records"] if "resident-point-late-v1" in r[-1]]
        late[0] = 11
        self.compare("wrong auxiliary partition")

    def test_late_confirm_is_rejected(self):
        attempts = [json.loads(r[-1]) for r in self.raw["records"] if r[0] == 1]
        attempt = json.loads(attempts[-1]["message"])
        self.assertEqual(attempt["effectId"], "e1")
        attempt["confirmation"] = dict(receiptId="forged", confirmedAtMillis=115702)
        self.raw["records"].append([1, 3, 2, 115702, encode(dict(kind="CONFIRM", message=encode(attempt)))])
        self.raw["eof"]["1"] = 4
        result = self.compare("history cannot confirm")
        self.assertEqual(result["gaps"]["dp"]["confirmed"], 1)
        self.assertFalse(any(r["index"] == 1 and r["delay"] is not None for r in result["rows"]))

    def test_late_misreported_finding(self):
        self.data["timing"][-1] = self.data["timing"][-1].replace("NOT_APPLIED", "CONFIRMED")
        self.compare("history cannot confirm")

    def test_no_repeat_send(self):
        self.data["timing"].append(self.data["timing"][-1])
        self.compare("operation order")

    def test_incomplete_source_cannot_claim_metrics(self):
        self.data["source"].pop()
        result = self.compare("source incomplete")
        self.assertEqual((result["metrics"], result["gaps"]), ({}, {}))
        self.assertEqual(result["layout"]["channel-ingress"], 12)

    def test_failure_is_saved_and_propagated(self):
        env = SimpleNamespace(facts=self.data, root=self.root, id="offline", tools=SimpleNamespace(output=self.folder),
                              close=Mock(), trace=Mock(), audit=Mock(side_effect=ValueError("proxy error")))
        env.trace.finish.return_value = dict(aligned=True, settled=True)
        with (
            patch.object(host, "exercise", side_effect=TimeoutError("first failure")),
            patch.object(host, "collect") as collect,
            patch.object(host, "service_digests", return_value={}),
        ):
            (self.folder / "resident.private.json").write_text(encode(self.raw), encoding="utf8")
            with self.assertRaisesRegex(TimeoutError, "first failure"):
                host.run_resident(env)
        collect.assert_called_once()
        env.close.assert_called_once()
        self.assertEqual(self.read("resident.json")["gatewayFailure"], "ValueError")
        self.assertEqual(self.compare("point not applied")["gaps"]["dp"]["expiredNotApplied"], [1])

    def test_missing_private_stays_failed(self):
        (self.folder / "resident.json").write_text(encode(self.data), encoding="utf8")
        with self.assertRaises(FileNotFoundError):
            proxy.replay(self.folder, save_ledger=True)
        self.assertEqual(self.read("proxy-ledger.json"), {"failure": "FileNotFoundError", "metrics": {}, "gaps": {}})
        with self.assertRaises(FileExistsError):
            proxy.replay(self.folder, save_ledger=True)

    def test_proxy_failure_after_backend_success(self):
        for reason in ("failure", "captureFailure", "cleanupFailure", "gatewayFailure"):
            with self.subTest(reason=reason), patch.object(backend, "audit"):
                (self.folder / "resident.json").write_text(encode({reason: "OSError"}), encoding="utf8")
                (self.folder / "resident.private.json").write_text("{}", encoding="utf8")
                with self.assertRaisesRegex(ValueError, "failed resident round"):
                    proxy.replay(self.folder)


class TimingEvidence(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(TemporaryDirectory()))
        env = SimpleNamespace(root=root, facts={})
        control = "2026-12-29T13:00:03Z INFO : sampling-ready run=private graphAndPackagesUs=9 sessionUs=10"
        workbench = ("2026-12-29T13:00:02Z INFO : sampling-plan revision=1 draftDiscover=1 draftResolve=1 "
                     "draftUs=10 expandedPairs=1 expandedUs=23 plan=frozen")
        package = "\n".join(
            f"2026-12-29T13:00:0{i}Z INFO [private] : sampling-recheck approval=doc node=input phase={phase} "
            f"source={source} discovery=d content=c readUs=2 validationUs=3 unpackAndPlanUs=4 token=private"
            for i, (phase, source) in enumerate([("DISCOVER", "ISOLATED"), ("RESOLVE", "REUSED")])
        )
        lanes = ["compute"] + [f"delivery stage=s0 partition=p0 target={t} revision=7" for t in ("A", "dp")]
        worker = "\n".join(
            f"INFO : resident-cost request=r{i} generation={i} sourcePartition=0 lane={lane} "
            "elapsedUs=10 calls=3 callbackUs=6"
            for i in (1, 2) for lane in lanes
        )
        for name, text in (("control", control), ("workbench", workbench), ("package", package), ("worker", worker)):
            (root / (name + ".log")).write_text(text, encoding="utf8")
        host.collect_timings(env)
        self.original = "\n".join((control, workbench, package, worker))
        self.data = env.facts
        self.data.update(mode="fault", runtimePlan=dict(graphRevision="1", planFingerprint="frozen",
                                                        stages=[dict(stageId="s0")]))
        for i, key in enumerate(("ready", "restored"), 1):
            self.data[key] = dict(request=dict(value=f"r{i}"), generation=i,
                                  targets=[dict(target=k, revision="7") for k in ("A", "dp")])

    def test_backend_whitelist_and_generations(self):
        expected = sorted(host.resident.planning_costs(self.original), key=lambda row: row["at"])
        self.assertEqual(self.data["planningTimings"], expected)
        self.assertNotIn("private", encode(self.data))
        self.assertEqual(len(self.data["timing"]), 6)
        proxy.check_costs(self.data)
        self.data["mode"] = "normal"
        self.data["ready"]["targets"].pop()
        self.data["timing"] = self.data["timing"][:2]
        proxy.check_costs(self.data)

    def test_incomplete_or_foreign_planning(self):
        for change in (lambda rows: rows.reverse(), lambda rows: rows.pop(1), lambda rows: rows.pop(2),
                       lambda rows: rows[0].pop("validationUs"), lambda rows: rows[2].update(plan="foreign")):
            data = deepcopy(self.data)
            change(data["planningTimings"])
            with self.assertRaises(ValueError):
                proxy.check_costs(data)

    def test_missing_or_mismatched_lane(self):
        rows = self.data["timing"]
        for changed in (rows[:-1], rows + rows[:1], rows + ["RESIDENT_FAILED type=IllegalStateException"],
                        *[rows[:-1] + [rows[-1].replace(a, b)] for a, b in (
                            ("r2", "r1"), ("sourcePartition=0", "sourcePartition=1"), ("stage=s0", "stage=s9"),
                            ("target=dp", "target=A"), ("partition=p0", "partition=p1"), ("calls=3", "calls=-1"))]):
            with self.subTest(last=changed[-1]), self.assertRaises(ValueError):
                proxy.check_costs(self.data | {"timing": changed})


if __name__ == "__main__":
    unittest.main()
