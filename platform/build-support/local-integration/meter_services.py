"""独立表底原报与真实首次接管。历史输入不改时，未结与准时结算分开核账。"""
import json
import time
from datetime import datetime, timezone
from decimal import Decimal
from confluent_kafka import Consumer, Producer, TopicPartition
from event_boundaries import METER, packages as archives, register
from fixture import PLATFORM, check, request
from window_services import encode

CAPS = ["PORT_DISCOVERY_V1", "KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1",
        "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP"]
FIELDS = "recordKind," + ",".join("payload." + key for key in (
    "periodId", "calendarId", "calendarVersion", "view", "start", "end", "quantity", "intervalId", "reason",
    "knownQuantity", "totalQuantity", "coveredMillis", "expectedMillis", "completeness", "cutoff",
    "resultId", "category", "closedThrough", "revision"))
BASE = 1768608000000
DELAY = 300000
HOUR = 3600000
SAMPLES = PLATFORM / "build-support/local-integration/pump-samples/v2/shifts-normal.json"


TIMELY = False


def initialize(timely):
    global TIMELY, BASE, DELAY
    TIMELY = timely
    if timely:
        # 全新授权的上一 UTC 自然日，不复用历史原报。日末到实际截止的延迟不得超过一天。
        BASE = (int(time.time()) // 86400 - 1) * 86400000
    else:
        BASE, DELAY = 1768608000000, 300000


def record_count():
    return 4 if TIMELY else 6


def packages():
    for key, manifest, raw in archives(METER | {"gewu-counter-source": "gewu.industrial.counter-source"}):
        if manifest["packageId"] == "gewu-counter-source":
            sidecar, = (PLATFORM / "operator-examples/measurement-change/target/packages").glob(
                "gewu-counter-source-1.0.0.zip.digest")
            check(sidecar.read_text().strip() == key, "archive digest")
        yield key, manifest, raw


def calendar_days(start):
    check(start == BASE, "wrong scope")
    days = []
    for day in range(3):
        begin = start + day * 24 * HOUR
        date = datetime.fromtimestamp(begin // 1000, timezone.utc).date().isoformat()
        shifts = [dict(code=code, name=code, kind="SHIFT", startMillis=str(begin + i * 8 * HOUR),
                       endMillis=str(begin + (i + 1) * 8 * HOUR)) for i, code in enumerate(("early", "mid", "night"))]
        if TIMELY:
            shifts = [dict(code="all", name="全天班", kind="SHIFT", startMillis=str(begin),
                           endMillis=str(begin + 24 * HOUR))]
        days.append(dict(date=date, replacement=False, shifts=shifts))
    return days


def configure(edit):
    # 历史三班固定延迟五分钟。独立的全天班在保存前冻结实际截止，后续不得挪动。
    global DELAY
    if TIMELY:
        DELAY = int(time.time() * 1000) + 420000 - BASE - 24 * HOUR
        check(0 < DELAY <= 24 * HOUR, "outside allowed meter settlement delay")
    graph = json.loads(edit["graphJson"])
    for node in graph["nodes"]:
        cfg = json.loads(node["configJson"])
        if node["nodeId"] == "delta":
            cfg.update(maxGapMillis=8 * HOUR)
        if node["nodeId"] in ("day", "shift"):
            cfg.update(delayMillis=DELAY)
        node["configJson"] = encode(cfg)
    edit["graphJson"] = encode(graph)


def markers(env, endpoint, storage, topic_id, snapshot, policy):
    if TIMELY:
        actions = [dict(sample=i * 28800, id=f"daily-{i}", fields=dict(reading=value, meter="local"))
                   for i, value in enumerate((1000, 1020, 1055, 1110))] + [dict(end=86400)]
    else:
        actions = json.loads(SAMPLES.read_bytes())["actions"]
    member, = snapshot["members"]
    device = snapshot["bindings"][member]["deviceId"]
    issuer = "source-" + env.id
    topic, partition = storage["sourceTopic"], storage["sourcePartition"]
    producer = Producer({"bootstrap.servers": endpoint})
    reader = Consumer({"bootstrap.servers": endpoint, "group.id": "readback-" + env.id,
                       "enable.auto.commit": False, "isolation.level": "read_committed"})
    offsets, marks, cutoffs = [], [], []
    previous = ""
    try:
        reader.assign([TopicPartition(topic, partition, 0)])
        for index, action in enumerate(actions):
            if "sample" in action:
                props = dict(reading=float(action["fields"]["reading"]), sampleId=action["id"],
                             meter=action["fields"]["meter"], previousSample=previous, rollovers="0")
                raw = encode(dict(deviceId=device, timestamp=BASE + 1000 * action["sample"], properties=props)).encode()
                producer.produce(topic, raw, partition=partition,
                                 on_delivery=lambda err, rec: offsets.append(-1 if err else rec.offset()))
                check(producer.flush(10) == 0 and offsets == list(range(len(offsets))), "unconfirmed meter input")
                record = reader.poll(10)
                check(record is not None and not record.error() and record.partition() == partition
                      and record.offset() == offsets[-1] and record.value() == raw, "unverified meter input")
                previous = action["id"]
                continue

            right = BASE + action["end"] * 1000
            check(all(row["sample"] > action["end"] for row in actions[index + 1:] if "sample" in row),
                  "unproven meter prefix")
            marks.append(dict(member=member, device=device, partition=partition, nextOffset=len(offsets),
                              throughMillis=right + 1, issuer=issuer, proofId=f"mark-{env.id}-{index}"))
            for stage in (("shift", "day") if action["end"] == 86400 else ("shift",)):
                cutoffs.append(dict(stage=stage, member=member, nextOffset=len(offsets), throughMillis=right,
                                    plannedMillis=right + DELAY, issuer=stage + "-" + env.id,
                                    proofId=f"{stage}-{env.id}-{index}"))
    finally:
        reader.close()
    check(len(offsets) == storage["maxRecords"] == record_count() and len(cutoffs) == (2 if TIMELY else 4), "incomplete meter input")
    env.record("meterEvidence", timely=TIMELY, delayMillis=DELAY, sourceOffsets=offsets, marks=marks, cutoffs=cutoffs, sourceTopicId=topic_id)
    return dict(spaceId=storage["spaceId"], operationId=storage["runId"], fingerprint=storage["planFingerprint"],
                snapshotDigest=snapshot["ref"]["contentDigest"], sourceTopicId=topic_id, nextOffset=len(offsets),
                deviceIssuers={device: issuer}, marks=marks, cutoffIssuers={c["stage"]: c["issuer"] for c in cutoffs},
                cutoffs=cutoffs, expiresAtMillis=policy["expiresAtMillis"])


def audit(env, control, api, space, tokens, operation, signed, view):
    if TIMELY:
        # 保留固定会话 HTTP 的等待预算。到期前开始接管，Worker 自行复验许可并等待真实截止。
        remaining = BASE + 24 * HOUR + DELAY - int(time.time() * 1000)
        check(remaining > 0, "deadline already passed before activation")
        if remaining > 50000:
            time.sleep((remaining - 50000) / 1000)
    try:
        result = control("/channel", b"")
    except Exception:
        # 按原运行只读查证，不生成第二个截止，也不以父命令 START 解释通道结果。
        try:
            observed = control("/channel")
            outcome = observed["request"]["value"]
        except (AssertionError, OSError, ValueError) as error:
            outcome = getattr(error, "code", None) or "LOOKUP_FAILED"
        env.record("channelFailure", original=control("/commands/prepare")["result"],
                   revision=control("")["revision"], channel=outcome)
        raise
    env.record("channel", **result)
    check(result == control("/channel") and signed == control("/commands/prepare"), "meter original changed")
    stages = result["stages"]
    check(result["nextOffset"] == record_count() and result["late"] == 0 and len(stages) == 4
          and {s["head"]["partition"]["stageId"]["value"] for s in stages} == {"source", "delta", "shift", "day"},
          "incomplete meter chain")
    intervals = [json.loads(item)["value"] for item in result["intervals"]]
    quantities = [x["payload"]["data"]["values"] for x in intervals if x["recordKind"] == "quantityInterval"]
    if TIMELY:
        check(len({x["intervalId"]["data"]["value"] for x in quantities}) == 3 and
              [Decimal(x["quantity"]["data"]["value"]) for x in quantities] == [20, 35, 55], "interval drift")
        deadline = BASE + 24 * HOUR + DELAY
        check(result["started"] < deadline <= result["observed"], "missed actual settlement deadline")
        pending = result["pending"]
        check(len(pending) == 2 and {x["stage"] for x in pending} == {"shift", "day"}
              and all(x["entries"] == 0 and x["firstTakenAtMillis"] is None
                      and result["started"] <= x["earliestTakeover"] <= x["latestTakeover"] < deadline
                      <= x["lastSealed"] <= result["observed"] for x in pending), "missing timely takeover proof")
        for branch, expected in (("shifts", "SHIFT"), ("days", "NATURAL_DAY")):
            output, = result[branch]
            value = json.loads(output)["value"]
            fields = value["payload"]["data"]["values"]
            check(value["recordKind"] == "periodFinal" and fields["view"]["data"]["value"] == expected
                  and int(fields["cutoff"]["data"]["value"]) == deadline
                  and int(fields["coveredMillis"]["data"]["value"]) == 24 * HOUR
                  and int(fields["expectedMillis"]["data"]["value"]) == 24 * HOUR
                  and Decimal(fields["knownQuantity"]["data"]["value"]) == Decimal(110)
                  and Decimal(fields["totalQuantity"]["data"]["value"]) == Decimal(110), "incomplete settlement")
    else:
        check(len({x["intervalId"]["data"]["value"] for x in quantities}) == 5 and
              [Decimal(x["quantity"]["data"]["value"]) for x in quantities] == [80, 6, 14, 100, 60],
              "wrong or duplicated interval")

        # 这里运行的是历史原报，真实接管发生在全部截止之后，不能核销为三班按时到达。
        pending = result["pending"]
        check(len(pending) == 2 and {x["stage"] for x in pending} == {"shift", "day"}
              and all(x["member"] == "P1" and x["entries"] == len(intervals)
                      and x["firstTakenAtMillis"] > BASE + 24 * HOUR + DELAY for x in pending), "pending mismatch")
        for value in result["shifts"] + result["days"]:
            row = json.loads(value)["value"]["payload"]["data"]["values"]
            check(row.get("totalQuantity", {}).get("kind", "null") == "null", "historical data finalized as timely")

    path = "/api/control/spaces/" + space + "/runs/" + operation + "/progress"
    progress = json.loads(request(api, path, headers={"Authorization": "Bearer " + tokens["reviewer"]}))
    points = [item["progress"] for item in progress["items"]]
    check(len(points) == 4 and not progress["truncated"] and not progress["hasMore"]
          and {s["compute"]["stageId"]: int(s["compute"]["committed"]) for s in points}
          == {s["head"]["partition"]["stageId"]["value"]: int(s["head"]["commitSeq"]) for s in stages}
          and all(not s["targets"] and not s["compute"].get("unresolved") for s in points), "meter progress")
    env.record("progress", **progress)
    path = "/commands/revoke"
    stop = control(path, dict(revision=view["revision"], operation="REVOKE", version=None,
                              fingerprint=None, confirmed=True))
    check(control(path) == stop and stop["result"] == "INTERRUPTED" and control("")["interrupted"]
          and control("/commands/prepare") == signed, "revoke changed original decision")
    env.record("revoked", result=stop["result"], original=signed["result"], originalRequestId=signed["requestId"])
    env.record("verified", deltaKwh=110 if TIMELY else 260, timelySettlement=TIMELY, mode="DISCARD_AUDITED",
               deliveryVerified=False, revoked=True)
