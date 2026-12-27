"""本轮隔离机组的完整来源和受信进度。只为本脚本独占的新主题出具已核实前缀。"""
import json
from confluent_kafka import Consumer, Producer, TopicPartition
from event_boundaries import ALARM, packages as archives
from fixture import check, request
from window_services import encode

CAPS = ["PORT_DISCOVERY_V1", "KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1",
        "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME",
        "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP"]
FIELDS = ",".join("payload." + key for key in (
    "transition", "episodeId", "effectiveTime", "conditionSince", "policy", "phase", "inputs",
    "triggers", "recoveries", "groups", "groupsStatus", "transitions", "duplicates", "conflicts"))
BASE = 1798336800000
BATCHES = [(0, 90.), (40, 90.), (50, 90.), (75, 90.), (100, 90.), (110, None),
           (130, 78.), (150, 83.), (170, 78.), (200, None), (3600, None)]


def packages():
    return archives(ALARM | {"group-temperature-snapshot": "gewu.industrial.group-temperature-snapshot"})


def markers(env, endpoint, storage, topic_id, snapshot, policy):
    # 本地来源掌握完整有限序列，可承诺某时刻之前不会再有原报。禁止对外部流按空读或墙钟推定进度。
    members = sorted(snapshot["members"])
    check(len(members) == 2 and storage["startOffset"] == 0, "expected isolated two-device source")
    devices = {m: snapshot["bindings"][m]["deviceId"] for m in members}
    issuers = {d: "local-" + env.id + "-" + d for d in devices.values()}
    plan = [(BASE + t * 1000, d, v) for t, v in BATCHES if v is not None
            for d in list(devices.values())[:1 if t == 40 else 2]]
    check(len(issuers) == 2 and len(plan) == storage["maxRecords"] == 15, "incomplete source plan")

    topic, partition = storage["sourceTopic"], storage["sourcePartition"]
    producer = Producer({"bootstrap.servers": endpoint})
    reader = Consumer({"bootstrap.servers": endpoint, "group.id": "audit-" + env.id,
                       "enable.auto.commit": False, "isolation.level": "read_committed"})
    offsets, marks = [], []
    try:
        reader.assign([TopicPartition(topic, partition, 0)])
        for second, _ in BATCHES:
            through = BASE + second * 1000
            while len(offsets) < len(plan) and plan[len(offsets)][0] == through:
                index = len(offsets)
                at, device, value = plan[index]
                raw = encode(dict(deviceId=device, timestamp=at, properties=dict(de=value, nde=18.))).encode()
                producer.produce(topic, raw, partition=partition,
                                 on_delivery=lambda err, rec: offsets.append(-1 if err else rec.offset()))
                check(producer.flush(10) == 0 and offsets == list(range(index + 1)), "unconfirmed source")
                record = reader.poll(10)
                check(record is not None and not record.error() and record.partition() == partition
                      and record.offset() == index and record.value() == raw, "source prefix mismatch")
            check(all(at > through for at, _, _ in plan[len(offsets):]), "unclosed source prefix")
            for member, device in devices.items():
                marks.append(dict(member=member, device=device, partition=partition, nextOffset=len(offsets),
                                  throughMillis=through, issuer=issuers[device],
                                  proofId=f"proof-{env.id}-{second}-{member}"))
    finally:
        reader.close()
    env.record("markers", sourceOffsets=offsets, marks=marks, sourceTopicId=topic_id)
    return dict(spaceId=storage["spaceId"], operationId=storage["runId"], fingerprint=storage["planFingerprint"],
                snapshotDigest=snapshot["ref"]["contentDigest"], sourceTopicId=topic_id, nextOffset=len(offsets),
                deviceIssuers=issuers, marks=marks, expiresAtMillis=policy["expiresAtMillis"])


def audit(env, control, api, space, tokens, operation, signed, view):
    try:
        result = control("/channel", b"")
    except Exception:
        env.record("channelFailure", original=control("/commands/prepare")["result"], revision=control("")["revision"])
        raise
    env.record("channel", **result)
    check(result == control("/channel") and signed == control("/commands/prepare"), "unknown original")
    stages = result["stages"]
    expected = {name: len(BATCHES) for name in ("condition", "sustained-alarm", "mapping", "count")}
    expected["source"] = 15 + len(BATCHES) * 2
    check(result["nextOffset"] == 15 and result["late"] == 0 and len(stages) == 5
          and {s["head"]["partition"]["stageId"]["value"]: s["next"] for s in stages} == expected,
          "incomplete alarm chain")

    def payload(event):
        return {k: v["data"].get("value", v["data"]) if v["kind"] != "null" else None
                for k, v in json.loads(event)["value"]["payload"]["data"]["values"].items()}

    fired, cleared = map(payload, result["alarms"])
    check(fired["episodeId"] == cleared["episodeId"] and fired["transition"] == "TRIGGERED"
          and cleared["transition"] == "RECOVERED", "episode mismatch")
    for row, since, at in ((fired, 50, 110), (cleared, 170, 200)):
        check(row["policy"] == "STRICT" and int(row["conditionSince"]["epochSeconds"]) == BASE // 1000 + since
              and int(row["effectiveTime"]["epochSeconds"]) == BASE // 1000 + at, "alarm interval mismatch")
    count, = map(payload, result["values"])
    check(count["phase"] == "FINAL" and count["groups"] is None and count["groupsStatus"] == "MISSING_OBJECT"
          and [int(count[k]) for k in ("inputs", "triggers", "recoveries", "transitions", "duplicates", "conflicts")]
          == [2, 1, 1, 2, 0, 0], "event or object count mismatch")

    path = "/api/control/spaces/" + space + "/runs/" + operation + "/progress"
    progress = json.loads(request(api, path, headers={"Authorization": "Bearer " + tokens["reviewer"]}))
    points = [item["progress"] for item in progress["items"]]
    check(len(points) == 5 and not progress["truncated"] and not progress["hasMore"]
          and {s["compute"]["stageId"]: int(s["compute"]["committed"]) for s in points}
          == {s["head"]["partition"]["stageId"]["value"]: int(s["head"]["commitSeq"]) for s in stages}
          and all(not s["targets"] and not s["compute"].get("unresolved") and s["window"]["branch"] == "COMPLETE"
                  and int(s["window"]["trustedThroughMillis"]) == BASE + 3600000 for s in points), "alarm progress")
    env.record("progress", **progress)
    path = "/commands/revoke"
    stop = control(path, dict(revision=view["revision"], operation="REVOKE", version=None,
                              fingerprint=None, confirmed=True))
    check(control(path) == stop and stop["result"] == "INTERRUPTED" and control("")["interrupted"]
          and control("/commands/prepare") == signed, "revoke changed original decision")
    env.record("verified", triggered=110, recovered=200, transitions=2, distinctObjects=None,
               mode="DISCARD_AUDITED", deliveryVerified=False, revoked=True)
