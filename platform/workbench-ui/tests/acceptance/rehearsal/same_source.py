"""两分钟共源证据的离线对账入口。只读冻结参照与分开导出的原件，不启动平台或生成实绩。"""

import argparse
import hashlib
import json
import sys
from itertools import pairwise
from pathlib import Path

import four_points
import wire_capture
from ledger import index, instant, require, valid_digest

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[3] / "build-support/local-integration/pump-samples/v2"))
import reference

BRANCHES = {
    "PRESSURE": {"pressure"},
    "REALTIME": {"realtime", "expiry"},
    "WINDOW": {"held"},
    "ALARM": {"candidate", "alarm", "trigger", "recover", "closing"},
    "ENERGY": {"energy"},
}
CLOCKS = {
    "PRESSURE": set(),
    "REALTIME": {"expire"},
    "WINDOW": {"progress"},
    "ALARM": {"timer", "progress"},
    "ENERGY": {"coverage"},
}
ROUNDS = ("solo", "joint", "restart")


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def canonical(row):
    return json.dumps(row, sort_keys=True, separators=(",", ":"), allow_nan=False)


def feed(mode):
    # 和 source.shared 共用唯一的原报序列化。逻辑 position 来自登记方式，不是 Kafka 的物理位点。
    data = reference.load("two-minutes")
    actions = list(reference.replay(data, mode))
    records = [json.dumps(a, separators=(",", ":")).encode() for a in actions if a["action"] == "sample"]
    rows = reference.calculate(data, mode)
    reference.compare(reference.read_csv(reference.EXPECTED / "two-minutes.csv"), rows)
    return actions, records, rows


def plan(mode):
    actions, records, rows = feed(mode)
    samples = [a for a in actions if a["action"] == "sample"]
    boundary = [a["id"] for a in samples if a["sample"] >= 120]
    require(len(samples) == 50 and boundary == ["s49", "s50"], "unexpected v2 boundary")
    return {
        "mode": mode,
        "case": "two-minutes",
        "version": "v2",
        "interval": [s["id"] for s in samples if s["sample"] < 120],
        "boundary": boundary,
        "sha256": sha(b"".join(records)),
        "oracleRows": len(rows),
        "branches": list(BRANCHES),
        "controls": [a for a in actions if a["action"] != "sample"],
    }


def scope_key(source):
    require(
        all(
            isinstance(source[k], str) and source[k].strip()
            for k in ("spaceId", "clusterId", "topic", "topicId", "batch", "parserRevision", "snapshotDigest")
        ),
        "incomplete source identity",
    )
    require(
        source["sourceInstanceId"] == "kafka." + source["clusterId"] + "." + source["topicId"]
        and valid_digest(source["snapshotDigest"].removeprefix("sha256:"))
        and all(instant(source[k]) for k in ("partition", "startOffset", "endOffsetExclusive"))
        and source["startOffset"] < source["endOffsetExclusive"],
        "invalid physical source",
    )
    return sha(canonical(source).encode())


