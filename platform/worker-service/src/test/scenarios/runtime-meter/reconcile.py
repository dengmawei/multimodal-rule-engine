"""逐批复核两个独立报告分支，仅读取 Worker 回读件和算子对账基线。"""
import base64
import csv
import hashlib
import json
import sys
from decimal import Decimal
from pathlib import Path

HOME = Path(__file__).resolve().parent
KEY = {"domain": "devices", "value": "P1.reading"}
STAGES = ("source", "delta", "shift", "day")


def digest(raw):
    return "sha256:" + hashlib.sha256(raw.encode()).hexdigest()


def unwrap(obj):
    if isinstance(obj, dict):
        if list(obj) == ["value"]:
            return obj["value"]
        return {key: unwrap(value) for key, value in obj.items()}
    return obj


def parse(raw):
    groups = {name: [] for name in STAGES}
    meta = {"rows": []}
    for line in raw.splitlines():
        key, value = line.split(" ", 1)
        if key == "frame":
            stage = json.loads(value)["predecessor"]["partition"]["stageId"]
            item = [value]
            groups[stage].append(item)
        elif key in ("input", "state", "payload"):
            item.append(value)
        elif key == "row":
            meta["rows"].append(value)
        else:
            assert key not in meta
            meta[key] = value if key == "case" else json.loads(value)
    return groups, meta


def reports(raw):
    rows = []
    for original in raw:
        event = json.loads(original)["value"]
        row = {"kind": event["recordKind"]}
        for k, v in event["payload"]["data"]["values"].items():
            row[k] = None if v["kind"] == "null" else unwrap(v["data"])
        rows.append(row)
    return ([r for r in rows if r["kind"] == "periodFinal"],
            [r for r in rows if r["kind"] == "intervalEvidence"])


