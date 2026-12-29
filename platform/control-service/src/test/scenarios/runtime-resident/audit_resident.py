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
from validity_gate import check_clock, check_gate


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


def gaps(rows, events):
    """按输入位点保留分母。未生效是已接管未结的子集，绝不视为交付。"""
    missing = [r for r in rows if r["delay"] is None]
    taken = [r for r in missing if "take" in events[r["index"]]]
    return dict(total=len(rows), confirmed=len(rows) - len(missing), unsettled=len(taken),
                notTaken=len(missing) - len(taken),
                expiredNotApplied=[r["index"] for r in taken if "expiredOriginal" in r])


def layout(data):
    """从签发写者及已批点路由确定辅助分区，待查日志不参与推导。"""
    origins = data["signed"]["atDecision"]["origins"]
    writers = {(r["stage"], r["partition"]) for r in origins}
    stages = data["runtimePlan"]["stages"]
    require(len(writers) == len(origins) == sum(s["partitions"] for s in stages)
            and writers == {(s["stageId"], "p0") for s in stages}
            and all(s["partitions"] == 1 for s in stages), "wrong signed writer layout")
    auxiliary = 2 * len(origins)
    routes = {}
    if data["approval"]["subscriber"] is not None:
        routes.update({"channel-points": auxiliary, "channel-subscription": auxiliary + 1})
    routes["channel-ingress"] = auxiliary + len(routes)
    if "validitySourceKey" in data["approval"]:
        require(len(routes) == 1, "unexpected validity route")
        routes["channel-validity"] = auxiliary + 1
    return routes


def check_layout(data, raw):
    routes = layout(data)
    origins = {}
    for part, offset, _, _, body in raw["records"]:
        record = json.loads(body)
        if record.get("format") != "worker-partition-v1":
            continue
        scope = record["writer"]["partition"]
        stage = scope["stageId"]["value"]
        approval = data["approval"]
        owner = approval["subscriber"] if stage == "channel-subscription" else approval["runId"]
        head = record["head"]
        require(routes.get(stage) == part and scope == head["partition"] and scope["runScope"]["value"] == owner
                and scope["spaceId"]["value"] == approval["spaceId"] and scope["partitionId"]["value"] == "p0",
                "wrong auxiliary partition")
        if offset == 0:
            require(stage not in origins and head["commitSeq"] == head["nextPosition"] == 0, "wrong origin")
            origins[stage] = head["frameDigest"]["value"]
    require(origins.keys() == routes.keys(), "missing auxiliary origin")
    return routes, origins


