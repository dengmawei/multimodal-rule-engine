"""用原始行字节核对 Kafka 计算前缀、交接、状态与最终接收记录。不访问运行服务。"""

from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import sys


def digest(text):
    return "sha256:" + sha256(text.encode("utf-8")).hexdigest()


def verify(path):
    rows = defaultdict(list)
    http = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("{"):
            http.append(json.loads(line))
        else:
            name, _, raw = line.partition("=")
            rows[name].append(raw)

    starts = ["source", "join", "calc", "each", "change", "period", "point"]
    references = {}
    frames = {}
    targets = {}
    for stage in starts:
        raw_frames = rows[stage + " frame"]
        assert len(raw_frames) == (7 if stage == "period" else 5)
        state = rows[stage + " state"]
        inputs = rows[stage + " input"]
        assert len(state) == len(raw_frames) and len(inputs) == 5
        handoffs = iter(rows[stage + " handoff"])
        prior = None
        position = 0
        for seq, raw in enumerate(raw_frames, 1):
            frame = json.loads(raw)
            previous = frame["predecessor"]
            assert frame["formatVersion"] == 2 and frame["commitSeq"] == str(seq)
            assert previous["partition"]["stageId"] == stage
            assert previous == prior if prior else previous["commitSeq"] == "0"
            assert digest(state[seq - 1]) == frame["stateDigest"]
            ref = dict(partition=previous["partition"], ownerEpoch=frame["ownerEpoch"],
                       commitSeq=str(seq), frameDigest=digest(raw))
            prior = references[stage, seq] = ref
            frames[stage, seq] = frame
            for item in frame["inputs"]:
                assert item["position"] == str(position) and item["nextPosition"] == str(position + 1)
                assert item["inputDigest"] == digest(inputs[position])
                evidence = json.loads(inputs[position])
                if stage == "source":
                    report, = evidence["reports"]
                    assert report["position"]["position"] == str(position)
                    assert report["payloadDigest"] == digest(rows[f"source@{position}"][0])
                else:
                    source = evidence["upstream"]
                    key = source["partition"]["stageId"], int(source["commitSeq"])
                    assert source == references[key]
                    assert frames[key]["handoffs"][evidence["ordinal"]] == evidence["route"]
                    assert evidence["route"]["destinationStage"] == stage
                    assert evidence["triggerId"] == frame["calculations"][0]["triggerId"]
                position += 1
            for route in frame["handoffs"]:
                assert digest(next(handoffs)) == route["payloadDigest"]
            for result in frame["calculations"][0]["results"]:
                for target in result["targets"]:
                    assert target["targetId"] == stage and target["bindingVersion"] == "7"
                    assert (stage, seq) not in targets
                    targets[stage, seq] = target
        assert position == 5 and next(handoffs, None) is None

    proof, = rows["period original"]
    assert json.loads(proof)["requested"] == references["period", 4]
    assert json.loads(proof)["outcome"] == "COMMITTED"
    assert rows["period UNKNOWN head"][0] == "3 no dispatch intent=" + rows["period frame"][3]
    assert frames["period", 7]["pendingActions"][0]["dueMillis"] == "15000"

    counts = Counter()
    effects = set()
    puts = {req["effect"]: req for req in http if req["method"] == "PUT"}
    assert len(http) == 12 and len(puts) == 11
    lookup, = [req for req in http if req["method"] == "GET"]
    assert lookup["target"] == "change" and lookup == dict(puts[lookup["effect"]], method="GET", body="")
    points = iter(rows["point original"])
    for stage in starts:
        for raw in rows[stage + " target"]:
            proof = json.loads(raw)
            key = stage, int(proof["committed"]["commitSeq"])
            assert proof["committed"] == references[key] and proof["target"] == targets.pop(key)
            assert proof["confirmation"]["receiptId"] and proof["attemptNo"] == "1"
            effect = proof["effectId"]
            assert effect not in effects
            effects.add(effect)
            if stage == "point":
                body = next(points)
                assert json.loads(body)["updateId"] == proof["confirmation"]["receiptId"]
            else:
                req = puts.pop(effect)
                assert req["target"] == stage and req["attempt"] == proof["attemptId"]
                body = req["body"]
                assert req["digest"] == digest(body)
            assert digest(body) == proof["target"]["payloadDigest"]
            counts[stage] += 1
    assert next(points, None) is None and not targets and not puts
    assert counts == dict(each=5, change=4, period=2, point=5)
    print(f"{len(frames)} frames, {len(effects)} effects, {len(http)} HTTP requests, {dict(counts)}")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("对账须开启 Python 断言")
    verify(Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).with_name("pressure.txt"))
