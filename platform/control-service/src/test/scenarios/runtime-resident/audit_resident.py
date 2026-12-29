"""仅离线回读本机专项原件，缺确认计入原分母，验收差额保留。"""
import argparse
from base64 import b64decode
from collections import defaultdict
from datetime import datetime
from hashlib import sha256
import json
import math
from pathlib import Path
import re
from feed_clock import check_send


def require(match, reason):
    if not match:
        raise ValueError(reason)


def instant(value):
    return round(datetime.fromisoformat(value).timestamp() * 1000)


def digest(text):
    return "sha256:" + sha256(text.encode()).hexdigest()


def decode(encoded):
    return json.loads(b64decode(encoded, validate=True))


def metric(rows):
    values = sorted(x["delay"] for x in rows if x["delay"] is not None)
    n = len(rows)
    rank = math.ceil(n * .99)
    within = sum(0 <= value <= 1000 for value in values)
    return dict(total=n, confirmed=len(values), withinSecond=within, ratio=within / n,
                p99Millis=values[rank - 1] if len(values) >= rank else None)


def audit(data, raw, output):
    approval = data["approval"]
    fault = data["mode"] == "fault"
    run = approval["runId"]
    temp = approval["subscriber"] is None
    count = approval["endOffsetExclusive"]
    targets = ["A"] if temp else ["A", "dp"]
    require(raw["round"] == data["round"] and run == data["activation"]["operationId"]
            and approval["resident"] and count == 67 and approval["maxRecords"] == 17
            and data["runtimePlan"]["planFingerprint"] == approval["planFingerprint"], "scope")
    require(len(data["source"]) == count + 1, "source incomplete")
    require(len(data["schedule"]) == count + 1 and "feedRejected" not in data, "schedule incomplete")
    previous = data["originClock"]
    events, members = {}, {}
    for offset, append, sample in data["source"]:
        plan = data["schedule"][offset]
        delay = offset // 2 * 400 if temp and offset < count - 1 else offset * 200
        previous = check_send(data["originClock"], previous, plan, 500 + delay, append)
        encoded = json.dumps(sample, ensure_ascii=False, separators=(",", ":"))
        require(offset == len(events) and plan["index"] == offset and plan["sentNs"] >= plan["tick"]
                and plan["due"] == sample["timestamp"] <= append
                and "sha256:" + plan["sha256"] == digest(encoded), "source clock or hash")
        events[offset] = dict(append=append, sample=sample["timestamp"], digest=digest(encoded))
        if offset == count:
            continue
        if temp:
            members[sample["deviceId"]] = (offset, sample["properties"]["temp"])
            if len(members) < 2:
                continue
            inputs = sorted(member[0] for member in members.values())
            expected = sum(member[1] for member in members.values()) / 2
        else:
            inputs = [offset]
            expected = sample["properties"]["outlet"] - sample["properties"]["inlet"]
        require(data["expected"][offset - int(temp)] == dict(index=offset, inputs=inputs, value=expected),
                "independent expectation")
    require(len(data["expected"]) == count - int(temp), "expected count")
    ledger = {(row["index"], target): dict(**row, target=target, delay=None,
              necessaryAppend=max(events[i]["append"] for i in row["inputs"]))
              for row in data["expected"] for target in targets}
    output.update(source=events, rows=list(ledger.values()), mode=data["mode"],
                  realtimeIdleValidity="BLOCKED" if temp else "not-applicable")

    frames, attempts, proofs, points = {}, {}, {}, {}
    stages, point_events, timers, cuts = defaultdict(list), [], [], []
    stream = set()
    for part, offset, kind, stamp, body in raw["records"]:
        require(offset < raw["eof"][str(part)], "journal truncated")
        item = json.loads(body)
        if item.get("batch"):
            scope = item["writer"]["partition"]
            stage = scope["stageId"]["value"]
            owner = approval["subscriber"] if stage == "channel-subscription" else run
            require(scope["runScope"]["value"] == owner and scope["spaceId"]["value"] == approval["spaceId"],
                    "foreign journal")
            for step in item["batch"]["steps"]:
                source = decode(step["source"])
                if stage == "channel-ingress":
                    index = int(step["trigger"]["offset"])
                    stream.add(step["trigger"]["sourceInstance"]["value"])
                    row = events[index]
                    message, = step["downstream"]
                    reading = json.loads(decode(message["payload"])["readingJson"])
                    require(index < count and "take" not in row and reading["timeSource"] == "SAMPLE"
                            and int(reading["report"]["timestampMillis"]) == row["sample"]
                            and int(reading["validForMillis"]) == approval["validMillis"]
                            and digest(b64decode(source["source"], validate=True).decode()) == row["digest"]
                            and int(source["firstReceivedAtMillis"]) == row["append"]
                            and int(source["takenAtMillis"]) >= row["append"], "ingress original")
                    row.update(take=int(source["takenAtMillis"]), ingress=[part, offset])
                elif stage == "channel-points":
                    update, = step["points"]
                    payload = b64decode(update["payload"], validate=True).decode()
                    if step["kind"] == "TIMER":
                        timers.append(json.loads(payload))
                    else:
                        key = source["effectId"]
                        require(key not in points and update["point"]["value"] == "dp", "point binding")
                        points[key] = source, payload, [part, offset, stamp]
                elif stage == "channel-subscription":
                    if step["kind"] == "INPUT":
                        point_events.append(source)
                    else:
                        cuts.append(source["initial"])
        elif "calculations" in item:
            ref = digest(body)
            previous = item["predecessor"]
            scope = previous["partition"]
            stage = scope["stageId"]
            require(scope["runScope"] == run and scope["spaceId"] == approval["spaceId"]
                    and scope["partitionId"] == "p0" and ref not in frames, "foreign calculation")
            require(int(item["commitSeq"]) == len(stages[stage]) + 1
                    and int(previous["commitSeq"]) == len(stages[stage])
                    and (not stages[stage] or stages[stage][-1] == previous["frameDigest"]), "prefix")
            stages[stage].append(ref)
            frames[ref] = item
        elif item.get("kind") in ("RESERVE", "CONFIRM"):
            attempt = json.loads(item["message"])
            key = attempt["effectId"]
            table = attempts if item["kind"] == "RESERVE" else proofs
            require(key not in table, "duplicate effect")
            table[key] = attempt, part, offset

    clocks = defaultdict(list)
    requests = {(view["request"]["value"], int(view["generation"])) for view in data["views"]}
    for line in data.get("timing", []):
        tag = line.split()[0]
        fields = dict(re.findall(r"(\w+)=([^ ]+)", line))
        require((fields["request"], int(fields["generation"])) in requests and fields["sourcePartition"] == "0",
                "wrong timing scope")
        clocks[tag].append(fields)
    stage_times = {(row["stage"], int(row["seq"])): row for row in clocks["resident-stage"]}
    operations = defaultdict(list)
    calls = iter(clocks["resident-http"])
    for row in clocks["resident-delivery"]:
        if row["target"] == "A":
            submission = next(calls)
            require(submission["method"] == ("PUT" if row["operation"] == "SEND" else "GET")
                    and submission["request"] == row["request"] and submission["stage"] == row["stage"]
                    and int(row["from"]) <= int(submission["from"]) <= int(submission["through"]) <= int(row["through"]),
                    "transport interval")
            row["http"] = submission
        operations[row["stage"], int(row["seq"])].append(row)
    require(next(calls, None) is None, "extra HTTP submission")
    coverage, handoffs, responsibilities = {}, set(), set()

    def trace(ref):
        if ref in coverage:
            return coverage[ref]
        frame = frames[ref]
        stage = frame["predecessor"]["partition"]["stageId"]
        seq = int(frame["commitSeq"])
        entry, = frame["inputs"]
        token = entry["inputDigest"]
        text = raw["inputs"][token]
        require(digest(text) == token, "input digest")
        message = json.loads(text)
        if "reports" in message:
            original, = message["reports"]
            source = original["position"]
            stream.add(source["stream"]["sourceInstanceId"])
            index = int(source["position"])
            require(index == seq - 1 and original["payloadDigest"] == events[index]["digest"]
                    and int(original["timestampMillis"]) == events[index]["sample"] and source["partition"] == 0,
                    "wrong source frame")
        else:
            parent = message["upstream"]["frameDigest"]
            ordinal = message["ordinal"]
            require((parent, ordinal) not in handoffs and frames[parent]["handoffs"][ordinal] == message["route"]
                    and message["route"]["destinationStage"] == stage, "handoff")
            handoffs.add((parent, ordinal))
            index = trace(parent)
        coverage[ref] = index
        events[index].setdefault("stages", []).append(stage_times[stage, seq])
        calc, = frame["calculations"]
        for result in calc["results"]:
            for target in result["targets"]:
                responsibilities.add((ref, target["targetId"]))
        return index

    for ref in frames:
        trace(ref)
    require(len(stream) == 1 and next(iter(stream)).startswith("kafka." + approval["clusterId"] + "."),
            "physical source")
    require(len(handoffs) == sum(len(frame["handoffs"]) for frame in frames.values()), "handoff count")
    for key, (attempt, part, offset) in attempts.items():
        ref = attempt["committed"]["frameDigest"]
        target = attempt["target"]
        name = target["targetId"]
        index = trace(ref)
        row = ledger[index, name]
        require("effect" not in row and (ref, name) in responsibilities and target["bindingVersion"] == "7",
                "duplicate or foreign responsibility")
        responsibilities.remove((ref, name))
        frame = frames[ref]
        result, = frame["calculations"][0]["results"]
        ops = operations[frame["predecessor"]["partition"]["stageId"], int(frame["commitSeq"])]
        require(target in result["targets"] and ops and ops[0]["operation"] == "SEND"
                and all(op["operation"] == "LOOKUP" for op in ops[1:]), "operation order")
        row.update(effect=key, attempt=attempt["attemptId"], actions=ops, frame=ref, reservation=[part, offset])
        if key not in proofs:
            continue
        confirmed, lane, final = proofs[key]
        proof = confirmed["confirmation"]
        require(confirmed == attempt | {"confirmation": proof} and lane == part and offset < final,
                "changed attempt")
        if name == "A":
            payload = raw["received"][key]["payload"]
            row["visibleNs"] = data["visible"][key]
            receipt = "receipt-" + sha256(("A\n" + key + "\n" + digest(payload)).encode()).hexdigest()
            require(receipt == proof["receiptId"], "HTTP receipt")
        else:
            source, payload, location = points[key]
            require(source == attempt and json.loads(payload)["updateId"] == proof["receiptId"], "point effect")
            row["pointCommit"] = location
        value = json.loads(payload)
        event = value["eventTime"]
        require(digest(payload) == target["payloadDigest"] and value["outputId"] == attempt["outputId"]
                and value["fields"]["value"] == row["value"]
                and event["epochSeconds"] * 1000 + event["nanoAdjustment"] // 1000000 == events[index]["sample"],
                "payload or event clock")
        at = int(proof["confirmedAtMillis"])
        row.update(confirmation=at, delay=at - row["necessaryAppend"], confirmedOffset=final)
        require(row["delay"] >= 0 and ops[-1]["finding"] == "CONFIRMED", "confirmation clock")

    ordered = [row for row in ledger.values() if row["target"] == "A"]
    require([row["effect"] + " " + row["attempt"] for row in ordered] == data["puts"]
            and [row["effect"] for row in ordered] == data["applied"]
            and set(raw["received"]) == set(data["applied"]) == set(data["visible"]), "external delivery")
    gets = data.get("gets", [])
    require(bool(gets) == fault and gets == [ordered[0]["effect"]] * (len(ordered[0]["actions"]) - 1),
            "lost confirmation")
    require(all("take" in events[index] for index in range(count)) and "take" not in events[count]
            and not responsibilities and set(proofs) == set(attempts) and len(proofs) == len(ledger), "coverage")
    require(len(stage_times) == len(frames) == len(clocks["resident-stage"]), "stage clocks")
    require(len(clocks["resident-ingress"]) == count, "ingress clock count")
    for index, row in enumerate(clocks["resident-ingress"]):
        record = events[index]
        require(int(row["offset"]) == index and int(row["append"]) == record["append"]
                and int(row["from"]) <= record["take"] <= int(row["through"]), "ingress interval")
        record["commit"] = row
    require(set(stages) == {row["stageId"] for row in data["runtimePlan"]["stages"]}, "missing stage")
    require(len(stages) == len(data["final"]["stages"]), "final stage count")
    for row in data["final"]["stages"]:
        head = row["head"]
        refs = stages[head["partition"]["stageId"]["value"]]
        require(len(refs) == int(head["commitSeq"]) and refs[-1] == head["frameDigest"]["value"], "final head")
    if not temp:
        require(len(cuts) == 1 + int(fault) and all(cut == cuts[0] for cut in cuts)
                and cuts[0]["state"] == "MISSING" and len(points) == count, "independent cut")
        invalid = [row for row in point_events if row["invalidReason"] is not None]
        require(invalid == timers and timers and point_events[-1] == timers[-1]
                and all(event["invalidReason"] == "EXPIRED" and event["value"] is None
                        and event["effectiveAt"] == event["expiresAt"] for event in timers), "expiry timer")
        require([row["position"] for row in point_events] == list(range(1, len(point_events) + 1))
                and len(point_events) == data["final"]["point"]["position"], "subscription gap")
        values = [row for row in point_events if row["value"] is not None]
        for expected, actual in zip(data["expected"], values, strict=True):
            sample = events[expected["index"]]["sample"]
            require(float(actual["value"]) == expected["value"] and instant(actual["sampleTime"]) == sample
                    and instant(actual["expiresAt"]) == sample + approval["validMillis"], "subscription value")
        valid = [row for row in clocks["resident-point"] if row["state"] == "VALID"
                 and instant(row["effective"]) <= int(row["observed"]) < instant(row["expires"])]
        output["subscription"] = dict(events=point_events, validReads=valid, initial=cuts[0])
        require(valid, "no current point observed before expiry")
    posts = [row["path"] for row in data["requests"] if row["method"] == "POST" and row["expected"] == 200]
    channel = "/channel/resident"
    require(posts == [channel] + ([channel + "/quiesce/1", channel + "/reopen/1"] if fault else []),
            "repeated command")
    for index, row in enumerate(data["requests"]):
        if row["expected"] == 200 and row["status"] != 200:
            require(data["requests"][index + 1]["method"] == "GET", "unknown operation was resubmitted")
    require("failure" not in data and data["revoked"] == "INTERRUPTED" and len(clocks["resident-ready"]) == 1 + int(fault),
            "incomplete round")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    path = args.report.resolve(strict=True)
    result = path.with_suffix(".ledger.json")
    require(path.is_relative_to(Path("target").resolve()) and not result.exists(), "private new output required")
    data = json.loads(path.read_bytes())
    output = {}
    try:
        audit(data, json.loads(path.with_suffix(".private.json").read_bytes()), output)
        output["reconciled"] = True
    except Exception as error:
        output["failure"] = type(error).__name__
        raise
    finally:
        rows = output.get("rows", [])
        output["metrics"] = {name: metric([r for r in rows if r["target"] == name])
                             for name in sorted({r["target"] for r in rows})}
        with result.open("x", encoding="utf8") as destination:
            json.dump(output, destination, indent=2, ensure_ascii=False)
        print(output["metrics"])


if __name__ == "__main__":
    main()