def audit(data, raw, output):
    approval = data["approval"]
    fault = data["mode"] == "fault"
    run = approval["runId"]
    temp = approval["subscriber"] is None
    timed = "validitySourceKey" in approval
    count = approval["endOffsetExclusive"]
    targets = ["A"] if temp else ["A", "dp"]
    require(raw["round"] == data["round"] and run == data["activation"]["operationId"]
            and approval["resident"] and count == (50 if timed else 67) and approval["maxRecords"] == 17
            and data["runtimePlan"]["planFingerprint"] == approval["planFingerprint"], "scope")
    routes, origins = check_layout(data, raw)
    output["layout"] = routes
    if timed and "source" not in data and "gate" in data:
        # 拒发现场没有业务位点，保留时钟原件查证，不能拿空流冒充覆盖。
        output["plannedHttp"] = 49
        stage = data["runtimePlan"]["stages"][1]["stageId"]
        entries = []
        for part, _, _, _, body in raw["records"]:
            item = json.loads(body)
            if not item.get("batch"):
                continue
            require(part == routes["channel-validity"], "unexpected intake before gate")
            step, = item["batch"]["steps"]
            entry = decode(step["source"])
            require(entry["clock"] and entry["cut"]["sequence"] == 0
                    and entry["cut"]["ingress"] == origins["channel-ingress"], "wrong empty clock")
            entries.append((item, entry))
        logs = [dict(re.findall(r"(\w+)=([^ ]+)", row)) for row in data["timing"]
                if row.startswith("resident-validity ")]
        output["readCosts"] = audit_reads(data, entries, logs, stage)
        check_gate(data)
    require(len(data.get("source", [])) == count + 1, "source incomplete")
    require(len(data["schedule"]) == count + 1 and "feedRejected" not in data, "schedule incomplete")
    previous = data["originClock"]
    events, members = {}, {}
    for offset, append, sample in data["source"]:
        plan = data["schedule"][offset]
        delay = offset // 2 * 400 if temp and offset < count - 1 else offset * 200
        if timed:
            delay = offset // 2 * 5000 if offset < count else 120200
        lead = data["anchorMs"] - data["originClock"][0] if timed else 500
        previous = check_send(data["originClock"], previous, plan, lead + delay, append)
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

    if timed:
        # 在校验交付前即固定完整分母。失败时 finally 仍用同一批行回填已查证的确认。
        output["timedHttp"] = timed_http(output["rows"])
    frames, attempts, proofs, points = {}, {}, {}, {}
    historical, empty = {}, set()
    stages, point_events, timers, cuts = defaultdict(list), [], [], []
    stream = set()
    entries, ingress = [], {}
    inlet = routes["channel-ingress"]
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
                if stage == "channel-validity":
                    require(timed and part == inlet + 1 and not step["points"] and not step["deliveries"]
                            and not step["downstream"], "wrong validity channel")
                    entries.append((item, source))
                elif stage == "channel-ingress":
                    require(part == inlet, "wrong ingress partition")
                    seq = item["head"]["commitSeq"]
                    if timed:
                        previous_head = item["batch"]["predecessor"]
                        if seq == 1 and not ingress:
                            ingress[0] = previous_head["frameDigest"]["value"]
                        require(seq == len(ingress) and previous_head["commitSeq"] == seq - 1
                                and previous_head["frameDigest"]["value"] == ingress[seq - 1], "ingress prefix")
                    ingress[seq] = item["head"]["frameDigest"]["value"]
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
                    require(not temp and part == routes["channel-points"], "wrong point partition")
                    if step["kind"] == "INPUT" and not step["points"]:
                        # 旧失败原件缺失点正文，只保留空批差额，核对其余原尝试后仍须拒绝。
                        empty.add(source["effectId"])
                        continue
                    update, = step["points"]
                    payload = b64decode(update["payload"], validate=True).decode()
                    if step["kind"] == "TIMER":
                        timers.append(json.loads(payload))
                    else:
                        if step["trigger"]["sourceInstance"]["value"] == "resident-point-late-v1":
                            original = decode(source["original"])
                            key = original["effectId"]
                            require(timers and not step["changes"] and not step["deliveries"] and not step["downstream"]
                                    and item["batch"]["attemptId"]["value"] == original["attemptId"]
                                    and step["trigger"]["itemId"]["value"] == key
                                    and step["trigger"]["offset"] == int(original["committed"]["commitSeq"])
                                    and update["binding"]["value"] == "7", "unproven history")
                            historical[key] = source["checkedAt"], timers[-1]
                            source = original
                        key = source["effectId"]
                        require(key not in points and update["point"]["value"] == "dp", "point binding")
                        points[key] = source, payload, [part, offset, stamp]
                elif stage == "channel-subscription":
                    require(not temp and part == routes["channel-subscription"], "wrong subscription partition")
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
        require(target in result["targets"] and ((not ops and key in empty)
                or (ops and ops[0]["operation"] == "SEND"
                    and all(op["operation"] == "LOOKUP" for op in ops[1:]))), "operation order")
        row.update(effect=key, attempt=attempt["attemptId"], actions=ops, frame=ref, reservation=[part, offset])
        if key in historical:
            checked, timer = historical[key]
            original, payload, location = points[key]
            value = json.loads(payload)
            event = value["eventTime"]
            sample = events[index]["sample"]
            material = ["publication-point-v1", [attempt["outputId"], "out1", "dp", "7", "VALUE"]]
            require(name == "dp" and key not in proofs and original == attempt
                    and digest(payload) == target["payloadDigest"] and value["outputId"] == attempt["outputId"]
                    and value["updateId"] == digest(json.dumps(material, separators=(",", ":")))
                    and value["objectId"] == "P101" and value["kind"] == "VALUE" and value["nodeId"] == "out1"
                    and value["fields"]["value"] == row["value"]
                    and event["epochSeconds"] * 1000 + event["nanoAdjustment"] // 1000000 == sample
                    and timer in point_events and timer == point_events[-1] and timer["invalidReason"] == "EXPIRED"
                    and instant(timer["sampleTime"]) < sample < instant(timer["effectiveAt"])
                    and sample + approval["validMillis"] <= checked <= location[-1]
                    and len(ops) == 1 and ops[0]["finding"] == "NOT_APPLIED", "history cannot confirm")
            row["expiredOriginal"] = dict(pointCommit=location, checkedAt=checked, update=value["updateId"])
            continue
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

    if not temp:
        output["observedPoints"] = dict(values=sum(event["value"] is not None for event in point_events),
                                         timers=len(timers), empty=len(empty), cuts=len(cuts))
        require(not empty and not historical, "point not applied")
    require(len(handoffs) == sum(len(frame["handoffs"]) for frame in frames.values()), "handoff count")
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
    if timed:
        output["timedHttp"] = timed_http(output["rows"])
        require(temp and not cuts and not point_events and not points, "unexpected point output")
        audit_validity(data, output, entries, ingress, stages, clocks, events, frames, raw)
    posts = [row["path"] for row in data["requests"] if row["method"] == "POST" and row["expected"] == 200]
    channel = "/channel/resident"
    require(posts == [channel] + ([channel + "/quiesce/1", channel + "/reopen/1"] if fault else []),
            "repeated command")
    for index, row in enumerate(data["requests"]):
        if row["expected"] == 200 and row["status"] != 200:
            require(data["requests"][index + 1]["method"] == "GET", "unknown operation was resubmitted")
    require("failure" not in data and data["revoked"] == "INTERRUPTED" and len(clocks["resident-ready"]) == 1 + int(fault),
            "incomplete round")


