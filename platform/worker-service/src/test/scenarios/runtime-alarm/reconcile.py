"""按 Kafka 回读原件核对告警来源、可信进度、机组键、上游原批和事件字节。"""
import base64
import hashlib
import json
import sys
from decimal import Decimal
from pathlib import Path


def digest(raw):
    return "sha256:" + hashlib.sha256(raw.encode()).hexdigest()


def unwrap(data):
    if isinstance(data, dict):
        if set(data) == {"value"}:
            return unwrap(data["value"])
        return {key: unwrap(value) for key, value in data.items()}
    if isinstance(data, list):
        return [unwrap(x) for x in data]
    return data


def fields(text):
    event = json.loads(text)
    assert not event["trace"] and event["value"]["entityKey"]["data"]["value"] == "G1"
    return {key: None if v["kind"] == "null" else v["data"].get("value", v["data"])
            for key, v in event["value"]["payload"]["data"]["values"].items()}


def check(path):
    groups = {}
    for line in path.read_text(encoding="utf8").splitlines():
        tag, raw = line.split(" ", 1)
        groups.setdefault(tag, []).append(raw)
    rows = groups["row"]
    marks = json.loads(groups["marks"][0])
    result = json.loads(groups["result"][0])
    lost = unwrap(json.loads(groups["lost"][0]))
    assert len(rows) == result["nextOffset"] == 15 and len(marks) == 22
    assert len({m["proofId"] for m in marks}) == 22 and lost["outcome"] == "UNKNOWN"
    payload = {digest(text): text for text in groups["payload"]}
    assert len(payload) == 34
    names = ["source", "condition", "sustained-alarm", "mapping", "count"]
    heads, frames, proofs, positions, progress = {}, {}, {}, {}, {}
    outputs = {name: [] for name in names}
    offset = marked = 0
    boundary = None
    for text, raw, image in zip(groups["frame"], groups["input"], groups["state"], strict=True):
        frame = json.loads(text)
        before = frame["predecessor"]
        part = before["partition"]
        stage = part["stageId"]
        index = names.index(stage)
        seq = int(frame["commitSeq"])
        assert frame["formatVersion"] == 2 and part["partitionId"] == "p0"
        assert seq == int(before["commitSeq"]) + 1 and seq == heads.get(stage, {}).get("commitSeq", 0) + 1
        if stage in heads:
            assert heads[stage]["frameDigest"] == before["frameDigest"]
            assert heads[stage]["partition"] == part
        heads[stage] = dict(partition=part, ownerEpoch=int(frame["ownerEpoch"]), commitSeq=seq, frameDigest=digest(text))
        frames[digest(text)] = frame
        state = json.loads(image)
        assert digest(image) == frame["stateDigest"] and unwrap(state["partition"]) == part
        assert len(frame["pendingActions"]) == sum(len(node["timers"]) for b in state["branches"] for node in b["nodes"])
        [item] = frame["inputs"]
        assert item == dict(channelId="input", position=str(seq - 1), nextPosition=str(seq), inputDigest=digest(raw))
        assert all(c["key"] == {"domain": "groups", "value": "G1"} for c in frame["calculations"])
        assert all(not r["targets"] for c in frame["calculations"] for r in c["results"])
        assert len(state["outputs"]) == sum(len(c["results"]) for c in frame["calculations"])
        if stage != "count":
            assert state["outputs"] == [payload.pop(h["payloadDigest"]) for h in frame["handoffs"]]
        outputs[stage].extend(state["outputs"])

        if stage == "source":
            taken = json.loads(raw)
            entry = taken["frame"]
            assert entry["takeoverSeq"] == seq
            if entry["action"] == "DATA":
                encoded = entry["source"]
                assert base64.urlsafe_b64decode(encoded + "==").decode() == rows[offset]
                report = json.loads(entry["readingJson"])["report"]
                assert int(report["position"]["position"]) == offset and report["payloadDigest"] == digest(rows[offset])
                positions[report["deviceId"]] = offset
                offset += 1
            else:
                proof = taken["proof"]
                assert proof == marks[marked] and proof["nextOffset"] == offset
                marked += 1
                device = proof["device"]
                assert proof["member"] == "P" + device[1:] and proof["partition"] == 0
                assert proof["throughMillis"] > progress.get(device, -1)
                progress[device] = proof["throughMillis"]
                for lane in entry["positions"]:
                    name = lane["lane"]["device"]["value"]
                    assert lane["next"] == offset and lane["lastOffset"] == positions[name]
                    assert lane["progressMillis"] == progress.get(name)
                minimum = min(progress.values()) if len(progress) == 2 else None
                if minimum != boundary:
                    assert entry["marker"]["progressMillis"] == minimum
                    proofs[seq] = entry
                    boundary = minimum
                else:
                    assert entry["marker"] is None
            assert entry["closedThrough"] == boundary
        else:
            upstream, marker, transfers = unwrap(json.loads(raw))
            prior = frames[upstream["frameDigest"]]
            assert prior["predecessor"]["partition"] == upstream["partition"]
            assert upstream["partition"]["stageId"] == names[index - 1]
            assert int(prior["commitSeq"]) == upstream["commitSeq"]
            assert marker == unwrap(proofs[marker["takeoverSeq"]])
            assert marker["closedThrough"] == state["branches"][0]["through"]
            assert prior["calculations"][0]["triggerId"] == frame["calculations"][0]["triggerId"]
            for ordinal, (transfer, edge) in enumerate(zip(transfers, prior["handoffs"], strict=True)):
                assert transfer["upstream"] == upstream and transfer["ordinal"] == ordinal
                assert transfer["route"] == edge and edge["destinationStage"] == stage
                calculation = prior["calculations"][edge["calculationIndex"]]
                assert transfer["triggerId"] == calculation["triggerId"]
                assert transfer["originalKey"] == calculation["key"] == edge["destinationKey"]

    assert not payload and offset == 15 and marked == 22 and len(proofs) == 11
    assert len(frames) == 81 and [len(outputs[n]) for n in names] == [15, 15, 2, 2, 1]
    for stage, evidence in zip(names, result["stages"], strict=True):
        assert heads[stage] == unwrap(evidence["head"])
        assert heads[stage]["frameDigest"] == digest(evidence["evidence"]["frame"])
    assert lost["candidate"]["frameDigest"] in frames
    assert lost["candidate"]["partition"]["stageId"] == "sustained-alarm" and lost["candidate"]["commitSeq"] == 6
    assert outputs["sustained-alarm"] == result["alarms"] and outputs["count"] == result["values"]

    # 独立按每泵最后一次实报核对 40 秒右开有效期，缺员时不能沿用旧均值。
    latest = {}
    for row, output in zip(rows, outputs["source"], strict=True):
        sample = json.loads(row)
        latest[sample["deviceId"]] = sample
        valid = [Decimal(str(r["properties"]["de"])) for r in latest.values()
                 if sample["timestamp"] < r["timestamp"] + 40000]
        snapshot = fields(output)
        assert snapshot["membersComplete"] == (len(valid) == 2)
        if len(valid) == 2:
            assert Decimal(snapshot["meanTemperature"]) == sum(valid) / 2
        else:
            assert snapshot["meanTemperature"] is None
    alarms = [fields(text) for text in result["alarms"]]
    assert [a["transition"] for a in alarms] == ["TRIGGERED", "RECOVERED"]
    assert [int(a["effectiveTime"]["epochSeconds"]) - 1798336800 for a in alarms] == [110, 200]
    assert alarms[0]["episodeId"] == alarms[1]["episodeId"] and alarms[0]["eventId"] != alarms[1]["eventId"]
    assert all(fields(text)["objectId"] is None for text in outputs["mapping"])
    [counts] = [fields(text) for text in result["values"]]
    assert [int(counts[name]) for name in ("triggers", "recoveries", "transitions")] == [1, 1, 2]
    assert counts["groups"] is None and counts["groupsStatus"] == "MISSING_OBJECT"
    print("frames", {stage: heads[stage]["commitSeq"] for stage in names}, "markers", marked, "handoffs", 34)
    print("sustained-alarm commit 6 confirmed once after lost reply")
    print("same episode TRIGGERED +110s RECOVERED +200s, counts 1/1/2, distinct MISSING_OBJECT")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("必须启用 Python 断言")
    check(Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).with_name("alarm.txt"))
