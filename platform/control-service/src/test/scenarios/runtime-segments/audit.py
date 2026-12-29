"""通过私有日志和原输入引用串接阶段、目标和原回执，输出仅供隔离样本复核的摘录。"""
import argparse
from base64 import b64decode
from collections import Counter, defaultdict
from datetime import datetime
from hashlib import sha256
import re
import json
from pathlib import Path


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(text):
    return "sha256:" + sha256(text.encode()).hexdigest()


def verify_requests(rows, total):
    """按实际请求顺序核验，预期拒绝不能用来抵消多发的正向 POST。"""
    previous = 0
    sent, resolved, negatives = [], [], []
    pending = None
    for item in rows:
        require(previous <= item["startNs"] <= item["finishNs"], "request clock")
        previous = item["finishNs"]
        method, number, kind = item["method"], item["segment"], item["purpose"]
        status, code = item["status"], item["code"]
        if pending is not None:
            require(method == "GET" and number == pending and kind == "lookup", "unknown must only query")
            if status == 200 and code is None:
                pending = None
            else:
                require((status, code) == (503, "CHANNEL_RESULT_UNKNOWN"), "unknown receipt")
        elif kind.startswith("negative-"):
            require(method == "POST", "unexpected negative query")
            negatives.append((len(sent), number, kind, status, code))
        elif method == "POST":
            require(kind == "advance" and number == len(sent) + 1 and sent == resolved, "duplicate dispatch")
            sent.append(number)
            if status == 503 and code == "WORKER_PREPARATION_RESULT_UNKNOWN":
                pending = number
            else:
                require(status == 200 and code is None, "dispatch response")
        else:
            require(method == "GET" and kind == "readback" and status == 200 and code is None
                    and number == len(resolved) + 1 == len(sent), "missing readback")
            resolved.append(number)
    require(pending is None and sent == resolved == list(range(1, total + 1)), "incomplete dispatch")
    require(negatives == [(0, 1, "negative-reader", 403, "FORBIDDEN"),
                          (0, None, "negative-reviewer", 409, "CHANNEL_APPROVAL_REQUIRED"),
                          (0, 2, "negative-reviewer", 409, "CHANNEL_SEGMENT_CONFLICT"),
                          (3, 1, "negative-reviewer", 409, "CHANNEL_SEGMENT_CONFLICT"),
                          (total, total + 1, "negative-reviewer", 409, "CHANNEL_COMPLETE"),
                          (total, total + 1, "negative-reviewer", 409, "RUN_PREPARATION_REQUIRED")],
            "negative requests mismatch")


