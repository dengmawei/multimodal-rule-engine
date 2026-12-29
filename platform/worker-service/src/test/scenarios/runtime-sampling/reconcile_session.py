"""按压差回读原文独立重建 START 零态，核实许可起点、恢复字节、失联尝试及交付。"""

from hashlib import sha256
import json
from pathlib import Path
import sys

from reconcile import digest, verify


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def reference(head):
    return dict(partition={k: v["value"] for k, v in head["partition"].items()},
                ownerEpoch=str(head["ownerEpoch"]), commitSeq=str(head["commitSeq"]),
                frameDigest=head["frameDigest"]["value"])


def check(path, attempt):
    verify(path)
    rows = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, _, raw = line.partition("=")
        rows.setdefault(key, []).append(raw)

    first, second = map(json.loads, rows["prepared"])
    assert first["origins"] == second["origins"]
    assert first["reservation"] == second["reservation"]
    budget = first["reservation"]
    assert budget["slots"] == len(first["origins"]) == 7
    assert budget["timers"] == 7 and budget["stateBytes"] == 7 * 16384
    schema = Path(__file__).resolve().parents[3] / "main/resources/sampling-frame-v2.schema.json"
    schema_hash = "sha256:" + sha256(schema.read_bytes()).hexdigest()
    total = 0
    seen = set()
    for origin in first["origins"]:
        head = origin["head"]
        stage = head["partition"]["stageId"]["value"]
        assert head["ownerEpoch"] == head["commitSeq"] == 0 and stage not in seen
        seen.add(stage)
        assert origin["positions"] == {"input": 0}
        cell, = origin["cells"]
        assert cell["key"] == {"domain": {"value": "asset"}, "value": {"value": "P101"}}
        graph = json.loads(rows[stage + " state"][0])["graph"]
        snapshot = dict(graph=graph, cells=[], upstream=[], receipt=None)
        seed = dict(partition=head["partition"], format=origin["format"], positions=origin["positions"],
                    snapshot=snapshot, keys=[cell["key"]], inbox=[], delivery=[])
        assert digest(encode(seed)) == head["frameDigest"]["value"]
        total += len(encode(seed).encode("utf-8"))
        assert digest(encode(snapshot)) == origin["checkpoint"]["value"]
        assert digest(encode([origin["checkpoint"], cell["key"], []])) == cell["content"]["value"]
        for part in ("inbox", "delivery"):
            assert digest(encode([part, head, []])) == origin[part]["value"]

        frames = list(map(json.loads, rows[stage + " frame"]))
        assert frames[0]["predecessor"] == reference(head)
        for frame in frames:
            fmt = frame["stateFormat"]
            assert fmt["packageDigest"] == budget["session"]["sdkDigest"]
            assert fmt["valueSchemaDigest"] == schema_hash
            assert fmt["declaration"]["implementationClass"] == "io.gewu.platform.worker.host.SamplingFrameCodec"
            assert all(item["channelId"] == "input" for item in frame["inputs"])
    assert seen == set(budget["packages"])
    assert total == budget["recoveryBytes"] == first["restoreBytes"] == second["restoreBytes"]

    lost, = map(json.loads, rows["missing original rejected"])
    assert lost["outcome"] == "UNKNOWN"
    assert reference(lost["candidate"]) == json.loads(rows["period original"][0])["requested"]
    assert reference(lost["before"]) == json.loads(rows["period frame"][3])["predecessor"]
    assert lost["beforePositions"] == lost["afterPositions"] == {"input": 3}

    events, result = attempt.read_text(encoding="utf-8").splitlines()
    assert events.count("register") == events.count("settle") == 1
    assert events.count("original") == 3
    assert json.loads(result.removeprefix("verified="))["outcome"] == "NOT_COMMITTED"
    print(f"{len(seen)} origins, {total} recovery bytes, both original outcomes verified")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("对账须开启 Python 断言")
    if len(sys.argv) == 1:
        check(Path(__file__).with_name("session-pressure.txt"), Path(__file__).with_name("session-attempt.txt"))
    else:
        check(Path(sys.argv[1]), Path(sys.argv[2]))