def checked_feed(manifest, producer, readback, controls, actions, records, registration=None):
    """一次投料的物理前缀须有逐笔生产确认和独立读回，进度凭证与计量覆盖各自出具。"""
    source = manifest["source"]
    key = scope_key(source)
    wire = source.get("wireFormat")
    if wire is None:
        require(
            registration is None and not {"anchorMs", "registrationSha256"}.intersection(source),
            "missing wire format",
        )
    else:
        require(wire == four_points.FORMAT and registration is not None, "missing wire registration")
        bindings = four_points.mapping(source, registration, reference.ASSETS)
        encoded = four_points.encode(source, bindings, actions, records)
    for doc in (producer, readback):
        require(canonical(doc["source"]) == canonical(source), "different physical feed")
    require(
        readback["isolation"] == "read_committed" and readback["end"] == source["endOffsetExclusive"],
        "missing independent source end",
    )
    require(len(producer["rows"]) == len(readback["rows"]) == len(records) == 50, "source count")
    marks = {}
    if controls is not None:
        require(
            controls.keys() == {"source", "rows"} and canonical(controls["source"]) == canonical(source),
            "unexpected control assertion or source",
        )
        marks = index(controls["rows"], ("order",), "control")
        index(controls["rows"], ("proof",), "proof")
        require(list(marks) == [(a["order"],) for a in actions if a["action"] != "sample"], "control order")
    result = []
    n, cursor = 0, source["startOffset"]
    for a in actions:
        kind = a["action"]
        if kind == "sample":
            ack, read, raw = producer["rows"][n], readback["rows"][n], records[n]
            pos = read["offset"]
            require(instant(pos) and cursor <= pos < readback["end"], "wrong broker position")
            if wire:
                expected = four_points.check_readback(
                    a, encoded[a["order"] - 1], read, bindings[a["object"]]
                ) | {"offset": pos}
            else:
                require(read["raw"].encode() == raw, "wrong broker bytes")
                expected = {
                    "order": a["order"],
                    "id": a["id"],
                    "position": list(a["position"]),
                    "offset": pos,
                    "sha256": sha(raw),
                }
            require(canonical(ack) == canonical(expected), "original identity or digest")
            result.append(
                expected
                | {
                    "sourceKey": key,
                    "action": kind,
                    "at": a["at"],
                    "bucket": "interval" if a["sample"] < 120 else "boundary",
                }
            )
            n += 1
            cursor = pos + 1
        elif controls is not None:
            # [0,end) 关闭时同秒两台新报尚未接管，不能签发包含同刻的全量进度。
            mark = marks.pop((a["order"],), None)
            issuer = manifest["issuers"][kind]
            require(
                mark
                and issuer
                and valid_digest(mark["proof"])
                and mark
                == a
                | ({"atMs": source["anchorMs"] + a["at"] * 1000} if wire else {})
                | {
                    "issuer": issuer,
                    "proof": mark["proof"],
                    "nextOffset": cursor,
                },
                "missing or wrong control prefix",
            )
            result.append(mark | {"sourceKey": key})
    require(not marks and cursor == readback["end"], "extra control or wrong end")
    require([a["id"] for a in result if a.get("bucket") == "boundary"] == ["s49", "s50"], "boundary mismatch")
    return result


def business(row):
    # WAIT、候选、泵内分段和统计为判断/审计记录，不能计作外部交付。
    metric = row["metric"]
    return row["status"] == "FINAL" and (
        metric in ("pressure", "realtime", "alarm", "energy")
        or metric == "held"
        and row["object"] == reference.ASSETS["unit"]
    )


def expectations(branch, inputs, rows):
    """用参照的原始业务键绑定触发动作。键内不排序，也不能把同秒两次实时判断合成一次。"""
    selected = [a for a in inputs if a["action"] == "sample" or a["action"] in CLOCKS[branch]]
    groups = {a["order"]: [] for a in selected}
    samples = {a["id"]: a["order"] for a in selected if a["action"] == "sample"}
    marks = {(a["action"], str(a["at"])): a["order"] for a in selected if a["action"] != "sample"}
    for r in rows:
        metric = r["metric"]
        if metric not in BRANCHES[branch] and not (branch == "ALARM" and metric == "realtime"):
            continue
        if metric in ("pressure", "realtime"):
            order = samples[r["result"]]
        elif metric == "candidate":
            # 候选由当次成员替换后的有效实时判断触发，不能从周期快照补造。
            (match,) = [
                v
                for v in rows
                if v["metric"] == "realtime"
                and v["at"] == r["at"]
                and v["value"] == r["value"]
                and v["status"] == "FINAL"
            ]
            order = samples[match["result"]]
        else:
            kind = {"alarm": "timer", "energy": "coverage", "expiry": "expire"}.get(metric, "progress")
            order = marks[kind, r["at"]]
        groups[order].append(r)
    return [(a, groups[a["order"]]) for a in selected]


def check_endpoint(branch, stream, target, rows):
    expected = [r for r in rows if r["metric"] in BRANCHES[branch] and business(r)]
    require(target["scope"] == stream["scope"], "different endpoint or run")
    for items in (stream["sends"], target["applied"]):
        index(items, ("attempt",), "attempt")
        index(items, ("effect",), "effect")
        require(all(valid_digest(item["payloadSha256"]) for item in items), "missing payload digest")
        reference.compare(expected, [item["row"] for item in items])
    # 接收端独立导出每次生效，允许不同业务键交错，不能先去重再比较。
    require(
        index(stream["sends"], ("effect",), "send") == index(target["applied"], ("effect",), "apply"),
        "effect, attempt or payload mismatch",
    )
    return len(target["applied"])


