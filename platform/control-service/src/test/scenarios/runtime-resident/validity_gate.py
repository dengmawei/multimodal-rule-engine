"""本机受信宿主核对真实登记和空来源。sourceKey 的算法与 same_source.scope_key 一致。"""
from hashlib import sha256
import json
import re


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def scope_key(source):
    require(source["sourceInstanceId"] == "kafka." + source["clusterId"] + "." + source["topicId"]
            and all(isinstance(source[k], str) and source[k].strip() for k in
                    ("spaceId", "clusterId", "topic", "topicId", "batch", "parserRevision", "snapshotDigest"))
            and re.fullmatch(r"(?:sha256:)?[0-9a-f]{64}", source["snapshotDigest"])
            and all(type(source[k]) is int and source[k] >= 0 for k in
                    ("partition", "startOffset", "endOffsetExclusive"))
            and source["startOffset"] < source["endOffsetExclusive"], "source scope")
    return sha256(json.dumps(source, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()).hexdigest()


def inspect_scope(env, service, stamp):
    from confluent_kafka import Consumer, TopicPartition

    facts = env.facts
    inspection = dict(start=stamp())
    facts.setdefault("inspections", []).append(inspection)
    snapshot = facts["snapshot"]
    ref = snapshot["ref"]
    space = ref["spaceId"]
    topic = "realtime-" + env.id
    base = "/api/control/spaces/" + space

    def read(suffix):
        return service.call(env.api, env.tokens["reviewer"], base + suffix)

    physical = read("/acquisition/source?topic=" + topic)
    topic_id = service.topic_instance(env, topic)
    require(physical["topic"] == topic and physical["topicId"] == topic_id and physical["partitions"] == [0, 1],
            "source identity")
    directory = read("/assets")
    frozen = read("/assets/groups/G1/snapshot?revision=1&contentDigest=" + ref["contentDigest"])
    require(directory["directoryRevision"] == snapshot["directoryRevision"] and frozen["ref"] == ref
            and ref["groupId"] == "G1" and str(ref["revision"]) == "1", "snapshot revision")
    catalog = read("/acquisition/catalog?streamId=temperature&streamRevision=1&parserRevision=1")
    stream = catalog["stream"]["ref"]
    expected = [dict(deviceId=device, fieldPath="properties.temp", acquisitionPointId=device + ".temp")
                for device in ("D101", "D102")]
    require(catalog["points"] == expected and not catalog["nextAfter"] and stream["spaceId"] == space
            and stream["sourceInstanceId"] == physical["sourceInstanceId"] and stream["streamId"] == "temperature"
            and str(stream["streamRevision"]) == str(stream["parserRevision"]) == "1", "wrong registration")
    inspection.update(directoryFinish=stamp(), physical=physical, catalog=catalog, ref=ref,
                      directoryRevision=directory["directoryRevision"])
    reader = Consumer({"bootstrap.servers": env.endpoint, "group.id": env.id + "-inspect",
                       "enable.auto.commit": False, "allow.auto.create.topics": False})
    try:
        inspection["offsets"] = list(reader.get_watermark_offsets(TopicPartition(topic, 0), timeout=5, cached=False))
        require(inspection["offsets"] == [0, 0], "nonempty prefix")
    finally:
        reader.close()
    inspection.update(finish=stamp())
    # 本专项只有两个温度点。代理四点图必须使用其完整冻结清单，不能复用此隔离摘要。
    source = dict(spaceId=space, topic=topic, topicId=topic_id, clusterId=physical["clusterId"],
                  sourceInstanceId=physical["sourceInstanceId"], batch=env.id, partition=0, startOffset=0,
                  endOffsetExclusive=50, streamRevision=stream["streamRevision"], parserRevision=stream["parserRevision"],
                  directoryRevision=directory["directoryRevision"], snapshotDigest=ref["contentDigest"],
                  registrationSha256=sha256(json.dumps(catalog, sort_keys=True, separators=(",", ":")).encode()).hexdigest(),
                  anchorMs=facts["anchorMs"])
    require(source == facts.setdefault("frozenSource", source), "source changed")
    return source


def approve(source, storage, topic_id):
    require(source["spaceId"] == storage["spaceId"] and source["clusterId"] == storage["clusterId"]
            and source["topicId"] == topic_id and source["topic"] == storage["sourceTopic"]
            and source["partition"] == storage["sourcePartition"] and source["startOffset"] == storage["startOffset"]
            and source["endOffsetExclusive"] == storage["endOffsetExclusive"]
            and storage["validMillis"] == 15000 and storage["resident"] and storage["subscriber"] is None,
            "wrong approval")
    return scope_key(source)


def check_clock(facts, observation, empty):
    storage = facts["approval"]
    source = facts["frozenSource"]
    report = observation["report"]
    clock, progress = report["validity"], report["progress"]
    require(clock.keys() == {"clockId", "runId", "sourceKey", "throughMs", "validMillis", "proofSha256"}
            and clock["runId"] == storage["runId"] and clock["validMillis"] == 15000
            and clock["sourceKey"] == storage["validitySourceKey"] == scope_key(source)
            and clock["clockId"] and re.fullmatch("[0-9a-f]{64}", clock["proofSha256"])
            and progress["source"] == source["sourceInstanceId"] and progress["partition"] == source["partition"]
            and progress["snapshot"] == source["snapshotDigest"] and progress["expected"] == 2
            and progress["stageSeq"] == progress["ingressSeq"] and progress["sequence"] > 0
            and clock["throughMs"] < progress["wakeMs"] <= progress["submitMs"] <= progress["confirmedMs"]
            <= observation["finish"][0], "wrong validity proof")
    if empty:
        require(progress["generation"] == 1 and progress["nextOffset"] == progress["ingressSeq"] == 0
                and progress["valid"] == progress["expiries"] == 0 and report["lastExpiry"] is None
                and observation["finish"][0] - 15000 < clock["throughMs"], "pre-feed clock")
    return clock


def check_gate(facts):
    first, final = facts["gate"]
    before, after = (check_clock(facts, item, True) for item in (first, final))
    anchor = facts["anchorMs"]
    require(first["start"][0] <= first["finish"][0] and final["start"][0] <= final["finish"][0]
            and first["start"][1] <= first["finish"][1] <= final["start"][1] <= final["finish"][1]
            and before["clockId"] == after["clockId"] and before["proofSha256"] != after["proofSha256"]
            and before["throughMs"] <= after["throughMs"] and after["throughMs"] > anchor - 15000
            and first["finish"][0] < anchor - 5000 <= final["start"][0] <= final["finish"][0] < anchor,
            "reused, stale or missed validity check")