def check_collection(frames, raw, contribution):
    frame = frames[contribution["commitDigest"]]
    transfer, = frame["handoffs"]
    token = transfer["payloadDigest"]
    text = raw["inputs"][token]
    require(token == digest(text), "altered collection")
    message = json.loads(text)
    row, = message["rows"]
    event = json.loads(row["event"])["value"]
    payload = event["payload"]["data"]["values"]
    members = [item["data"]["values"] for item in payload["temp"]["data"]["values"]]
    require(event["recordKind"] == "COLLECTION" and payload["ageMs"]["data"]["value"] == 15000
            and payload["expectedCount"]["data"]["value"] == 2
            and [item["member"]["data"]["value"] for item in members] == ["P101", "P102"], "wrong roster")
    current, = [item for item in members if item["member"]["data"]["value"] == contribution["member"]]
    sample = current["at"]["data"]
    require(int(sample["epochSeconds"]) * 1000 + int(sample["nanoAdjustment"]) // 1000000 == contribution["sampleMs"]
            and float(current["value"]["data"]["value"]) == 10. + contribution["offset"], "wrong contribution")


def timed_http(rows):
    """沿用实际来源位点。缺确认仍占原组分母，界外哨兵和失效不得产生业务效果。"""
    require([r["index"] for r in rows] == list(range(1, 50))
            and all(r["target"] == "A" for r in rows), "wrong timed HTTP offsets")

    def group(items):
        return dict(offsets=[r["index"] for r in items], metrics=metric(items))

    return dict(waitingOffset=0, interval=group([r for r in rows if r["index"] < 48]),
                boundary=group([r for r in rows if r["index"] >= 48]), total=metric(rows))


def original_report(data, item, entry, log, stage):
    """按 SamplingValidity.report 和 WorkerPreparationCodec 的记录声明顺序，从已核原件重建摘要。"""
    head, cut, state = item["head"], entry["cut"], entry["state"]
    source, storage = data["frozenSource"], data["approval"]
    require(entry["clock"] is True and entry["sourceKey"] == storage["validitySourceKey"]
            and entry["generation"] == int(log["generation"])
            and re.fullmatch("sha256:[0-9a-f]{64}", entry["origin"]), "not a validity clock")
    clock_id = entry["origin"][7:]
    through, age = state["throughMs"], storage["validMillis"]
    expiry = state["lastExpiry"]
    if expiry is not None:
        expiry = {k: expiry[k] for k in ("sequence", "dueMs", "wakeMs", "state")}
    progress = dict(request=log["request"], generation=entry["generation"], snapshot=source["snapshotDigest"],
                    source=source["sourceInstanceId"], partition=source["partition"], nextOffset=cut["nextOffset"],
                    ingressSeq=cut["sequence"], ingressDigest=cut["ingress"], stage=stage, stageSeq=cut["sequence"],
                    stageDigest=cut["stage"], expected=2, valid=len(state["active"]),
                    nextDueMs=min((r["sampleMs"] + age for r in state["active"]), default=None),
                    sequence=head["commitSeq"], digest=head["frameDigest"]["value"], wakeMs=entry["wakeMs"],
                    submitMs=entry["submitMs"], confirmedMs=int(log["confirmed"]), expiries=state["expiries"])
    material = ["sampling-validity-v1", clock_id, through, progress, expiry]
    proof = sha256(json.dumps(material, separators=(",", ":"), ensure_ascii=False, allow_nan=False).encode()).hexdigest()
    clock = dict(clockId=clock_id, runId=storage["runId"], sourceKey=entry["sourceKey"],
                 throughMs=through, validMillis=age, proofSha256=proof)
    return dict(validity=clock, progress=progress, lastExpiry=expiry)