def check_branch(branch, stream, target, expected, rows, restart):
    epochs = stream["epochs"]
    require(len(epochs) == (2 if restart else 1), "wrong restart evidence")
    index(epochs, ("instance",), "worker instance")
    commits = []
    for i, epoch in enumerate(epochs):
        require(instant(epoch["epoch"]) and epoch["epoch"] > 0 and epoch["commits"], "missing epoch")
        if i:
            prior = commits[-1]
            original = prior["input"]
            require(
                original["action"] == "sample"
                and original["bucket"] == "interval"
                and epoch["epoch"] > epochs[0]["epoch"]
                and epoch["resume"]
                == {
                    "head": prior["head"],
                    "nextOffset": original["offset"] + 1,
                    "replay": original,
                    "afterReplay": prior["head"],
                    "outputs": [],
                },
                "restart origin or replay changed",
            )
            require(
                any(c["input"].get("bucket") == "interval" for c in epoch["commits"]),
                "restart after interval",
            )
        else:
            require(epoch["resume"] is None, "unexpected recovery")
        commits.extend(epoch["commits"])
    index(commits, ("head",), "head")
    for commit, (action, wanted) in zip(commits, expected, strict=True):
        require(
            valid_digest(commit["head"])
            and instant(commit["observedMs"])
            and canonical(commit["input"]) == canonical(action),
            "missing, duplicate or foreign input",
        )
        reference.compare(wanted, commit["rows"])
        if "appendMs" in action or "atMs" in action:
            observed = action["appendMs"] if action["action"] == "sample" else action["atMs"]
            require(commit["observedMs"] >= observed, "commit before receipt or control")
    require(all(a["observedMs"] <= b["observedMs"] for a, b in pairwise(commits)), "clock reversed")
    # 共跑重叠按原报接管观察时刻核对，不能延长空闲会话来拼出重叠。
    times = [c["observedMs"] for c in commits if c["input"].get("bucket") == "interval"]
    require(0 < times[0] < times[-1], "missing input clocks")
    span = (commits[0]["observedMs"], commits[-1]["observedMs"])
    return (times[0], times[-1]), span, check_endpoint(branch, stream, target, rows)


def reader(folder):
    require(not (folder / "failed.json").exists(), "failed source round")

    def unique(pairs):
        obj = dict(pairs)
        require(len(obj) == len(pairs), "duplicate JSON key")
        return obj

    def read(name):
        doc = json.loads((folder / (name + ".json")).read_bytes(), object_pairs_hook=unique)
        if name == "manifest" and any(
            (folder / file).exists() for file in ("schedule.json", "readiness.json", "freeze.json")
        ):
            require(doc["source"].get("captureProtocol") == wire_capture.REALTIME, "realtime profile removed")
        return doc

    return read


def verify(folder):
    return reconcile(reader(folder))


def wire_plan(read):
    manifest = read("manifest")
    source = manifest["source"]
    actions, records, _ = feed(manifest["mode"])
    bindings = four_points.mapping(source, read("registration"), reference.ASSETS)
    encoded = four_points.encode(source, bindings, actions, records)
    return {
        "sourceKey": scope_key(source),
        "mode": manifest["mode"],
        "anchorMs": source["anchorMs"],
        "referenceSha256": source["referenceSha256"],
        "wireSha256": sha(b"".join(a["raw"].encode() for a in encoded if a["action"] == "sample")),
        "markersVerified": False,
        "actions": encoded,
    }


def check_capture(read, manifest, inputs):
    source = manifest["source"]
    if {"captureProtocol", "directoryMode", "directoryRevision"}.intersection(source):
        samples = [item for item in inputs if item["action"] == "sample"]
        wire_capture.audit(read, manifest, samples, wire_plan(read))
        return True
    return False


