"""默认离线核对归档。传入两轮回放目录时，额外核对接收端原文件和本轮 Kafka 回读。"""
import argparse
import base64
import csv
from hashlib import sha256
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
NAMES = ("joint-each", "joint-change", "joint-period", "joint-fresh")


def digest(data):
    return "sha256:" + sha256(data).hexdigest()


def collect(folder):
    """先核对原始请求、落地、回执和点值，只有两端一致才归并相同的字段。"""
    raw = (folder / "steps.json").read_bytes()
    steps = json.loads(raw)
    evidence = json.loads((folder / "evidence.json").read_bytes())
    assert len(steps) == 13 and evidence["steps"]["value"] == digest(raw)
    points = (folder / "redis-readback.jsonl").read_bytes().splitlines()
    assert points == [base64.b64decode(p["payload"], validate=True) for step in steps for p in step["points"]]
    assert (folder / "redis-latest.json").read_bytes() == points[-1]

    receipts = list(csv.DictReader((folder / "receipts.csv").read_text(encoding="utf-8").splitlines()))
    assert len(receipts) == 14
    for name in NAMES:
        store = folder / name
        rows = [r for r in receipts if r["target"] == name]
        frozen = [base64.b64decode(out["payload"], validate=True) for step in steps for out in step["deliveries"]
                  if out["delivery"]["target"]["targetId"]["value"] == name]
        assert (store / "put-requests.log").read_text().splitlines() == [
            r["effectId"] + " " + r["attemptId"] for r in rows]
        assert (store / "applied.log").read_text().splitlines() == [r["effectId"] for r in rows]
        assert len(list(store.glob("*.effect"))) == len(rows)
        for row, body in zip(rows, frozen, strict=True):
            actual = (store / (row["effectId"] + ".effect")).read_bytes()
            assert actual == body and digest(actual) == row["payloadDigest"]
            row["body"] = actual.decode("utf-8")
        if name != "joint-change":
            assert not (store / "lookup-requests.log").exists()

    change = folder / "joint-change"
    lost = (change / "lost-receipt").read_text()
    queries = (change / "lookup-requests.log").read_text().splitlines()
    blocked = (change / "blocked.log").read_text().splitlines()
    assert queries == [lost] * 3 and blocked == [lost] * 2
    before, after = evidence["unknown"], evidence["confirmed"]
    assert before["delivery"] == after["delivery"] and before["receiptId"] is None
    assert before["attemptNo"] == after["attemptNo"] == 1
    assert before["state"] == "UNKNOWN" and after["state"] == "ACKNOWLEDGED"
    recovered = next(r for r in receipts if r["effectId"] == lost)
    assert recovered["receiptId"] == after["receiptId"]["value"]
    assert recovered["payloadDigest"] == before["delivery"]["payloadDigest"]["value"]
    assert before["delivery"]["target"]["targetId"]["value"] == "joint-change"
    trace = (folder / "backlog.csv").read_text().splitlines()
    assert ("scheduled" in evidence) == ("saturated_1_active_1_queued,5,3,3,2" in trace)
    if "scheduled" in evidence:
        assert evidence["scheduled"] == ["joint-each", "joint-period", "joint-fresh"]
    run = {"cluster": evidence["cluster"], "topic": evidence["topic"], "topicId": evidence["topicId"],
           "redisStage": evidence["redisPartition"]["stageId"]["value"], "backlog": trace}
    common = {"steps": digest(raw), "lostEffect": lost, "queries": len(queries), "blocked": len(blocked),
              "attemptNo": after["attemptNo"], "states": [before["state"], after["state"]],
              "confirmedReceipt": after["receiptId"]["value"], "receipts": receipts,
              "redisReadback": [p.decode("utf-8") for p in points]}
    return run, common


def combine(parallel, saturated):
    first, records = collect(parallel)
    second, repeated = collect(saturated)
    assert records == repeated
    return {"parallel": first, "saturated": second, "common": records}


def verify(record):
    for field in ("cluster", "topic", "topicId", "redisStage"):
        assert record["parallel"][field] != record["saturated"][field]
    expected = ["phase,each,change,period,fresh", "queued,5,4,3,2", "second_receipt_lost,5,3,3,2",
                "others_drained,0,3,0,0", "reopened_blocked,0,3,0,0", "confirmed_by_get,0,2,0,0",
                "drained,0,0,0,0", "reopened_confirmed,0,0,0,0"]
    assert record["parallel"]["backlog"] == expected
    expected[3:3] = ["saturated_1_active_1_queued,5,3,3,2", "deferred_no_put,0,3,0,2"]
    assert record["saturated"]["backlog"] == expected
    common = record["common"]
    rows = common["receipts"]
    assert len(rows) == 14 and {r["target"] for r in rows} == set(NAMES)
    for key in ("effectId", "attemptId", "receiptId"):
        assert len({r[key] for r in rows}) == 14
    change = [r for r in rows if r["target"] == "joint-change"][1]
    assert common["lostEffect"] == change["effectId"] and common["confirmedReceipt"] == change["receiptId"]
    assert common["states"] == ["UNKNOWN", "ACKNOWLEDGED"]
    assert (common["queries"], common["blocked"], common["attemptNo"]) == (3, 2, 1)

    # 独立重算回执，逐目标对照 Worker 已提交的正文摘要、原时间和计划时间。
    clock = list(csv.DictReader((HERE.parent / "joint-clock.csv").read_text(encoding="utf-8").splitlines()))
    for name in (*NAMES, "point"):
        actual = [r["body"] for r in rows if r["target"] == name]
        if name == "point":
            actual = common["redisReadback"]
        reference = [r for r in clock if r["node"] == name]
        for raw, row in zip(actual, reference, strict=True):
            assert digest(raw.encode()) == row["payloadDigest"]
            body = json.loads(raw)
            assert body["outputId"] == row["outputId"]
            assert body["eventTime"] == body["fieldTimes"]["dp"]
            assert body["eventTime"] == {"epochSeconds": int(row["originalSeconds"]), "nanoAdjustment": 0}
            assert body.get("plannedAt") == (int(row["plannedMillis"]) if row["plannedMillis"] else None)
            assert body["fields"]["dp"] == float(row["dpMPa"])
    for row in rows:
        assert digest(row["body"].encode()) == row["payloadDigest"]
        attempt = json.dumps(["delivery-attempt-v1", [row["effectId"], "1"]], separators=(",", ":"))
        assert row["attemptId"] == "attempt-" + sha256(attempt.encode()).hexdigest()
        proof = "\n".join([row["target"], row["effectId"], row["payloadDigest"]])
        assert row["receiptId"] == "receipt-" + sha256(proof.encode()).hexdigest()


def main():
    if not __debug__:
        raise RuntimeError("不能禁用核对断言")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runs", nargs=2, type=Path, metavar=("PARALLEL", "SATURATED"))
    args = parser.parse_args()
    archived = json.loads((HERE / "observations.json").read_bytes())
    verify(archived)
    print("PASS archive: 14 receipts per run, preserved time and payloads, 5 Redis reads")
    if args.runs:
        current = combine(*args.runs)
        verify(current)
        assert current["common"] == archived["common"]
        print("PASS live: 2 isolated runs, 14 PUTs each, 3 lookups, no resend, backlog cleared")


if __name__ == "__main__":
    main()