def audit_reads(data, entries, logs, stage):
    """逐次关联真实 GET、当时所见会话代次和已提交时钟。相同序号可读多次，每次独立验全件。"""
    reads, timings = data["validityReads"], data["revisionTimings"]
    calls, view, origin = [], None, None
    for i, request in enumerate(data["requests"]):
        if "view" in request:
            require(type(request["view"]) is int and 0 <= request["view"] < len(data["views"])
                    and request["path"] != "/channel/resident/validity", "invalid resident view")
            view = data["views"][request["view"]]
            if origin is None and view["generation"] == 1:
                origin = view["request"]["value"]
        if request["path"] != "/channel/resident/validity":
            continue
        if request["expected"] != 200:
            require(request["status"] == request["expected"] and request["status"] in (403, 409),
                    "unexpected validity access")
            continue
        require(request["method"] == "GET" and view is not None, "unbound validity read")
        calls.append((i, request, view))
    require(len(entries) == len(logs) and len(calls) == len(reads) == len(timings), "missing validity read")

    costs = []
    previous_ns = previous_seq = previous_generation = previous_through = 0
    for (i, request, view), observation, text in zip(calls, reads, timings, strict=True):
        fields = dict(re.findall(r"(\w+)=([^ ]+)", text))
        observed = observation["report"]
        require(type(observation["request"]) is int and observation["request"] == i
                and request["status"] == (503 if observed is None else 200)
                and fields["run"] == data["approval"]["runId"]
                and previous_ns <= observation["start"][1] <= request["startNs"] <= request["finishNs"]
                <= observation["finish"][1], "validity read interval")
        previous_ns = observation["finish"][1]
        cost = dict(request=i, status=request["status"], sequence=None, revisionNs=int(fields["revisionNanos"]),
                    getNs=request["finishNs"] - request["startNs"])
        costs.append(cost)
        if observed is None:
            continue

        seq = observed["progress"]["sequence"]
        require(type(seq) is int and 1 <= seq <= len(entries) and seq >= previous_seq, "invalid read sequence")
        item, entry = entries[seq - 1]
        generation = entry["generation"]
        require(item["head"]["commitSeq"] == seq and entry["origin"] == origin
                and previous_generation <= generation == view["generation"]
                and logs[seq - 1]["request"] == view["request"]["value"], "wrong read generation")
        expected = original_report(data, item, entry, logs[seq - 1], stage)
        # 响应字段顺序可不同，布尔值、浮点数不能冒充整数。摘要只按上面的原协议计算。
        require(json.dumps(observed, sort_keys=True, allow_nan=False) == json.dumps(expected, sort_keys=True)
                and expected["validity"]["throughMs"] >= previous_through, "readback does not match journal")
        check_clock(data, observation, False)
        previous_seq, previous_generation, previous_through = seq, generation, expected["validity"]["throughMs"]
        cost.update(sequence=seq, generation=generation, proofSha256=expected["validity"]["proofSha256"])
    return costs


