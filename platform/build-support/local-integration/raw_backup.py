"""隔离回环 F1。新建独占 Kafka 和随机 ClickHouse 测试库，禁止使用共享或生产端口。"""
import argparse
import base64
import http.server
import json
import os
from pathlib import Path
import threading
import time
from urllib.parse import parse_qs, urlsplit

from confluent_kafka import Consumer, OFFSET_INVALID, Producer, TopicPartition
from confluent_kafka.admin import AdminClient, NewTopic

from fixture import Environment, HOST, PLATFORM, check, digest, port, properties, request, stop
from messaging import start_broker, topic_instance

DDL = PLATFORM / "worker-service/src/main/resources/db/clickhouse/raw_kafka_message.sql"
SAMPLES = PLATFORM / "contract-json/src/test/resources/source-catalog/v1"
JAR = PLATFORM / "worker-service/target/worker-service-0.1.0-SNAPSHOT.jar"


def await_true(test, reason):
    deadline = time.monotonic() + 120
    while not test():
        check(time.monotonic() < deadline, reason)
        time.sleep(.5)


def run(env, args, proxy):
    database = "gewu_raw_test_" + env.id
    auth = {"X-ClickHouse-User": os.environ["RAW_TEST_USER"],
            "X-ClickHouse-Key": os.environ["RAW_TEST_PASSWORD"]}

    def sql(body, path="/?database=" + database):
        return request(args.clickhouse_port, path, "POST", body, auth).decode()

    version = sql("SELECT version()", "/").strip()
    sql("CREATE DATABASE " + database, "/")
    sql(DDL.read_bytes())
    schema = sql("SHOW CREATE TABLE raw_kafka_message")
    check("toIntervalDay(30)" in schema or "INTERVAL 30 DAY" in schema, "TTL")
    env.record("storage", version=version, database=database, ddl=digest(DDL.read_bytes()),
               worker=digest(JAR.read_bytes()), ttlDays=30)

    endpoint, cluster = start_broker(env)
    config = {"bootstrap.servers": endpoint}
    topics = [f"raw-{name}-{env.id}" for name in ("local", "hybrid", "off", "effect")]
    admin = AdminClient(config)
    for future in admin.create_topics([NewTopic(t, 2, 1) for t in topics]).values():
        future.result(30)
    check(admin.list_topics(timeout=15).cluster_id == cluster, "cluster")
    sources = ["kafka." + cluster + "." + topic_instance(env, topic) for topic in topics[:3]]
    env.record("registration", instances=sources, enabled=[True, True, False])
    producer = Producer(config)
    expected = {}

    def emit(index, partition, position, value):
        receipts = []
        producer.produce(topics[index], value=value, partition=partition,
                         on_delivery=lambda err, msg: receipts.append((err, msg.partition(), msg.offset())))
        check(producer.flush(15) == 0 and receipts == [(None, partition, position)], "broker position")
        if index != 2:
            expected[sources[index], partition, position] = value

    def rows():
        actual = {}
        result = sql("SELECT space_id, source_instance_id, kafka_partition, kafka_offset, payload_base64 "
                     "FROM raw_kafka_message FORMAT TabSeparated")
        for row in result.splitlines():
            space, source, part, pos, value = row.split("\t")
            key = source, int(part), int(pos)
            check(space == "plant-a" and key not in actual, "wrong space or duplicate position")
            actual[key] = None if value == r"\N" else base64.b64decode(value, validate=True)
        return actual

    for i, name in enumerate(("local", "hybrid")):
        samples = (SAMPLES / name / "records.jsonl").read_text(encoding="utf-8").splitlines()
        for position, line in enumerate([samples[0], samples[2], samples[3]]):
            emit(i, 0, position, json.loads(line)["payload"].encode())
    emit(2, 0, 0, b"disabled")

    blocked, dropped = threading.Event(), threading.Event()
    mode = "offline"
    writes = []

    class Gate(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            params = parse_qs(urlsplit(self.path).query)
            check(params.get("database") == [database], "wrong DB")
            check(all(self.headers.get(k) == v for k, v in auth.items()), "wrong auth")
            insert = body.startswith(b"INSERT")
            local = sources[0] in params.get("param_source", []) or sources[0].encode() in body
            if local and mode == "offline":
                blocked.set()
                return
            result = sql(body, self.path).encode()
            if insert:
                writes.append(body.count(b"plant-a\t"))
                if local and mode == "lose-ack":
                    dropped.set()
                    return
            self.send_response(200)
            self.send_header("Content-Length", str(len(result)))
            self.end_headers()
            self.wfile.write(result)

    proxy.RequestHandlerClass = Gate
    threading.Thread(target=proxy.serve_forever, daemon=True).start()
    credentials = properties(env.root / "private.properties",
                             {"clickhouse.user": auth["X-ClickHouse-User"],
                              "clickhouse.password": auth["X-ClickHouse-Key"]})
    listener = port()
    settings = {"server.address": HOST, "server.port": listener, "gewu.raw-backup.enabled": "true",
                "gewu.raw-backup.origin": f"http://{HOST}:{proxy.server_port}",
                "gewu.raw-backup.database": database}
    for i, source in enumerate(sources):
        prefix = f"gewu.raw-backup.sources[{i}]."
        for k, v in {"enabled": str(i != 2).lower(), "space-id": "plant-a", "source-instance-id": source,
                     "topic": topics[i], "bootstrap-servers": endpoint,
                     "credentials-file": credentials.as_posix()}.items():
            settings[prefix + k] = v
    properties(env.root / "application.properties", settings)
    command = env.java + ["-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-jar", JAR]
    groups = ["gewu-raw-7-plant-a-" + source for source in sources] + ["gewu-source-control-" + env.id]
    readers = [Consumer(config | {"group.id": group, "enable.auto.commit": False}) for group in groups]

    def progress(index):
        part = [TopicPartition(topics[index % 3], i) for i in (0, 1)]
        offsets = readers[index].committed(part, timeout=15)
        check(all(p.error is None for p in offsets), "group query")
        return [None if p.offset == OFFSET_INVALID else p.offset for p in offsets]

    try:
        readers[3].commit(offsets=[TopicPartition(topics[0], 0, 1)], asynchronous=False)
        worker = env.start("worker", command, listener)
        check(blocked.wait(90), "did not observe disconnect")
        await_true(lambda: progress(1) == [3, None], "other source did not progress")
        check(progress(0) == [None, None] and rows() == {k: v for k, v in expected.items()
                                                        if k[0] == sources[1]}, "disconnect advanced")
        env.record("offline", local=progress(0), hybrid=progress(1), formal=progress(3))

        mode = "online"
        await_true(lambda: progress(0) == [3, None], "failed to recover")
        check(rows() == expected, "malformed bytes not retained")
        env.record("recovered", local=progress(0), positions=len(expected))
        mode = "lose-ack"
        emit(0, 0, 3, b"\xff\x00\t\n")
        check(dropped.wait(90), "missing injected response loss")
        mode = "offline"
        check(progress(0) == [3, None] and rows() == expected, "unknown result")
        env.record("lostAck", local=progress(0), positions=len(expected))
        stop(worker)

        mode = "online"
        env.start("restart", command, listener)
        await_true(lambda: progress(0) == [4, None], "restart did not confirm")
        check(sum(writes) == 7, "retried already persisted data")
        emit(0, 1, 0, b"")
        emit(0, 1, 1, None)
        await_true(lambda: progress(0) == [4, 2], "partition 1")
        actual = rows()
        check(actual == expected and sum(writes) == len(actual), "different raw bytes or duplicate")
        check(progress(2) == [None, None] and progress(3) == [1, None], "group interference")
        ends = [readers[3].get_watermark_offsets(TopicPartition(topics[3], i), timeout=10)[1] for i in (0, 1)]
        check(ends == [0, 0], "unexpected output")
        env.record("restart", local=progress(0), hybrid=progress(1), disabled=progress(2), formal=progress(3),
                   effectEnd=ends, inserted=sum(writes), positions=len(actual))
        for (source, partition, position), value in sorted(actual.items()):
            env.record("verified", source=sources.index(source), partition=partition, offset=position,
                       sha256=None if value is None else digest(value))

        # 人工预置异内容，只写本轮新库。冲突不能覆盖已有行、推进位点或阻塞另一来源。
        sql("INSERT INTO raw_kafka_message "
            "(space_id,source_instance_id,kafka_partition,kafka_offset,payload_base64) FORMAT TabSeparated\n"
            f"plant-a\t{sources[0]}\t0\t4\tb3JpZ2luYWw=\n")
        emit(0, 0, 4, b"different")
        await_true(lambda: "RAW_POSITION_CONFLICT partition=0 offset=4" in
                   (env.root / "restart.log").read_text(encoding="utf-8", errors="replace"), "conflict not detected")
        emit(1, 0, 3, b"still-active")
        await_true(lambda: progress(1) == [4, None], "healthy source stalled")
        expected[sources[0], 0, 4] = b"original"
        check(rows() == expected and progress(0) == [4, 2], "conflict changed progress or data")
        check(progress(3) == [1, None], "formal position changed")
        env.record("conflict", local=progress(0), hybrid=progress(1), stored="original", refused="different")
    finally:
        for reader in readers:
            reader.close()
        proxy.shutdown()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--kafka", type=Path, required=True)
    parser.add_argument("--clickhouse-port", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    check(not args.output.resolve().is_relative_to(PLATFORM.parent), "private runtime must be outside repository")
    args.output.mkdir()
    env = Environment(args.output.resolve(), args)
    try:
        with http.server.ThreadingHTTPServer((HOST, 0), None) as proxy:
            run(env, args, proxy)
    finally:
        env.close()
