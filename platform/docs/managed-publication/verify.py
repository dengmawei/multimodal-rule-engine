"""只读核账。按冻结的压差样本重算结果、效果、尝试、点事件和两份独立收据。"""
import hashlib
import json
import sys
from pathlib import Path


def digest(domain, *values):
    raw = json.dumps([domain, values], separators=(",", ":")).encode()
    return "sha256:" + hashlib.sha256(raw).hexdigest()


def identity(prefix, domain, *values):
    return prefix + "-" + digest(domain, *values)[7:]


def output(key):
    return identity("output", "revision-output-v2", "plant-a", "U", "calc", "row", "asset", "P101", key, "1")


def verify(lines):
    assert "input=sha256:1b0709eb4ba55d13da05525a374490b0a11392de65db29445e95b58e3bbe856d" in lines
    offsets = [2, 4, 5, 6, 7]
    seconds = [1, 3, 4, 6, 8]
    values = [.65, .8, .75, .75, .85]
    ids = [output(digest("publication-event-v1", "trigger-" + str(n), "calc", "row", 0)) for n in offsets]
    binding = digest("output-binding-v1", "pressure", "period")
    calls = [s.split(" ", 5) for s in lines if s.startswith(("PUT ", "GET "))]
    assert len(calls) == 12 and calls[8] == ["GET", *calls[0][1:5], "empty"]
    assert calls[0][1] == "change" and all(r[0] == "PUT" for i, r in enumerate(calls) if i != 8)
    for target, indices in {"each": range(5), "change": [0, 1, 2, 4], "period": [2, 4]}.items():
        rows = [r for r in calls if r[:2] == ["PUT", target]]
        assert len(rows) == len(indices)
        for n, (row, index) in enumerate(zip(rows, indices), 1):
            body = json.loads(row[5])
            assert row[4] == "sha256:" + hashlib.sha256(row[5].encode()).hexdigest()
            assert body["eventTime"] == {"epochSeconds": seconds[index], "nanoAdjustment": 0}
            assert body["objectId"] == "P101" and body["fields"] == {"dp": values[index]}
            assert body["units"] == {"dp": "MPa"} and body["outputId"] == ids[index]
            source = ids[index]
            if target == "period":
                assert body["plannedAt"] == 5000 * n
                source = output(digest("publication-tick-v1", binding, str(n * 5000)))
            effect = identity("effect", "delivery-effect-v1", source, target, "3")
            assert row[2:4] == [effect, identity("attempt", "delivery-attempt-v1", effect, "1")]

    def data(tag):
        return [json.loads(s.split("=", 1)[1]) for s in lines if s.startswith(tag + "=")]

    points = data("point")
    assert len(points) == 5
    node = digest("output-binding-v1", "pressure", "point")
    for i, point in enumerate(points):
        assert point["position"] == i + 1 and point["value"] == str(values[i])
        assert point["sampleTime"] == point["effectiveAt"] == f"1970-01-01T00:00:0{seconds[i]}Z"
        assert point["point"]["businessPointId"]["value"] == "P101.dp"
        assert point["eventId"]["value"] == digest("publication-point-v1", ids[i], node, "point", "3", "VALUE")
    first, = data("first")
    resume, = data("resume")
    assert first["consumer"]["nextPosition"] == 1 and resume["consumer"]["nextPosition"] == 5
    assert first["progress"]["initial"]["startAfter"] == 4 and first["progress"]["initial"]["value"] == "0.75"
    assert resume["progress"]["resumeAfter"] == 1 and resume["progress"]["resumeThrough"] == 4
    assert first["progress"]["confirmed"] == resume["progress"]["confirmed"] == 5
    assert first["progress"]["at"] == resume["progress"]["at"]
    reopened, = data("reopened")
    assert reopened["startAfter"] == 6 and reopened["state"] == "EXPIRED" and reopened["value"] is None


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O")
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent
    original = (root / "publication-receipts.txt").read_text(encoding="utf8")
    verify(original.splitlines())
    print("PASS 5/4/2, 11 effects, 1 original lookup, 5 points, first 4->5, resume 1->4->5, expired 6")
    for old, new in [('GET change', 'PUT change'), ('"resumeAfter":1', '"resumeAfter":0'),
                     ('"position":2', '"position":1'), ('"plannedAt":5000', '"plannedAt":5001')]:
        try:
            verify(original.replace(old, new, 1).splitlines())
        except AssertionError:
            print("REJECT", new)
        else:
            raise AssertionError("mutation not detected: " + new)
