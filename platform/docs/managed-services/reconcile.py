"""离线逐份核对同一运行的签发、分区头、读数和目标计时。不能代替四服务复测。"""
import json
import sys
from decimal import Decimal
from collections import Counter
from pathlib import Path


def require(value, reason):
    if not value:
        raise ValueError(reason)


def targets(sample, rows, run):
    channel = sample["channel"]
    seen = [item for row in rows for item in row["targets"]]
    if not seen:
        receipt = sample["verified"]
        require(not channel.get("effects") and receipt["mode"] == "DISCARD_AUDITED"
                and receipt["deliveryVerified"] is False and receipt["revoked"], "audit only")
        return {}

    require(sample["revoked"]["result"] == "INTERRUPTED" and sample["revoked"]["original"] == "START"
            and not channel["unresolved"], "unsettled")
    by_target = {item["targetId"]: item for item in seen}
    require(len(by_target) == len(seen), "duplicate target")
    totals = Counter()
    sends = {}
    confirmed = set()
    for effect in channel["effects"]:
        target = effect["target"]
        key = (target, effect["effect"], effect["attempt"])
        require(target in by_target and effect["elapsedNanos"] > 0, "unknown target or missing timing")
        totals[target] += effect["elapsedNanos"]
        if effect["operation"] == "SEND":
            require(key not in sends, "resend")
            sends[key] = effect
        else:
            require(effect["operation"] == "LOOKUP" and key in sends and key not in confirmed, "lookup")
        if effect["confirmed"]:
            require(effect["confirmed"] == 1 and key not in confirmed, "duplicated effect")
            confirmed.add(key)
    require(confirmed == set(sends) and len({k[:2] for k in sends}) == len(sends), "unmatched original")
    require(dict(Counter(k[0] for k in confirmed)) == {k: v["confirmed"] for k, v in by_target.items()}
            and all(not t["unknown"] and not t["inFlight"] and not t["backlog"]["items"] for t in seen),
            "target count")
    # 控制查询样本为每目标一个原尝试，不能将其中一笔的确认时刻挪用到其余效果。
    receipts = sample["attempts"]["receipts"]
    require(Counter(r["original"]["targetId"] for r in receipts) == Counter(by_target.keys()), "receipts")
    for receipt in receipts:
        original = receipt["original"]
        key = (original["targetId"], original["effectId"], original["attemptId"])
        require(key in confirmed and original["runId"] == run and receipt["receipt"] == "CONFIRMED"
                and receipt["sendCount"] == 1 and original["bindingRevision"] == by_target[key[0]]["bindingRevision"]
                and channel["started"] <= receipt["confirmedAtMillis"] <= channel["observed"], "attempt mismatch")
    return dict(totals)


def meter(sample, rows):
    channel, evidence = sample["channel"], sample["meterEvidence"]
    timely = evidence["timely"]
    expected = [20, 35, 55] if timely else [80, 6, 14, 100, 60]
    expected_offsets = [4] if timely else [3, 5, 6]
    require(channel["nextOffset"] == expected_offsets[-1]
            and evidence["sourceOffsets"] == list(range(expected_offsets[-1]))
            and [m["nextOffset"] for m in evidence["marks"]] == expected_offsets, "input positions")
    require(len(channel["intervals"]) == 2 * len(expected) and channel["late"] == 0, "interval count")
    events = [json.loads(item)["value"] for item in channel["intervals"]]
    fields = [x["payload"]["data"]["values"] for x in events if x["recordKind"] == "quantityInterval"]
    require([Decimal(f["quantity"]["data"]["value"]) for f in fields] == expected
            and len({f["intervalId"]["data"]["value"] for f in fields}) == len(expected), "delta amount")
    require(Counter(q["stage"] for q in channel["pending"]) == Counter(["shift", "day"]), "queue count")
    by_stage = {r["compute"]["stageId"]: r["window"] for r in rows}
    for stage, output, view in (("shift", "shifts", "SHIFT"), ("day", "days", "NATURAL_DAY")):
        proofs = [r for r in evidence["cutoffs"] if r["stage"] == stage]
        require(len(proofs) == (1 if timely or stage == "day" else 3), "cutoff count")
        for proof in proofs:
            require(proof["plannedMillis"] == proof["throughMillis"] + evidence["delayMillis"]
                    and any(m["throughMillis"] == proof["throughMillis"] + 1 and m["member"] == proof["member"]
                            and m["nextOffset"] == proof["nextOffset"] for m in evidence["marks"]), "cutoff")
        deadline = proofs[-1]["plannedMillis"]
        queue, = [q for q in channel["pending"] if q["stage"] == stage]
        first, last = queue["earliestTakeover"], queue["latestTakeover"]
        require(channel["started"] <= first <= last <= queue["lastSealed"] <= channel["observed"]
                and queue["lastSealed"] >= deadline == by_stage[stage]["cutoffMillis"], "settlement clock")
        if timely:
            require(last < deadline and queue["firstTakenAtMillis"] is None and queue["entries"] == 0
                    and by_stage[stage]["state"] == "FINAL", "pending timely input")
            report, = [json.loads(item)["value"] for item in channel[output]]
            values = report["payload"]["data"]["values"]
            require(report["recordKind"] == "periodFinal" and values["view"]["data"]["value"] == view
                    and int(values["cutoff"]["data"]["value"]) == deadline
                    and int(values["coveredMillis"]["data"]["value"]) == 86400000
                    and int(values["expectedMillis"]["data"]["value"]) == 86400000
                    and all(Decimal(values[k]["data"]["value"]) == sum(expected)
                            for k in ("knownQuantity", "totalQuantity")), "settlement mismatch")
        else:
            require(deadline < first == queue["firstTakenAtMillis"] and queue["entries"] == len(events)
                    and not channel[output] and by_stage[stage]["state"] == "WAITING", "historical settlement")