def reconcile(report, raw):
    approval = report["approval"]
    run = approval["runId"]
    count = approval["endOffsetExclusive"]
    receipts = report["receipts"]
    verify_requests(report["requests"], len(receipts) + 1)
    temp = approval["subscriber"] is None
    require(report["verified"]["run"] == run == report["activation"]["operationId"]
            and raw["round"] == report["round"] and report["runtimePlan"]["planFingerprint"]
            == approval["planFingerprint"], "scope mismatch")
    records = report["source"]
    require(len(records) == count + 1 and [row[0] for row in records] == list(range(count + 1)),
            "missing source or sentinel")
    source, expected, members = [], [], {}
    for index, received, event in records:
        value = event["properties"]
        sample = event["timestamp"]
        require(received >= sample, "sample clock mismatch")
        original = digest(json.dumps(event, ensure_ascii=False, separators=(",", ":")))
        source.append([index, sample, received, original])
        if index == count:
            continue
        if temp:
            members[event["deviceId"]] = value["temp"]
            if len(members) == 2:
                expected.append(sum(members.values()) / 2)
        else:
            expected.append(value["outlet"] - value["inlet"])
    require(expected == report["actual"] == report["expected"], "independent expectation mismatch")
    frames, reserved, confirmed, stages = {}, {}, {}, defaultdict(list)
    ingress, produced, subscribed = [], [], []
    stream = set()
    for part, offset, kind, stamp, body in raw["records"]:
        require(offset < raw["eof"][str(part)], "beyond journal end")
        item = json.loads(body)
        if item.get("batch"):
            partition = item["writer"]["partition"]
            stage = partition["stageId"]["value"]
            owner = approval["subscriber"] if stage == "channel-subscription" else run
            require(partition["runScope"]["value"] == owner and partition["spaceId"]["value"] == approval["spaceId"],
                    "foreign auxiliary journal")
            for step in item["batch"]["steps"]:
                if stage == "channel-points":
                    request = json.loads(b64decode(step["source"], validate=True))
                    point, = step["points"]
                    payload = b64decode(point["payload"], validate=True).decode()
                    require(point["point"]["value"] == "dp" and point["binding"]["value"] == "7"
                            and digest(payload) == request["target"]["payloadDigest"], "point binding")
                    produced.append((request, payload, part, offset, stamp))
                if stage == "channel-subscription" and step["kind"] == "INPUT":
                    event = json.loads(b64decode(step["source"], validate=True))
                    index = len(subscribed)
                    require(event["position"] == index + 1 and float(event["value"]) == expected[index]
                            and event["binding"]["value"] == "7"
                            and round(datetime.fromisoformat(event["sampleTime"]).timestamp() * 1000)
                            == source[index][1], "point subscription mismatch")
                    subscribed.append([index, event["eventId"]["value"], event["value"], part, offset, stamp])
        if item.get("batch") and stage == "channel-ingress":
            step, = item["batch"]["steps"]
            picked = json.loads(b64decode(step["source"], validate=True))
            index = len(ingress)
            require(index < count and int(step["trigger"]["offset"]) == index
                    and int(picked["firstReceivedAtMillis"]) == source[index][2]
                    and int(picked["takenAtMillis"]) >= source[index][2]
                    and digest(b64decode(picked["source"], validate=True).decode()) == source[index][3],
                    "ingress reference mismatch")
            stream.add(step["trigger"]["sourceInstance"]["value"])
            ingress.append([index, picked["takenAtMillis"], part, offset, stamp])
        if "calculations" in item:
            ref = digest(body)
            previous = item["predecessor"]
            scope = previous["partition"]
            stage = scope["stageId"]
            require(scope["runScope"] == run and scope["spaceId"] == approval["spaceId"]
                    and scope["partitionId"] == "p0" and ref not in frames, "foreign frame")
            sequence = int(item["commitSeq"])
            require(sequence == len(stages[stage]) + 1
                    and int(previous["commitSeq"]) == sequence - 1
                    and (sequence == 1 or stages[stage][-1] == previous["frameDigest"]), "broken predecessor")
            stages[stage].append(ref)
            frames[ref] = (item, part, offset, stamp)
        elif item.get("kind") in ("RESERVE", "CONFIRM"):
            delivery = json.loads(item["message"])
            key = delivery["effectId"]
            table = reserved if item["kind"] == "RESERVE" else confirmed
            require(key not in table, "repeated reservation or confirmation")
            table[key] = (delivery, part, offset, stamp)

    require(set(stages) == {s["stageId"] for s in report["runtimePlan"]["stages"]}, "incomplete stages")
    empty = report["empty"]
    require(empty["nextOffset"] == 0 and not empty["effects"] and not empty["unresolved"]
            and all(int(row["head"]["commitSeq"]) == 0 for row in empty["stages"]), "empty read advanced")
    require(len(receipts) == len(report["progress"]) and len(receipts) >= 4
            and count > 64 and count % approval["maxRecords"] != 0, "coverage missing")
    previous, ranges, effects, points, heads = 0, [], [], [], []
    for pos, receipt in enumerate(receipts):
        end = receipt["nextOffset"]
        require(previous <= end <= min(previous + approval["maxRecords"], count)
                and (pos == 1) == (previous == end), "segment range")
        ranges.append([previous, end, receipt["started"], receipt["observed"], receipt["unresolved"]])
        effects.extend(receipt["effects"])
        points.extend(map(float, receipt["values"]))
        progress = report["progress"][pos]
        pending = receipt["unresolved"]
        targets = progress["targets"]
        require(progress["lanes"] and all(row["partition"] == 0 and row["next"] == end for row in progress["lanes"])
                and targets["A"]["backlog"]["items"] == pending
                and targets["A"]["confirmed"] == end - int(temp) - pending
                and targets["A"]["unknown"] == targets["A"]["inFlight"] == int(pos == 0)
                and (temp or targets["dp"]["confirmed"] == end), "progress mismatch")
        if pos == 1:
            require(receipt["stages"] == receipts[0]["stages"] and not receipt["values"]
                    and not receipt["subscribed"] and receipt["effects"][0]["operation"] == "LOOKUP",
                    "drain advanced")
        committed = {}
        for stage in receipt["stages"]:
            head = stage["head"]
            name = head["partition"]["stageId"]["value"]
            sequence = int(head["commitSeq"])
            require(0 < sequence <= len(stages[name])
                    and stages[name][sequence - 1] == head["frameDigest"]["value"], "receipt head mismatch")
            committed[name] = [sequence, stage["next"], head["frameDigest"]["value"]]
        require(set(committed) == set(stages), "incomplete receipt")
        heads.append(committed)
        previous = end


    rows, covered, used, responsibilities = [], {}, set(), set()

    def trace(ref):
        if ref in covered:
            return covered[ref]
        item, part, journal, stamp = frames[ref]
        stage = item["predecessor"]["partition"]["stageId"]
        calc, = item["calculations"]
        entry, = item["inputs"]
        token = entry["inputDigest"]
        text = raw["inputs"][token]
        require(digest(text) == token, "input archive mismatch")
        message = json.loads(text)
        upstream = None
        if "reports" in message:
            original, = message["reports"]
            position = original["position"]
            index = int(position["position"])
            stream.add(position["stream"]["sourceInstanceId"])
            require(index == int(item["commitSeq"]) - 1 and original["payloadDigest"] == source[index][3]
                    and int(original["timestampMillis"]) == source[index][1] and position["partition"] == 0,
                    "source reference mismatch")
        else:
            upstream = message["upstream"]["frameDigest"]
            ordinal = message["ordinal"]
            require((upstream, ordinal) not in used and message["route"]["destinationStage"] == stage
                    and frames[upstream][0]["handoffs"][ordinal] == message["route"], "handoff mismatch")
            used.add((upstream, ordinal))
            index = trace(upstream)
        covered[ref] = index
        results = calc["results"]
        for result in results:
            for target in result["targets"]:
                responsibilities.add((ref, target["targetId"]))
        rows.append([stage, int(item["commitSeq"]), index, ref, upstream, [r["resultKey"] for r in results],
                     part, journal, stamp])
        return index

    for ref in frames:
        trace(ref)
    require(len(stream) == 1 and next(iter(stream)).startswith("kafka." + approval["clusterId"] + "."),
            "physical origin mismatch")
    require(len(used) == sum(len(row[0]["handoffs"]) for row in frames.values()), "dropped handoff")

    require(all(len(stages[name]) == row[0] for name, row in heads[-1].items()), "missing final head")
    require(previous == count and len(ingress) == count and points == ([] if temp else expected)
            and len(produced) == len(subscribed) == len(points), "source or subscription mismatch")

    sends = [e for e in effects if e["operation"] == "SEND"]
    lookups = [e for e in effects if e["operation"] == "LOOKUP"]
    require(len(sends) == len(confirmed) and set(reserved) == set(confirmed) == {e["effect"] for e in sends},
            "delivery coverage mismatch")
    require(report["puts"] == [e["effect"] + " " + e["attempt"] for e in sends if e["target"] == "A"]
            and report["gets"] == [e["effect"] for e in lookups] and [e["confirmed"] for e in lookups] == [0, 1]
            and all(e["attempt"] == reserved[e["effect"]][0]["attemptId"] for e in lookups), "attempt mismatch")
    require(set(raw["received"]) == {e["effect"] for e in sends if e["target"] == "A"}, "receiver set mismatch")
    deliveries, receiver = [], []
    for row in sends:
        key = row["effect"]
        original, partition, placed, created = reserved[key]
        delivery, lane, acknowledged, observed = confirmed[key]
        proof = delivery["confirmation"]
        target = original["target"]
        ref = original["committed"]["frameDigest"]
        index = trace(ref)
        responsibility = (ref, row["target"])
        require(responsibility in responsibilities and delivery == original | {"confirmation": proof}
                and lane == partition and placed < acknowledged and original["attemptId"] == row["attempt"]
                and target["targetId"] == row["target"] and target["bindingVersion"] == "7"
                and target["payloadDigest"] == row["payloadDigest"], "attempt changed")
        responsibilities.remove(responsibility)
        result, = frames[ref][0]["calculations"][0]["results"]
        require(target in result["targets"], "uncommitted target")
        if row["target"] == "A":
            received = raw["received"][key]
            payload = received["payload"]
            expected_receipt = "receipt-" + sha256(("A\n" + key + "\n" + digest(payload)).encode()).hexdigest()
            require(digest(payload) == row["payloadDigest"] and expected_receipt == proof["receiptId"]
                    and json.loads(payload)["fields"]["value"] == expected[index - int(temp)], "receiver mismatch")
            receiver.append([index, key, original["attemptId"], digest(payload), expected_receipt,
                             json.loads(payload)["fields"]["value"], received["modifiedNs"]])
        else:
            request, payload, part, offset, stamp = produced[index]
            require(request == original and json.loads(payload)["fields"]["value"] == expected[index],
                    "point receiver mismatch")
            subscribed[index].extend([key, part, offset, stamp])
        value = json.loads(payload)
        clock = value["eventTime"]
        require(clock["epochSeconds"] * 1000 + clock["nanoAdjustment"] // 1000000 == source[index][1]
                and value["outputId"] == original["outputId"], "target clock or output mismatch")
        deliveries.append([index, row["target"], target["bindingVersion"], result["resultKey"], original["outputId"],
                           row["payloadDigest"], key, original["attemptId"], proof["receiptId"],
                           int(proof["confirmedAtMillis"]), partition, placed, acknowledged, created, observed])
    require(not responsibilities and Counter(e[1] for e in deliveries) ==
            Counter({"A": len(expected)} if temp else {"A": count, "dp": count}), "unconfirmed output")
    timings = []
    for tag in ("pump", "channel"):
        prefix = "sampling-" + tag + " run=" + run + " "
        series = [{key: int(value) for key, value in re.findall(r"(\w+)=(\d+)", line)}
                  for line in report["timing"] if line.startswith(prefix)]
        require(len(series) == len(receipts) + 1, "timing count mismatch")
        timings.append(series)
    segments = [[number, pump, rpc, call] for number, (pump, rpc, call) in
                enumerate(zip(*timings, report["calls"], strict=True), 1)]
    for number, pump, rpc, call in segments:
        require(call["route"] == "/channel/segments/" + str(number)
                and pump.get("segment", number) == rpc.get("segment", number) == number, "segment timing mismatch")
        if "checkCalls" in pump:
            require(pump["calls"] == sum(pump.get(key + "Calls", 0) for key in
                    ("check", "register", "settle", "delivery", "latest", "original")), "callback count mismatch")
        if number == 3:
            require(not pump["executeCalls"] and not pump["commitUs"], "drain callbacks")
    unknown = [line for line in report["timing"] if line.startswith("sampling-unknown run=" + run + " ")]
    operations = [[i, e["target"], e["operation"], e["effect"], e["attempt"], e["elapsedNanos"], e["confirmed"]]
                  for i, receipt in enumerate(receipts, 2) for e in receipt["effects"]]
    return dict(round=report["round"], services=report["services"], run=run, graph=report["runtimePlan"],
                approval=approval, installed=report["installed"], source=source, sourceInstance=next(iter(stream)),
                ingress=ingress, expected=expected, actual=report["actual"], empty=report["empty"],
                requests=[row["request"]["value"] for row in receipts],
                ranges=ranges, progress=report["progress"], denied=report["denied"], lookups=lookups, frames=rows,
                http=report["requests"], heads=heads, timings=segments, unknown=unknown, operations=operations, receiver=receiver, subscribed=subscribed,
                delivery=deliveries, rawEvidence=digest(json.dumps(raw, separators=(",", ":"))))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("report", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    result = reconcile(json.loads(args.report.read_bytes()), json.loads(args.report.with_suffix(".private.json").read_bytes()))
    result["privateFileDigest"] = digest(args.report.with_suffix(".private.json").read_text(encoding="utf8"))
    with args.output.open("x", encoding="utf8", newline="\n") as file:
        for key, value in result.items():
            for row in value if key in ("frames", "delivery", "source", "ingress", "receiver",
                                       "operations", "timings", "subscribed") else [value]:
                print(json.dumps([key, row], ensure_ascii=False, separators=(",", ":")), file=file)
    print(result["round"], len(result["frames"]), len(result["delivery"]))