def verify_wire(read):
    """可先交付投料核账，不接收任何自报的签发结论。"""
    manifest = read("manifest")
    require(manifest["source"].get("wireFormat") == four_points.FORMAT, "missing wire format")
    actions, records, _ = feed(manifest["mode"])
    readback = read("readback")
    inputs = checked_feed(manifest, read("producer"), readback, None, actions, records, read("registration"))
    return {
        "wireConsistent": True,
        "captureConsistent": check_capture(read, manifest, inputs),
        "captureProtocol": manifest["source"].get("captureProtocol"),
        "currentStateVerified": False,
        "readinessVerified": False,
        "sourceKey": scope_key(manifest["source"]),
        "wireSha256": sha(b"".join(r["raw"].encode() for r in readback["rows"])),
        "markersVerified": False,
        "graphsVerified": False,
        "interval": [a for a in inputs if a["bucket"] == "interval"],
        "boundary": [a for a in inputs if a["bucket"] == "boundary"],
    }


def reconcile(read):
    manifest = read("manifest")
    mode = manifest["mode"]
    actions, records, rows = feed(mode)
    controls = read("controls")
    require(controls is not None, "missing control evidence")
    registration = read("registration") if "wireFormat" in manifest["source"] else None
    inputs = checked_feed(
        manifest, read("producer"), read("readback"), controls, actions, records, registration
    )
    check_capture(read, manifest, inputs)
    graphs = manifest["graphs"]
    require(set(graphs) == BRANCHES.keys(), "five graph revisions required")
    index(graphs.values(), ("graphId",), "graph")
    index(graphs.values(), ("endpoint",), "independent endpoint")
    require(
        all(
            g["graphRevision"]
            and g["version"]
            and g["bindingRevision"]
            and valid_digest(g["planFingerprint"].removeprefix("sha256:"))
            for g in graphs.values()
        ),
        "missing revision",
    )
    key = scope_key(manifest["source"])
    expected = {name: expectations(name, inputs, rows) for name in graphs}
    seen, totals, phases = set(), {}, []
    for phase in ROUNDS:
        streams, targets = read(phase + "/workers"), read(phase + "/targets")
        require(streams.keys() == targets.keys() == graphs.keys(), "missing or extra graph")
        windows, spans = [], []
        totals[phase] = {}
        for name, graph in graphs.items():
            stream = streams[name]
            run = stream["scope"]["runId"]
            require(
                run
                and run not in seen
                and stream["scope"]
                == graph
                | {
                    "sourceKey": key,
                    "runId": run,
                    "phase": phase,
                    "branch": name,
                },
                "run, plan or source mismatch",
            )
            seen.add(run)
            window, span, count = check_branch(
                name, stream, targets[name], expected[name], rows, phase == "restart"
            )
            windows.append(window)
            spans.append(span)
            totals[phase][name] = count
        if phase == "solo":
            require(all(a[1] < b[0] for a, b in pairwise(sorted(spans))), "not independent runs")
        else:
            require(max(a for a, _ in windows) < min(b for _, b in windows), "no shared running interval")
        phases.append((min(a for a, _ in spans), max(b for _, b in spans)))
    require(all(a[1] < b[0] for a, b in pairwise(sorted(phases))), "overlapping rounds")
    return {
        "offlineConsistent": True,
        "captureProtocol": manifest["source"].get("captureProtocol"),
        "currentStateVerified": False,
        "readinessVerified": False,
        "markersVerified": False,
        "mode": mode,
        "sourceKey": key,
        "interval": sum(i.get("bucket") == "interval" for i in inputs),
        "boundary": sum(i.get("bucket") == "boundary" for i in inputs),
        "matchedEffects": totals,
        "unverified": [
            "productionAdapters",
            "issuerAuthority",
            "durableRecovery",
            "liveTargets",
            "endToEndClocks",
            "load",
        ],
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--plan", choices=("local", "external"))
    group.add_argument("--evidence", type=Path)
    group.add_argument("--encode", type=Path, help="从冻结登记和时间锚导出投料计划")
    group.add_argument("--check-wire", type=Path, help="只核对生产确认与独立源回读")
    parser.add_argument("--output", type=Path, help="写入新文件，避免管道转换编码")
    args = parser.parse_args()
    if args.plan:
        result = plan(args.plan)
    elif args.encode:
        result = wire_plan(reader(args.encode))
    elif args.check_wire:
        result = verify_wire(reader(args.check_wire))
    else:
        result = verify(args.evidence)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.output:
        with args.output.open("x", encoding="utf8", newline="\n") as output:
            output.write(text + "\n")
    else:
        print(text)
