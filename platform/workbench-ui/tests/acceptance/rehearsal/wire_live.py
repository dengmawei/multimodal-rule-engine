"""独占采集目录与 Kafka。只生产一次，现场资源只在上下文内交给后续只读消费者。"""

import argparse
import json
import os
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urlencode

import four_points
import same_source
import wire_capture as contract
from ledger import index, require
from proxy_evidence import code


def save(folder, name, data):
    with (folder / (name + ".json")).open("x", encoding="utf8", newline="\n") as output:
        json.dump(data, output, ensure_ascii=False, allow_nan=False, indent=2)
        output.write("\n")


def stamp():
    return [time.time_ns() // 1_000_000, time.monotonic_ns()]


def registered_devices(catalog):
    """按精确回读的路径构造设备表。候选目录或 POST 回显不能替代持久化的采集点号。"""
    points = index(catalog["points"], ("deviceId", "fieldPath"), "catalog path")
    devices = []
    for device in sorted({key[0] for key in points}):
        rows = []
        for field in catalog["stream"]["fields"]:
            path = field["fieldPath"]
            rows.append({"fieldPath": path, "acquisitionPointId": points[device, path]["acquisitionPointId"]})
        devices.append({"deviceId": device, "points": rows})
    return devices


def provision(call, body, capture):
    """控制服务只写一次。分角色按流和解析修订回查，资产只引用登记过的点。"""
    capture["registered"] = call("writer", "/acquisition/registrations", body)
    require(capture["registered"] == {k: body[k] for k in ("stream", "devices")}, "registration receipt")
    call(
        "assets",
        "/assets/templates",
        {"id": "pump", "name": "pump", "expectedRevision": "0", "points": contract.templates()},
    )
    for member in contract.MEMBERS:
        call(
            "assets",
            "/assets/assets",
            {
                "id": member,
                "name": member,
                "expectedRevision": "0",
                "templateId": "pump",
                "templateRevision": "1",
                "points": [
                    {"templatePointId": "pump." + role, "businessPointId": member + "." + role}
                    for role in contract.UNITS
                ],
            },
        )
    for binding in contract.bindings(body):
        call("assets", "/assets/bindings", binding)
    call("assets", "/assets/groups", {"id": "G1", "expectedRevision": "0", "members": list(contract.MEMBERS)})
    capture["ref"] = call(
        "assets",
        "/assets/model-snapshots",
        {
            "id": "G1",
            "expectedRevision": "1",
            "revision": "1",
            "memberRole": "pump",
            "roles": {r: "pump." + r for r in contract.UNITS},
        },
    )


def observe(call, body, ref, origin):
    stream = body["stream"]["ref"]
    query = urlencode({k: stream[k] for k in ("streamId", "streamRevision", "parserRevision")})
    pin = urlencode({k: ref[k] for k in ("revision", "contentDigest")})
    return {
        "origin": origin,
        "catalog": call("reader", "/acquisition/catalog?" + query + "&limit=20"),
        "directory": call("viewer", "/assets"),
        "snapshot": call("viewer", "/assets/groups/G1/model-snapshot?" + pin),
    }


def broker_state(service, env, admin, config, topic):
    from confluent_kafka import Consumer, TopicPartition

    metadata = admin.list_topics(timeout=15)
    require(set(metadata.topics[topic].partitions) == {0, 1}, "partition drift")
    reader = Consumer(config | {"group.id": "bounds-" + env.id, "enable.auto.commit": False})
    try:
        bounds = [
            list(reader.get_watermark_offsets(TopicPartition(topic, p), timeout=10, cached=False))
            for p in (0, 1)
        ]
    finally:
        reader.close()
    return {
        "clusterId": metadata.cluster_id,
        "topicId": service.topic_instance(env, topic),
        "watermarks": bounds,
    }


def wait_until(origin, at_ms, cancel=None):
    # Windows 的单调钟和墙钟可能在不同毫秒跳变。两者都到达原定时刻才允许发送，
    # 不偏移后续计划。等待中也核对漂移，避免墙钟回拨导致无限等待。
    due = origin[1] + (at_ms - origin[0]) * 1_000_000
    previous = origin
    while True:
        now = stamp()
        contract.clock_step(origin, previous, now)
        remaining = max(due - now[1], (at_ms - now[0]) * 1_000_000)
        if remaining <= 0:
            return
        previous = now
        if cancel is not None:
            require(not cancel.is_set(), "feed cancelled")
            remaining = min(remaining, 250_000_000)
        time.sleep(remaining / 1e9)


def produce(writer, source, plan, producer, capture, append_type, cancel=None):
    """沿用 point_transfer.send 的串行确认边界。出现超时或歧义即停，绝不补发。"""
    origin, events = capture["originClock"], capture["events"]
    for action in plan["actions"]:
        if action["action"] != "sample":
            continue
        raw = action["raw"].encode()
        wait_until(origin, action["atMs"], cancel)
        event = {
            "order": action["order"],
            "send": stamp(),
            "sha256": same_source.sha(raw),
            "raw": raw.decode(),
        }
        if cancel is not None:
            require(not cancel.is_set(), "feed cancelled")
            contract.clock_step(origin, events[-1]["ack"] if events else capture["launch"], event["send"])
            if not events:
                require(event["send"][0] < capture["validityThroughMs"] + 15000, "stale first send")
            require(event["send"][1] - origin[1] >= (action["atMs"] - origin[0]) * 1_000_000, "early feed")
        capture["pendingSend"] = {"order": action["order"], "atMs": action["atMs"], "send": event["send"]}
        require(0 <= event["send"][0] - action["atMs"] <= contract.MAX_LAG_MS, "outside send slot")
        del capture["pendingSend"]
        events.append(event)
        replies = []

        def delivered(error, message, replies=replies):
            replies.append((stamp(), error, message))

        writer.produce(source["topic"], raw, partition=0, on_delivery=delivered)
        require(writer.flush(10) == 0 and len(replies) == 1, "delivery uncertain")
        ack, error, message = replies[0]
        require(
            error is None and message.topic() == source["topic"] and message.partition() == 0,
            "delivery failed or wrong origin",
        )
        kind, ms = message.timestamp()
        event.update(
            ack=ack,
            topic=message.topic(),
            partition=message.partition(),
            offset=message.offset(),
            appendMs=ms,
            timestampType="LogAppendTime" if kind == append_type else "invalid",
        )
        require(
            kind == append_type
            and message.offset() == len(producer["rows"])
            and event["send"][0] <= ms <= ack[0],
            "bad original receipt",
        )
        producer["rows"].append(
            {k: v for k, v in action.items() if k not in ("action", "atMs", "raw")}
            | {"offset": message.offset(), "appendMs": ms}
        )


def consume(reader, topic, end, readback, eof, append_type):
    """独立消费者只认约定分区 EOF。空轮询、数量相同和越界哨兵都不能代替 EOF。"""
    for _ in range(end + 30):
        row = reader.poll(1)
        if row is None:
            continue
        require(row.topic() == topic and row.partition() == 0, "wrong read origin")
        if row.error():
            require(
                row.error().code() == eof and row.offset() == end and len(readback["rows"]) == end,
                "wrong partition end",
            )
            readback["end"] = row.offset()
            readback["eof"] = [row.topic(), row.partition(), row.offset()]
            return
        kind, ms = row.timestamp()
        require(
            kind == append_type and row.offset() == len(readback["rows"]) < end, "unexpected physical record"
        )
        readback["rows"].append(
            {
                "offset": row.offset(),
                "raw": row.value().decode("utf8"),
                "appendMs": ms,
                "timestampType": "LogAppendTime",
            }
        )
    raise TimeoutError("missing read_committed EOF")


def prepare_source(env, service, trace, docs, anchor_ms=None, start_stack=None):
    """只做登记、批准范围和空卷核对。调用方完成装配以前不构造生产者。"""
    mode, folder = env.tools.mode, env.tools.output
    capture = docs["capture"]
    db, _ = service.mysql(env, acquisition=True)
    endpoint, cluster = service.start_broker(env)
    config = {"bootstrap.servers": endpoint}
    topic = "pumps-" + env.id
    admin = service.AdminClient(config)
    admin.create_topics([service.NewTopic(topic, 2, 1, config={"message.timestamp.type": "LogAppendTime"})])[
        topic
    ].result(30)
    space = "space-" + service.digest(b"5:local3:lab")
    registry = service.Registry(env)
    if start_stack is None:
        identity, env.tokens = service.identities(env, acquisition=True)
        service.start_package(env, registry, db, space, identity)
        control = service.start_control(env, registry, db, space, endpoint, topic, env.tokens)
    else:
        # 受信宿主可沿用本轮独占库、注册中心和 broker 装配带运行授权的服务栈。
        # 这里只启动基础服务。各图和订阅必须在回读真实快照、冻结空前缀后才启动。
        control, env.tokens = start_stack(env, service, registry, db, space, endpoint, topic)
    env.ports = {"control-service": control}
    topic_id = service.topic_instance(env, topic)
    physical = {
        "clusterId": cluster,
        "topicId": topic_id,
        "topic": topic,
        "sourceInstanceId": f"kafka.{cluster}.{topic_id}",
    }
    trace["stage"] = "mapping"
    body = contract.declaration(mode, physical | {"spaceId": space})
    gateway, mapped = env.register(control, env.tokens["writer"], body)
    capture["mapping"] = env.facts["catalog"]
    require(mapped == body, "mapping drift")

    def call(role, path, data=None):
        trace["stage"] = path.split("?")[0]
        return service.call(gateway, env.tokens[role], "/api/control/spaces/" + space + path, data)

    def origin():
        current = call("reader", "/acquisition/source?topic=" + topic)
        require(current == physical | {"partitions": [0, 1]}, "wrong physical source")
        return current

    initial = origin()
    provision(call, mapped, capture)
    ref = capture["ref"]
    before = capture["before"] = observe(call, body, ref, initial)
    registration = docs["registration"] = {
        "topic": topic,
        "stream": before["catalog"]["stream"],
        "devices": registered_devices(before["catalog"]),
        "snapshot": before["snapshot"],
        "roles": contract.ROLES,
        "unit": "U01",
    }
    require(ref == registration["snapshot"]["ref"], "wrong snapshot reference")
    logical = contract.MODES[mode]
    source = (
        body["stream"]["ref"]
        | physical
        | {
            "batch": env.id,
            "partition": 0,
            "startOffset": 0,
            "endOffsetExclusive": 50,
            "wireFormat": four_points.FORMAT,
            "captureProtocol": contract.PROFILE,
            "directoryMode": mode,
            "groupId": ref["groupId"],
            "groupRevision": before["directory"]["groups"][0]["revision"],
            "snapshotRevision": ref["revision"],
            "directoryRevision": before["directory"]["directoryRevision"],
            "snapshotDigest": ref["contentDigest"],
            "registrationSha256": four_points.registration_digest(registration),
            "referenceSha256": same_source.plan(logical)["sha256"],
        }
    )
    contract.check_catalog(source, registration, before)
    trace["stage"] = "empty"
    capture["empty"] = broker_state(service, env, admin, config, topic)
    require(
        capture["empty"] == {"clusterId": cluster, "topicId": topic_id, "watermarks": [[0, 0], [0, 0]]},
        "topic not empty",
    )
    capture["originClock"] = stamp()
    if anchor_ms is None:
        source["anchorMs"] = (capture["originClock"][0] + 64999) // 60000 * 60000
    else:
        source.update(captureProtocol=contract.REALTIME, anchorMs=anchor_ms)
    docs["manifest"] = {"mode": logical, "source": source}
    plan = docs["plan"] = same_source.wire_plan(docs.__getitem__)
    capture["sourceKey"] = plan["sourceKey"]
    for name in ("manifest", "registration", "plan"):
        save(folder, name, docs[name])
    capture["frozen"] = stamp()
    require(capture["frozen"][0] < source["anchorMs"], "late freeze")

    def inspect():
        return observe(call, body, ref, origin()), broker_state(service, env, admin, config, topic)

    return SimpleNamespace(
        endpoint=endpoint,
        control=control,
        inspect=inspect,
        folder=folder,
        audit=env.root / "review/logs/review.log",
        docs=docs,
        trace=trace,
    )


def supply(prepared, cancel=None):
    from confluent_kafka import (
        TIMESTAMP_LOG_APPEND_TIME,
        Consumer,
        KafkaError,
        TopicPartition,
    )
    from point_transfer import Producer

    docs, folder, trace = prepared.docs, prepared.folder, prepared.trace
    source, plan, capture = docs["manifest"]["source"], docs["plan"], docs["capture"]
    topic, endpoint = source["topic"], prepared.endpoint
    require((source["captureProtocol"] == contract.REALTIME) == (cancel is not None), "wrong feed mode")
    config = {"bootstrap.servers": endpoint}
    writer = Producer(config | {"enable.idempotence": True, "acks": "all", "linger.ms": 0})
    if cancel is not None:
        from wire_realtime import check_gate

        read = same_source.reader(folder)
        capture["armed"] = stamp()
        check_gate(read, capture, plan)
        capture["launch"] = stamp()
        contract.clock_step(capture["originClock"], capture["armed"], capture["launch"])
        require(
            capture["launch"][0] < source["anchorMs"]
            and capture["launch"][1]
            < capture["originClock"][1] + (source["anchorMs"] - capture["originClock"][0]) * 1_000_000,
            "late launch",
        )
    trace["stage"] = "produce"
    producer = docs["producer"] = {"source": source, "rows": []}
    produce(writer, source, plan, producer, capture, TIMESTAMP_LOG_APPEND_TIME, cancel)
    save(folder, "producer", producer)

    trace["stage"] = "readback"
    capture["readStart"] = stamp()
    readback = docs["readback"] = {"source": source, "isolation": "read_committed", "rows": []}
    reader = Consumer(
        config
        | {
            "group.id": "independent-" + source["batch"],
            "enable.auto.commit": False,
            "enable.partition.eof": True,
            "isolation.level": readback["isolation"],
        }
    )
    try:
        reader.assign([TopicPartition(topic, 0, 0)])
        consume(reader, topic, 50, readback, KafkaError._PARTITION_EOF, TIMESTAMP_LOG_APPEND_TIME)
        capture["eof"] = stamp()
    finally:
        reader.close()
    save(folder, "readback", readback)

    capture["after"], capture["final"] = prepared.inspect()
    capture["proxy"] = [line.split() for line in prepared.audit.read_text().splitlines()]
    capture["closed"] = stamp()
    trace["stage"] = "audit"
    save(folder, "capture", capture)
    result = same_source.verify_wire(same_source.reader(folder))
    require(result["captureConsistent"], "capture missing")
    save(folder, "source-check", result)
    return SimpleNamespace(
        endpoint=endpoint, source=source, plan=plan, registration=docs["registration"], report=result
    )


def capture_source(env, service, trace, docs):
    return supply(prepare_source(env, service, trace, docs))


@contextmanager
def isolated_environment(mode, folder, schedule=None):
    require(mode in contract.MODES, "unsupported directory mode")
    folder = Path(folder).resolve()
    folder.mkdir(parents=True, exist_ok=False)
    trace = {"stage": "bootstrap", "mode": mode}
    docs = {"capture": {"events": []}}
    try:
        if schedule is not None:
            save(folder, "schedule", schedule)
        import live

        class SourceEnvironment(live.LocalEnvironment):
            register = live.Rehearsal.register

        def binary(name):
            return Path(os.environ[name]).resolve(strict=True)

        tools = SimpleNamespace(
            mode=mode,
            output=folder,
            mysql=binary("MYSQLD"),
            nacos=binary("NACOS_JAR"),
            kafka=binary("GEWU_JOURNAL_KAFKA_LIBS"),
            nginx=binary("NGINX"),
            loopback=binary("LOOPBACK_JAR"),
            graph_minio=None,
        )
        with tempfile.TemporaryDirectory() as root:
            env = SourceEnvironment(Path(root), tools)
            env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
            try:
                yield env, live.service, trace, docs
                trace["stage"] = "cleanup"
            finally:
                env.close()
                audit = env.root / "review/logs/review.log"
                if "proxy" not in docs["capture"] and audit.is_file():
                    # 失败时保留原代理记录，日志格式只含方法、路径和两端状态，不含请求头或查询串。
                    docs["capture"]["proxy"] = [line.split() for line in audit.read_text().splitlines()]
    except Exception as error:
        # 不落令牌、命令行、响应原文或异常文本。只保留本轮测试目录、位置和已取到的受控样本。
        status = getattr(error, "status", None)
        trace.update(
            error=type(error).__name__,
            status=status if type(status) is int else None,
            code=code(getattr(error, "code", None)),
            completed=False,
        )
        save(folder, "failed", trace)
        for name, doc in docs.items():
            if not (folder / (name + ".json")).exists():
                save(folder, "partial-" + name, doc)
        raise RuntimeError("isolated source failed: " + type(error).__name__) from error


@contextmanager
def shared_source(mode, folder):
    """只读已投完的历史前缀，不判断实时有效性。退出后不可复用地址。"""
    with isolated_environment(mode, folder) as args:
        shared = capture_source(*args)
        args[2]["stage"] = "shared"
        yield shared


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=contract.MODES)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        with shared_source(args.mode, args.output) as shared:
            print(shared.report["sourceKey"], shared.report["wireSha256"])
    except RuntimeError as exc:
        raise SystemExit(str(exc)) from None
