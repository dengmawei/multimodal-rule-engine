"""离线核对独立 Kafka 回读及对应原件，只使用 Python 标准库。"""
import base64
import hashlib
import json
import sys
from decimal import Decimal
from pathlib import Path


def digest(raw):
    return "sha256:" + hashlib.sha256(raw if isinstance(raw, bytes) else raw.encode()).hexdigest()


def check(lines, name, expected):
    records = [s[len(name) + 1:] for s in lines if s.startswith(name + " ")]

    def rows(tag):
        return [s[len(tag) + 1:] for s in records if s.startswith(tag + "=")]

    frames = rows("frame")
    # 两次截止的来源状态均为空，摘要可以相同，逐帧比对而不按摘要去重。
    states = rows("state")
    payloads = {digest(body): json.loads(body) for body in rows("payload")}
    transfers = {digest(body): json.loads(body) for body in rows("transfer")}
    inputs = {digest(body): json.loads(body) for body in rows("input")}
    sources = [s.split(" ", 3) for s in records if s.startswith("source ")]
    assert len(frames) == len(states) == 14 and len(inputs) == 6 and len(sources) == 4
    assert len(payloads) == len(transfers) == 8
    assert len([s for s in records if s.startswith("pass=") and "registered=14" in s]) == 2
    counts = {"source": 0, "window": 0, "equal": 0}
    routed = {"window": [], "equal": []}
    last = {}
    closed = set()
    accepted = {"P101": [], "P102": []}
    offset = 0
    late = 0
    for body, snapshot in zip(frames, states, strict=True):
        frame = json.loads(body)
        before = frame["predecessor"]
        part = before["partition"]
        stage = part["stageId"]
        seq = counts[stage] + 1
        counts[stage] = seq
        assert part["partitionId"] == "p0" and part["runScope"] == "op-" + name
        assert frame["formatVersion"] == 2 and int(frame["commitSeq"]) == seq
        assert before == last.get(stage, before) and int(before["commitSeq"]) == seq - 1
        ref = dict(partition=part, ownerEpoch=frame["ownerEpoch"], commitSeq=str(seq), frameDigest=digest(body))
        last[stage] = ref
        assert frame["stateDigest"] == digest(snapshot)
        state = json.loads(snapshot)
        assert state["partition"]["stageId"]["value"] == stage
        assert len(frame["pendingActions"]) == sum(len(node["timers"]) for b in state["branches"] for node in b["nodes"])
        [item] = frame["inputs"]
        assert item["channelId"] == "input" and int(item["position"]) == seq - 1 and int(item["nextPosition"]) == seq
        calc = frame["calculations"][0]
        key = calc["key"]["value"]
        assert all(not r["targets"] for c in frame["calculations"] for r in c["results"])
        if stage == "source":
            assert item["inputDigest"] in inputs, "source input digest"
            original = inputs.pop(item["inputDigest"])
            taken = original["frame"]
            assert key == taken["subject"]["value"] and seq == taken["takeoverSeq"]
            assert taken["sourceProgressMillis"] is None
            if taken["action"] == "DATA":
                _, at, first, text = sources[offset]
                raw = base64.b64decode(taken["source"], validate=True)
                reading = json.loads(taken["readingJson"])
                report = reading["report"]
                assert raw.decode().strip() == text and digest(raw) == report["payloadDigest"]
                assert int(at) == offset == int(report["position"]["position"])
                assert int(first) == int(reading["firstReceivedAtMillis"]) <= taken["recordedAtMillis"]
                event = json.loads(raw)
                assert report["deviceId"] == event["deviceId"] and event["timestamp"] == int(report["timestampMillis"])
                assert key == {"D1": "P101", "D2": "P102"}[event["deviceId"]]
                if key in closed:
                    late += 1
                else:
                    accepted[key].append((event["timestamp"], event["properties"]["de"]))
                offset += 1
            else:
                assert taken["action"] == "CUTOFF" and key not in closed
                mark = original["proof"]
                assert key == mark["member"] and mark["nextOffset"] == offset == (4 if name == "timely" else 3)
                assert mark["throughMillis"] == taken["closedThrough"] == 10000
                assert mark["plannedMillis"] == taken["marker"]["cutoffMillis"] <= taken["recordedAtMillis"]
                assert taken["marker"]["progressMillis"] is None and mark["proofId"] == calc["triggerId"]
                closed.add(key)
        else:
            assert item["inputDigest"] in transfers, "transfer digest"
            transfer = transfers.pop(item["inputDigest"])
            assert transfer == routed[stage].pop(0)
            assert transfer["route"]["destinationKey"] == calc["key"] and transfer["triggerId"] == calc["triggerId"]
        for ordinal, route in enumerate(frame["handoffs"]):
            assert route["payloadDigest"] in payloads, "handoff payload digest"
            payload = payloads.pop(route["payloadDigest"])
            if stage == "source":
                assert original == payload["source"]
            if payload["event"] is not None:
                assert payload["event"] in state["outputs"]
            producer = frame["calculations"][route["calculationIndex"]]
            routed[route["destinationStage"]].append(dict(formatVersion=2, upstream=ref, ordinal=ordinal,
                originalKey=producer["key"], triggerId=producer["triggerId"], route=route))
        if stage == "window" and seq == 6:
            assert len(frame["pendingActions"]) == 2 and state["late"] == late
        if stage == "equal":
            assert key == "G1" and state["outputs"] == ([] if seq == 1 else rows("value"))
    assert counts == {"source": 6, "window": 6, "equal": 2}
    assert not any([inputs, transfers, payloads, *routed.values()])
    assert len(closed) == 2 and late == (name == "late")
    means = []
    for series in accepted.values():
        series.sort()
        means.append(sum(Decimal(v) * (end - start) for (start, v), (end, _) in
                         zip(series, series[1:] + [(10000, None)])) / 10000)
    values = json.loads(rows("value")[0])["value"]["payload"]["data"]["values"]
    assert means == [Decimal(m["data"]["values"]["mean"]["data"]["value"]) for m in values["members"]["data"]["values"]]
    assert sum(means) / 2 == Decimal(values["mean"]["data"]["value"]) == expected
    print(name, "frames", counts, "accepted means", *means, "mean", expected, "late", late)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("启用断言执行对账")
    source = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).with_name("events.txt")
    content = source.read_text(encoding="utf-8").splitlines()
    check(content, "timely", 28)
    check(content, "late", 26)
    [lost] = [json.loads(line[5:]) for line in content if line.startswith("lost ")]
    assert lost["outcome"] == "UNKNOWN"
    assert lost["candidate"]["frameDigest"]["value"] == digest(
        [s.split("=", 1)[1] for s in content if s.startswith("late frame=")][9])
    assert "late missingOriginal=QUERY_ORIGINAL_COMMIT registered=8" in content
    print("window commit 4 verified after lost confirmation")
