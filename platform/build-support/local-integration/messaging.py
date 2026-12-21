"""真实 Kafka 事务与现有独立回执目标，不写平台运行状态。"""
import base64
import json
import re
import time
import uuid

from confluent_kafka import Consumer, KafkaError, Producer, TopicPartition
from confluent_kafka.admin import AdminClient, NewTopic

from fixture import HOST, PLATFORM, check, digest, port, properties, request, secret, stop


def consume(config, topic, isolation):
    # 以分区 EOF 为终点，不能以一次空 poll 证明中止记录不可见。
    reader = Consumer(config | {"group.id": str(uuid.uuid4()), "enable.auto.commit": False,
                                "isolation.level": isolation, "enable.partition.eof": True})
    rows = []
    try:
        reader.assign([TopicPartition(topic, 1, 0)])
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            row = reader.poll(1)
            if row is None:
                continue
            if row.error():
                check(row.error().code() == KafkaError._PARTITION_EOF, "Kafka read failed")
                return rows, row.offset()
            rows.append((row.offset(), row.value()))
        raise TimeoutError("missing partition EOF")
    finally:
        reader.close()


def topic_instance(env, topic):
    # Windows 客户端格式化的 UUID 高位与 broker 实际记录不符。只读本轮独占 KRaft 卷，
    # 核对两份分区元数据，生产和回读期间主题身份不得改变。
    ids = set()
    deadline = time.monotonic() + 20
    for partition in (0, 1):
        path = env.root / "kraft" / f"{topic}-{partition}" / "partition.metadata"
        # 建主题的 ACK 先于 broker 异步刷出元数据，缺文件不能当作有效身份。
        while not path.is_file() and time.monotonic() < deadline:
            time.sleep(.2)
        check(path.is_file(), "broker partition metadata missing")
        match = re.search(r"^topic_id: ([A-Za-z0-9_-]{22})$", path.read_text(), re.MULTILINE)
        check(match, "missing broker topic identity")
        ids.add(match[1])
    check(len(ids) == 1, "different topic identities")
    return ids.pop()


def start_broker(env):
    broker, controller = port(), port()
    endpoint = f"{HOST}:{broker}"
    cluster = base64.urlsafe_b64encode(uuid.uuid4().bytes).decode().rstrip("=")
    # Kafka StorageTool 会把以连字符开头的 UUID 当成下一个命令行选项。
    while cluster.startswith("-"):
        cluster = base64.urlsafe_b64encode(uuid.uuid4().bytes).decode().rstrip("=")
    config = properties(env.root / "broker.properties", {
        "process.roles": "broker,controller", "node.id": 1,
        "controller.quorum.bootstrap.servers": f"{HOST}:{controller}",
        "listeners": f"PLAINTEXT://{endpoint},CONTROLLER://{HOST}:{controller}",
        "advertised.listeners": f"PLAINTEXT://{endpoint}",
        "controller.listener.names": "CONTROLLER",
        "listener.security.protocol.map": "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
        "log.dirs": (env.root / "kraft").as_posix(),
        "offsets.topic.replication.factor": 1, "offsets.topic.num.partitions": 1,
        "transaction.state.log.replication.factor": 1, "transaction.state.log.min.isr": 1,
        "transaction.state.log.num.partitions": 1, "auto.create.topics.enable": "false"})
    java = env.java + ["-cp", str(env.tools.kafka / "*")]
    env.start("format", java + ["kafka.tools.StorageTool", "format", "--standalone",
                                "-t", cluster, "-c", config])
    env.start("broker", java + ["kafka.Kafka", config], broker)
    return endpoint, cluster


