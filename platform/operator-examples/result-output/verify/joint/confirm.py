"""从两轮 Kafka 回读结果提取证据。可传入《压差联验样本.json》独立核对设计预期。"""
import argparse
import base64
from collections import defaultdict
import csv
from hashlib import sha256
import json
from pathlib import Path


def decode(steps):
    for step in steps:
        offset = step["trigger"]["offset"]
        for item in step["points"] + step["deliveries"]:
            data = base64.b64decode(item["payload"], validate=True)
            digest = "sha256:" + sha256(data).hexdigest()
            body = json.loads(data)
            event = body["eventTime"]
            assert event == body["fieldTimes"]["dp"] and event["nanoAdjustment"] == 0
            assert body["objectId"] == "P101" and body["units"]["dp"] == "MPa"
            planned = body.get("plannedAt")
            if "delivery" in item:
                delivery = item["delivery"]
                assert digest == delivery["payloadDigest"]["value"]
                node = delivery["target"]["targetId"]["value"]
                assert planned == (offset if step["kind"] == "TIMER" else None)
            else:
                assert body["kind"] == "VALUE" and body["resultTime"] == event
                assert planned is None
                node = "point"
            yield (node, offset, planned, event["epochSeconds"], body["fields"]["dp"], body["outputId"], digest)


def verify(rows, design):
    groups = defaultdict(list)
    for node, _, planned, original, dp, result, _ in rows:
        groups[node].append((planned, original, dp, result))
    assert set(groups) == {"point", "joint-each", "joint-change", "joint-period", "joint-fresh"}
    points = groups["point"]
    assert len({row[3] for row in points}) == len(points) == 5
    assert [row[1] for row in points] == [1, 3, 4, 6, 8]
    assert groups["joint-each"] == points
    assert groups["joint-change"] == points[:3] + points[4:]
    fresh = [(5000, *points[2][1:]), (10000, *points[4][1:])]
    assert groups["joint-fresh"] == fresh
    assert groups["joint-period"] == fresh + [(15000, *points[4][1:])]
    if design:
        expected = json.loads(design.read_text(encoding="utf-8-sig"))["预期"]
        assert [row[2] for row in points] == list(map(float, expected["P101每次"]))
        assert [row[2] for row in groups["joint-change"]] == list(map(float, expected["P101变化发布"]))
        assert [row[:3] for row in fresh] == [
            (r["计划"] * 1000, r["原时间"], float(r["值"])) for r in expected["P101周期发布"]
        ]


def main():
    if not __debug__:
        raise RuntimeError("核对证据时不能禁用 Python 断言")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sample", type=Path, help="外部设计样本路径")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    target = here.parents[2] / "field-calculation" / "target"
    single, batched = [(target / f"joint-recovered-{n}.json").read_bytes() for n in (1, 4)]
    assert single == batched
    steps = json.loads(single)
    assert len(steps) == 13
    rows = list(decode(steps))
    verify(rows, args.sample)
    path = target / "joint-clock.csv"
    with path.open("w", newline="", encoding="utf-8") as out:
        writer = csv.writer(out, lineterminator="\n")
        writer.writerow(["node", "offsetOrTimerMillis", "plannedMillis", "originalSeconds", "dpMPa", "outputId", "payloadDigest"])
        writer.writerows(rows)
    assert path.read_text(encoding="utf-8") == (here / path.name).read_text(encoding="utf-8")
    print("PASS 13 identical steps", sha256(single).hexdigest())
    print("PASS 5/4/2, points 5, original 4s/8s, repeat at 15s 1/0, CSV matched")


if __name__ == "__main__":
    main()
