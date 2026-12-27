"""离线逐份核对同一运行的签发、分区头、读数和目标计时。不能代替四服务复测。"""
import json
import sys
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
    return dict(scenario=sample["activation"]["scenario"], run=run, commits=list(sequences.values()),
                targetElapsedNanos=targets(sample, rows, run))


if __name__ == "__main__":
    files = [Path(name) for name in sys.argv[1:]] or [
        Path(__file__).with_name("samples") / (name + ".json") for name in
        ("pressure-backup", "realtime-channel", "window-channel", "alarm-final", "meter-history", "meter-timely")]
    for path in files:
        print(path.name, json.dumps(verify(json.loads(path.read_bytes()))))