def kafka(env):
    endpoint, cluster = start_broker(env)
    client = {"bootstrap.servers": endpoint}
    admin = AdminClient(client)
    topic = "gewu-source-" + env.id
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    check(admin.list_topics(timeout=15).cluster_id == cluster, "unexpected Kafka cluster")
    topic_id = topic_instance(env, topic)
    producer = Producer(client | {"transactional.id": "writer-" + env.id})
    producer.init_transactions(30)
    raw = (PLATFORM / "build-verification/src/test/resources/group-temperature/v1/readings.jsonl")
    payloads = raw.read_bytes().splitlines()[:3]
    rows = []
    for i, payload in enumerate(payloads):
        # 先取 broker 对实际发送的确认，防止中止只清掉本地缓冲。
        ack = []
        producer.begin_transaction()
        producer.produce(topic, payload, partition=1, on_delivery=lambda err, msg: ack.append((err, msg)))
        check(producer.flush(15) == 0 and len(ack) == 1, "missing produce ack")
        error, msg = ack[0]
        check(not error and msg.topic() == topic and msg.partition() == 1 and msg.offset() >= 0,
              "invalid produce position")
        rows.append((msg.offset(), payload))
        if i == 1:
            producer.abort_transaction(30)
        else:
            producer.commit_transaction(30)
    all_rows, end = consume(client, topic, "read_uncommitted")
    committed, stable = consume(client, topic, "read_committed")
    check(len(rows) == 3 and rows == all_rows and committed == [rows[0], rows[2]], "transaction visibility")
    check(end == stable and stable > rows[-1][0], "incomplete Kafka read")
    check(topic_instance(env, topic) == topic_id, "Kafka topic replaced")
    env.record("kafka", cluster=cluster, topic=topic, topicId=topic_id, partition=1,
               sent=[r[0] for r in rows], readUncommitted=[r[0] for r in all_rows],
               readCommitted=[r[0] for r in committed], eof=end)


def targets(env):
    credentials = {name: secret() for name in "AB"}
    effect = "effect-" + digest(env.id.encode())
    path = "/effects/" + effect
    configs, live = {}, {}

    def start(name):
        number, file = configs[name]
        live[name] = env.start("target-" + name, env.java + [
            "-cp", PLATFORM / "build-verification/target/test-classes",
            "io.gewu.platform.verification.ReceiptTargetProcess", file], number)
        request(number, "/health")

    for name in "AB":
        store = env.root / name
        store.mkdir()
        number = port()
        configs[name] = number, properties(env.root / (name + ".properties"), {
            "store": store.as_posix(), "target-id": name, "token": credentials[name],
            "lose-on-delivery": 0, "port": number})
        start(name)

    # 两个目标故意使用同一效果键和不同内容，分别核对鉴权、持久字节和回执归属。
    for name, other in (("A", "B"), ("B", "A")):
        number, _ = configs[name]
        payload = json.dumps({"target": name}).encode()
        sha = "sha256:" + digest(payload)
        headers = {"Authorization": "Bearer " + credentials[name], "X-Gewu-Target-Id": name,
                   "X-Gewu-Effect-Digest": sha, "X-Gewu-Attempt-Id": "first"}
        request(number, path, "PUT", payload, headers | {
            "Authorization": "Bearer " + credentials[other]}, 403)
        absent = json.loads(request(number, path, headers=headers, expected=404))
        check(absent == {"targetId": name, "effectId": effect, "status": "ABSENT"}, "unexpected effect")
        ack = json.loads(request(number, path, "PUT", payload, headers))
        check(ack["effectId"] == effect and ack["targetId"] == name
              and ack["payloadDigest"] == sha and ack["receiptId"], "invalid target receipt")
        stop(live[name])
        request(configs[other][0], "/health")
        start(name)
        check(json.loads(request(number, path, headers=headers)) == ack, "receipt changed on restart")
        replay = request(number, path, "PUT", payload, headers | {"X-Gewu-Attempt-Id": "retry"})
        check(json.loads(replay) == ack, "duplicate receipt")
        request(number, path, "PUT", b"{}", headers | {"X-Gewu-Attempt-Id": "conflict",
                "X-Gewu-Effect-Digest": "sha256:" + digest(b"{}")}, 409)
        store = env.root / name
        check((store / "applied.log").read_text().splitlines() == [effect]
              and (store / (effect + ".effect")).read_bytes() == payload, "target persistence")
        env.record("target" + name, applied=1, restarted=True, sameReceipt=True,
                   peerAvailable=True, wrongToken=403, conflict=409)