def reconcile(name, directory, baseline):
    groups, data = parse((directory / (name + ".txt")).read_text(encoding="utf8"))
    result = data["result"]
    count = len(data["rows"])
    assert name == data["case"] and count == result["nextOffset"] == len(data["marks"])
    assert [len(g) for g in groups.values()] == [2*count, 2*count, 2*count+1, 2*count-1]
    assert len(result["stages"]) == 4 and len(result["pending"]) == 2 and not result["late"]
    heads, routes, outputs = {}, {stage: [] for stage in STAGES}, {}
    for stage, summary in zip(STAGES, result["stages"]):
        heads[stage], outputs[stage] = [], []
        for seq, (raw, source, image, *payloads) in enumerate(groups[stage], 1):
            frame, state = json.loads(raw), json.loads(image)
            before = frame["predecessor"]
            assert before["partition"] == unwrap(state["partition"])
            assert before["partition"]["partitionId"] == "p0"
            assert frame["formatVersion"] == 2 and int(frame["commitSeq"]) == seq
            assert int(before["commitSeq"]) == seq-1
            if seq > 1:
                assert before["frameDigest"] == heads[stage][-1]["frameDigest"]
                assert before["partition"] == heads[stage][-1]["partition"]
                assert int(before["ownerEpoch"]) == heads[stage][-1]["ownerEpoch"]
            head = dict(partition=before["partition"], ownerEpoch=int(frame["ownerEpoch"]),
                        commitSeq=seq, frameDigest=digest(raw))
            heads[stage].append(head)
            assert frame["stateDigest"] == digest(image)
            assert frame["inputs"] == [dict(channelId="input", position=str(seq-1),
                                           nextPosition=str(seq), inputDigest=digest(source))]
            outputs[stage].extend(state["outputs"])
            ids = []
            for calc in frame["calculations"]:
                assert calc["key"] == KEY
                for item in calc["results"]:
                    assert not item["targets"]
                    ids.append(item["resultKey"])
            assert ids == [json.loads(row)["eventId"] for row in state["outputs"]]
            assert len(payloads) == len(frame["handoffs"])
            if stage == "delta":
                assert payloads[::2] == payloads[1::2] == state["outputs"]
                assert [r["destinationStage"] for r in frame["handoffs"]] == ["shift", "day"]*len(state["outputs"])
            for i, route in enumerate(frame["handoffs"]):
                assert route["payloadDigest"] == digest(payloads[i])
                assert route["destinationPartition"] == "p0" and route["destinationKey"] == KEY
                trigger = frame["calculations"][route["calculationIndex"]]["triggerId"]
                routes[route["destinationStage"]].append(dict(formatVersion=2, upstream=head, ordinal=i,
                    originalKey=KEY, triggerId=trigger, route=route))
        assert summary["next"] == len(heads[stage]) and unwrap(summary["head"]) == head
        assert summary["evidence"]["frame"] == raw

    for i, row in enumerate(data["rows"]):
        taken = json.loads(groups["source"][2*i][1])["frame"]
        assert base64.b64decode(taken["source"]).decode() == row
        reading = json.loads(taken["readingJson"])
        report = reading["report"]
        assert int(reading["takenAtMillis"]) == taken["recordedAtMillis"]
        assert int(report["timestampMillis"]) == json.loads(row)["timestamp"]
        assert report["deviceId"] == "D1" and report["position"]["partition"] == 0
        assert int(report["position"]["position"]) == i and digest(row) == report["payloadDigest"]
        assert groups["source"][2*i][3:] == json.loads(groups["source"][2*i][2])["outputs"]
        assert groups["source"][2*i+1][3] == groups["source"][2*i+1][1]
        marker = json.loads(groups["source"][2*i+1][1])
        assert marker["proof"] == data["marks"][i]
        assert marker["proof"]["device"] == "D1" and marker["proof"]["member"] == "P1"
        assert marker["proof"]["nextOffset"] == i+1
        assert marker["frame"]["closedThrough"] == marker["proof"]["throughMillis"]
    assert [unwrap(json.loads(row[1])) for row in groups["delta"]] == routes["delta"]
    assert outputs["delta"] == result["intervals"]
    for stage in ("shift", "day"):
        transfers, times, seals = [], [], []
        prior = None
        for (raw, source, image, *_), head in zip(groups[stage], heads[stage]):
            receipt = unwrap(json.loads(source))
            assert receipt["priorSeal"] == prior
            at = receipt["takenAtMillis"]
            proof = receipt["cutoff"]
            if proof:
                assert receipt["transfer"] is None and at >= proof["plannedMillis"]
                assert proof["plannedMillis"] == proof["throughMillis"] + 300000
                assert receipt["upstream"] == heads["delta"][2*proof["nextOffset"]-1]
                prior, sealed = head, at
                seals.append(proof)
            else:
                assert receipt["transfer"]["upstream"] == receipt["upstream"]
                transfers.append(receipt["transfer"])
                times.append(at)
        assert transfers == routes[stage]
        assert times == sorted(times)
        assert seals == [p for p in data["cutoffs"] if p["stage"] == stage]
        assert outputs[stage] == result[stage+"s"]
        pending = json.loads(image)["branches"][0]["pending"]
        for entry in pending:
            item = entry["frame"]
            assert base64.b64decode(item["source"]).decode() == groups[stage][item["takeoverSeq"]-1][1]
        first = min((v["frame"]["recordedAtMillis"] for v in pending), default=None)
        assert dict(stage=stage, member="P1", entries=len(pending), firstTakenAtMillis=first,
                    earliestTakeover=min(times), latestTakeover=max(times), lastSealed=sealed) in result["pending"]
        if name == "historical":
            assert len(pending) == len(transfers) == 10 and not outputs[stage]
        else:
            assert not pending
        if name == "late":
            assert times[2:4] == [29160000, 29160000]
    if name == "late":
        lost = unwrap(data["lost"])
        assert lost["outcome"] == "UNKNOWN" and lost["candidate"] == heads["shift"][3]
        assert lost["before"] == heads["shift"][2]

    frames = sum(map(len, groups.values()))
    if name == "historical":
        print(name, frames, "frames, pending 10/10")
        return
    expected = baseline["shifts-"+name]
    periods, errors = reports(outputs["shift"])
    days, gaps = reports(outputs["day"])
    quantities = [Decimal(v["knownQuantity"]) for v in periods]
    assert quantities == [Decimal(expected[f"shift{i}_kWh"]) for i in (1, 2, 3)]
    assert sum(quantities) == Decimal(expected["assigned_kWh"])
    assert len(days) == 1 and Decimal(days[0]["knownQuantity"]) == Decimal(expected["direct_day_known_kWh"])
    if name == "replacement":
        assert len(errors) == len(gaps) == 1 and errors[0]["intervalId"] == gaps[0]["intervalId"]
        assert errors[0]["reason"] == "MISSING_TERMINAL" and days[0]["totalQuantity"] is None
        assert int(gaps[0]["end"]) - int(gaps[0]["start"]) == int(expected["unknown_minutes"])*60000
    else:
        assert not gaps and Decimal(days[0]["totalQuantity"]) == Decimal(expected["direct_day_full_kWh"])
        if name == "normal":
            assert not errors
        else:
            key = "unallocated" if name == "missing" else "after_cutoff"
            assert len(errors) == 1 and errors[0]["category"] == key.upper()
            assert Decimal(errors[0]["quantity"]) == Decimal(expected[key+"_kWh"])
    print(name, frames, "frames, shifts", *quantities, "day", days[0]["totalQuantity"])


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Assertions required")
    with (HOME.parents[4] / "operator-examples/meter-shift/verify/reconciliation.csv").open(encoding="utf-8-sig") as f:
        oracle = {r["case"]: r for r in csv.DictReader(f)}
    for case in ("normal", "missing", "late", "replacement", "historical"):
        reconcile(case, Path(sys.argv[1]) if len(sys.argv) > 1 else HOME, oracle)