def audit_validity(data, output, entries, ingress, stages, clocks, events, frames, raw):
    check_gate(data)
    reads = [r for r in data["validityReads"] if r["report"] is not None]
    live_read, expiry_read = data["liveRead"], data["expiryRead"]
    require(len(reads) >= 4 and reads[:2] == data["gate"] and live_read in reads and expiry_read in reads
            and reads[1]["request"] < live_read["request"] < expiry_read["request"], "missing independent reads")
    inspect = data["inspections"][-1]
    require(inspect["offsets"] == [0, 0] and data["anchorMs"] - 5000 <= inspect["start"][0]
            and inspect["start"][1] <= inspect["directoryFinish"][1] <= inspect["finish"][1]
            <= inspect["grantFinish"][1] <= reads[1]["start"][1], "late recheck")
    current = check_clock(data, live_read, False)
    live = live_read["report"]["progress"]
    require(live["nextOffset"] == 50 and live["valid"] == live["expected"] == 2 and live["expiries"] == 0
            and live_read["finish"][0] < live["nextDueMs"] == data["anchorMs"] + 135000, "current clock missing")
    latest = check_clock(data, expiry_read, False)
    require(current["clockId"] == latest["clockId"], "clock changed across restart")
    final = expiry_read["report"]
    require(final["progress"]["sequence"] == len(entries) and latest["clockId"] ==
            reads[0]["report"]["validity"]["clockId"], "wrong final clock")
    # 用首个已提交贡献反查真实关系分区，零位点从该帧与入口原批的前驱独立取证。
    first = next((entry["cut"]["stage"] for _, entry in entries if not entry["clock"]), None)
    require(first in frames, "missing first contribution")
    predecessor = frames[first]["predecessor"]
    stage = predecessor["partition"]["stageId"]
    require(stages[stage][0] == first and int(predecessor["commitSeq"]) == 0, "wrong relation stage")
    stage_heads = [predecessor["frameDigest"], *stages[stage]]
    require(len(entries) == len(clocks["resident-validity"]), "missing validity commits")
    consumed, through, last = 0, 0, None
    expiry, active = None, {}
    for n, ((item, entry), log) in enumerate(zip(entries, clocks["resident-validity"], strict=True), 1):
        head, batch = item["head"], item["batch"]
        step, = batch["steps"]
        cut, state = entry["cut"], entry["state"]
        require(entry["sourceKey"] == data["approval"]["validitySourceKey"]
                and entry["origin"] == "sha256:" + latest["clockId"]
                and int(log["generation"]) == entry["generation"]
                and int(log["seq"]) == head["commitSeq"] == n
                and log["clock"] == str(entry["clock"]).lower() and int(log["ingress"]) == cut["sequence"]
                and int(log["through"]) == state["throughMs"] and int(log["expiries"]) == state["expiries"]
                and (last is None or batch["predecessor"] == last)
                and head["frameDigest"]["value"] == digest(json.dumps(batch, ensure_ascii=False, separators=(",", ":")))
                and entry["wakeMs"] == int(log["wake"]) <= entry["submitMs"] == int(log["submit"])
                <= int(log["confirmed"]), "validity journal chain")
        if entry["clock"]:
            require(step["kind"] == "TIMER" and entry["contribution"] is None, "clock moved source")
            through = entry["wakeMs"] - 1
            expired = [row["sampleMs"] + 15000 for row in active.values() if row["sampleMs"] + 15000 <= through]
            if expired and len(active) == 2:
                require(expiry is None, "repeated expiry")
                expiry = dict(sequence=n, dueMs=min(expired), wakeMs=entry["wakeMs"], state="UNKNOWN")
            active = {key: row for key, row in active.items() if row["sampleMs"] + 15000 > through}
        else:
            record = events[consumed]
            member = "P102" if consumed % 2 else "P101"
            contribution = dict(member=member, sampleMs=record["sample"], offset=consumed,
                                payloadDigest=record["digest"], commitDigest=stages[stage][consumed], available=True)
            require(step["kind"] == "INPUT" and contribution == entry["contribution"], "contribution mismatch")
            check_collection(frames, raw, contribution)
            active[member] = contribution
            consumed += 1
        require(cut["nextOffset"] == cut["sequence"] == head["nextPosition"] == consumed
                and cut["ingress"] == ingress[consumed] and cut["stage"] == stage_heads[consumed]
                and state["throughMs"] == through and state["lastExpiry"] == expiry
                and state["expiries"] == int(expiry is not None)
                and state["active"] == [active[k] for k in sorted(active)], "invalid validity prefix")
        last = head
    require(expiry and expiry["dueMs"] == data["anchorMs"] + 135000 and not active and consumed == 50,
            "missing terminal UNKNOWN")
    costs = audit_reads(data, entries, clocks["resident-validity"], stage)
    output.update(realtimeIdleValidity="UNKNOWN", expiry=expiry, readCosts=costs, recheck=inspect)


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
        if "failure" in output and "timedHttp" in output:
            output["timedHttp"] = timed_http(rows)
        output["metrics"] = {name: metric([r for r in rows if r["target"] == name])
                             for name in sorted({r["target"] for r in rows})}
        output["gaps"] = {name: gaps([r for r in rows if r["target"] == name], output["source"])
                          for name in output["metrics"]}
        with result.open("x", encoding="utf8") as destination:
            json.dump(output, destination, indent=2, ensure_ascii=False)
        print(output["metrics"])


if __name__ == "__main__":
    main()
