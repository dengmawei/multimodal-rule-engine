"""按 v2 上游帧独立重算归档中的效果和原尝试，仅读取本地样本。"""
import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
VECTORS = ROOT.parents[1] / "contract-json/src/test/resources/runtime/v2"
SAMPLES = Path(sys.argv[1]) if __name__ == "__main__" and len(sys.argv) > 1 else ROOT


def lines(name):
    return (SAMPLES / f"target-{name}.txt").read_text(encoding="utf8").splitlines()


def identity(kind, domain, *parts):
    raw = json.dumps([domain, parts], separators=(",", ":")).encode()
    return kind + "-" + hashlib.sha256(raw).hexdigest()


def expected(result, key, name):
    frame = json.loads((VECTORS / "commit.json").read_text(encoding="utf8"))
    partition = frame["predecessor"]["partition"]
    source = frame["calculations"][0]["results"][0]
    target, = [value for value in source["targets"] if value["targetId"] == name]
    output = identity("output", "revision-output-v2", partition["spaceId"], partition["runScope"],
                      source["nodeId"], source["portId"], "unit", key, result, source["revision"])
    effect = identity("effect", "delivery-effect-v1", output, name, target["bindingVersion"])
    return effect, identity("attempt", "delivery-attempt-v1", effect, "1")


def http():
    raw = lines("http")
    calls = [line.split() for line in raw if line.startswith(("GET ", "PUT "))]
    assert [row[0] for row in calls] == "PUT PUT PUT PUT PUT GET GET PUT PUT PUT".split()
    results = [("complete-10", "U01"), ("alarm", "U01"), ("meter", "U02"), ("meter-2", "U03")]
    for name, requests in [("A", calls[:4]), ("B", calls[4:])]:
        writes = [row[1:] for row in requests if row[0] == "PUT"]
        plan = [[*expected(result, key, name), "bytes=12"] for result, key in results]
        assert writes[0] == plan[0] and sorted(writes) == sorted(plan)
    assert calls[5] == calls[6] == ["GET", *expected("complete-10", "U01", "B"), "bytes=0"]
    assert lines("batch") == ["POST rows=2", "GET %s %s bytes=0" % expected("alarm", "U01", "B"),
                              "POST rows=1"]
    print("HTTP A/B 4+4 unique writes, 2 original GETs, batch missing item queried once")


def kafka():
    raw = lines("kafka")
    assert len(raw) == 7
    platform, external = re.findall(r"clusterId=([^,]+)", raw[0])
    assert platform != external
    topic = re.findall(r"topicId=([^,]+)", raw[0])[1]
    partition = re.search(r"external partition=(\d+)", raw[5])[1]
    for offset, result in enumerate(("alarm", "recovery")):
        effect, attempt = expected(result, "U01", "B")
        assert raw[5 + offset] == (f"external partition={partition} offset={offset} "
                                   f"effect=Identity[value={effect}] attempt=Identity[value={attempt}]")
        for index in ([1, 2, 4] if offset == 0 else [3]):
            assert f"Identity[value=kafka:{external}:{topic}:alarm:{partition}:{offset}]" in raw[index]
    assert expected("alarm", "U01", "B")[1] in raw[1]
    print("Kafka 2 distinct effects, original ack = lookup = replay, offsets 0/1")


def window():
    raw = lines("window")
    assert len(raw) == 9 and raw[6] == "paused before 48 at 47"
    for n, row in enumerate(raw[:6], 1):
        issued = 20 * n
        unknown = min(100, issued)
        assert row.startswith(f"batch={41+n} ")
        assert f"confirmed={issued}] B=Status[backlog=Usage[items={issued}, bytes={12*issued}]" in row
        assert row.endswith(f"unknown={unknown}, confirmed=0]")
    assert raw[8].count("unknown=0, confirmed=140]") == 2
    print("Window 100 in flight, paused at 120 outstanding, drained 140+140")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O")
    http()
    kafka()
    window()