def verify(sample):
    draft = sample["draft"]
    plan = sample["runtimePlan"]
    run, version = plan["operationId"], plan["version"]
    signed, channel, progress = sample["signed"], sample["channel"], sample["progress"]
    require(draft["unapproved"] == 403 and draft["status"] == "PARTIAL" and draft["graph"] == plan["graphId"]
            and draft["revision"] == plan["graphRevision"] and sample["activation"]["operationId"] == run
            and all(plan[k] == sample["compiled"][k] for k in ("graphId", "graphRevision", "planFingerprint")),
            "revision mismatch")
    require(sample["publish"]["phase"] == sample["start"]["phase"] == "CONFIRMED"
            and sample["start"]["instance"] == "RUNNING" and signed["requestId"] == "prepare"
            and signed["operation"] == signed["result"] == "START"
            and signed["requestedVersion"] == signed["atDecision"]["activeVersion"] == version, "no start")
    stages = {stage["stageId"] for stage in plan["stages"]}
    rows = [item["progress"] for item in progress["items"]]
    for row in rows:
        context = row["window"]["context"]
        require(context["runId"] == run and context["graph"]["graphId"] == plan["graphId"]
                and context["graph"]["graphRevision"] == plan["graphRevision"]
                and context["graph"]["spaceId"] == row["compute"]["spaceId"], "mismatched progress")
    reads = {item["compute"]["stageId"]: item["compute"] for item in rows}
    grants = {origin["stage"]: origin for origin in signed["atDecision"]["origins"]}
    require(not progress["truncated"] and not progress["hasMore"] and stages == set(reads) == set(grants)
            and len(stages) == len(rows) == len(channel["stages"]) == len(plan["stages"])
            == len(signed["atDecision"]["origins"]) > 0, "incomplete stages")
    sequences = {}
    for stage in channel["stages"]:
        head = stage["head"]
        owner = {k: v["value"] for k, v in head["partition"].items()}
        name = owner["stageId"]
        grant, read = grants[name], reads[name]
        require(name not in sequences and read["spaceId"] == owner["spaceId"]
                and run == owner["runScope"] == read["runId"] and version == owner["version"] == read["version"]
                and read["partitionId"] == owner["partitionId"] == grant["partition"] == "p0"
                and int(read["ownerEpoch"]) == head["ownerEpoch"] == int(grant["epoch"]) > 0
                and int(read["committed"]) == head["commitSeq"] > int(grant["inheritedSequence"]) == 0
                and not read["unresolved"], "partition mismatch")
        sequences[name] = head["commitSeq"]
    if sample["activation"]["scenario"] == "METER":
        meter(sample, rows)
    return dict(scenario=sample["activation"]["scenario"], run=run, commits=list(sequences.values()),
                targetElapsedNanos=targets(sample, rows, run))


def joint(folder):
    # 七次独占环境。历史样本与独立全天班各有一个正式运行，另一次仅允许试算。
    rounds, graphs, operations = set(), set(), set()
    for name in ("pressure", "realtime", "window", "alarm", "meter", "meter_timely"):
        sample = json.loads((folder / (name + ".json")).read_bytes())
        summary = verify(sample)
        require(summary["scenario"] == name.split("_")[0].upper(), "scenario")
        plan, parent = sample["runtimePlan"], sample["parent"]
        require(all(plan[k] == parent[k] for k in ("operationId", "graphId", "graphRevision",
                                                  "version", "planFingerprint"))
                and parent["runScope"] == summary["run"] and parent["instance"] == "RUNNING"
                and parent["calculation"] == "INTERRUPTED" and parent["cause"] == "MANAGED_INTERRUPTED"
                and parent["controlRevision"] == parent["managedRevision"] == "2"
                and not parent.get("eventExpired") and not parent.get("stageCurve")
                and parent["actions"] == ["STOP"] and not parent["history"] and not parent["frames"],
                "stale parent")
        if name.startswith("meter"):
            require(sample["meterEvidence"]["timely"] == (name == "meter_timely"), "meter case")
        elif name == "pressure":
            redis, raw = sample["redis"], sample["raw"]
            require(redis["dedicatedInstances"] == 2 and redis["sameKeyIndependent"] and not redis["keysLeft"]
                    and raw["offsets"] == [2, None] and len(raw["payloadDigest"]) == 2
                    and raw["backup"]["state"] == "ENABLED" and sample["verified"]["subscribed"] == 2,
                    "missing raw or subscriber")
        rounds.add(sample["round"])
        graphs.add(plan["graphId"])
        operations.add(summary["run"])
        print(name, json.dumps(summary))
    require(len(operations) == len(graphs) == len(rounds) == 6, "reused operation")
    trial = json.loads((folder / "trial.json").read_bytes())
    require(trial["round"] not in rounds and trial["window"]["graph"] not in graphs
            and trial["trial"]["formal"] is False and trial["trial"]["report"]["passed"] is True
            and trial["trial"]["report"]["trial"]["outputMode"] == "ISOLATED"
            and not any(key in trial for key in ("activation", "signed", "channel", "attempts")), "trial mixed with run")
    print("trial", trial["window"]["graph"], "ISOLATED")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--joint"]:
        joint(Path(sys.argv[2]) if len(sys.argv) == 3 else Path(__file__).with_name("samples") / "joint")
        sys.exit(0)
    files = [Path(name) for name in sys.argv[1:]] or [
        Path(__file__).with_name("samples") / (name + ".json") for name in
        ("pressure-backup", "realtime-channel", "window-channel", "alarm-final", "meter-history", "meter-timely")]
    for path in files:
        print(path.name, json.dumps(verify(json.loads(path.read_bytes()))))
