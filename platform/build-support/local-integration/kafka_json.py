"""在本轮独占的 Kafka 和资产库上对照采样、登记、正式消费和同名重建。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

from confluent_kafka import Consumer, Producer, TopicPartition
from confluent_kafka.admin import AdminClient, NewTopic

from fixture import Environment, PLATFORM, check, properties, stop
from messaging import start_broker, topic_instance
from storage import mysql

FIXTURES = PLATFORM / "contract-json/src/test/resources/source-catalog"
CASES = ("v1/local", "v1/hybrid", "v2/single", "v2/multi")


def publish(env, config, topic):
    producer = Producer(config)
    receipts = []

    def delivered(error, message):
        check(error is None, "delivery failed")
        receipts.append((message.partition(), message.offset()))

    for p, case in enumerate(CASES):
        folder = FIXTURES / case
        raw = (folder / "message.json").read_bytes().strip()
        (env.root / f"{p}.raw").write_bytes(raw)
        if case.startswith("v1"):
            damaged = json.loads((folder / "records.jsonl").read_text(encoding="utf-8").splitlines()[3])
            bad = damaged["payload"].encode()
        else:
            bad = (folder / "missing.json").read_bytes().strip()
        for value in (raw, raw.replace(b"D001", b"D002"), bad, raw):
            producer.produce(topic, value, partition=p, on_delivery=delivered)
    check(producer.flush(30) == 0, "producer timeout")
    check(sorted(receipts) == [(p, n) for p in range(4) for n in range(4)], "unexpected offsets")
    env.record("receipts", positions=sorted(receipts))


def verify(env, variables, phase):
    command = ["mvn.cmd", "-B", "-ntp", "-pl", "control-service,worker-service", "-am", "test",
               "-Dtest=JsonPreviewIT,JsonReaderIT", "-Dsurefire.failIfNoSpecifiedTests=false"]
    reports = [PLATFORM / (service + "-service") / "target/surefire-reports" /
               f"TEST-io.gewu.platform.{name}.xml" for service, name in
               (("control", "control.JsonPreviewIT"), ("worker", "worker.ingress.JsonReaderIT"))]
    previous = {path: path.stat().st_mtime_ns if path.exists() else None for path in reports}
    subprocess.run(command, cwd=PLATFORM, env=os.environ | variables | {"JSON_PHASE": phase},
                   check=True, timeout=600)
    for path, stamp in previous.items():
        check(path.stat().st_mtime_ns != stamp, "missing fresh test report")
        result = ET.parse(path).getroot()
        check(int(result.attrib["tests"]) == 1 and all(int(result.attrib[key]) == 0
              for key in ("skipped", "failures", "errors")), "incomplete integration run")
    env.record("verified", phase=phase, suites=[p.name for p in reports])


def exercise(env):
    database, _ = mysql(env, acquisition=True)
    properties(env.root / "asset.properties", database["asset"])
    endpoint, cluster = start_broker(env)
    port = endpoint.split(":")[1]
    config = {"bootstrap.servers": endpoint}
    topic = "gewu-json-" + env.id
    admin = AdminClient(config)
    check(admin.list_topics(timeout=20).cluster_id == cluster, "unexpected broker")
    admin.create_topics([NewTopic(topic, 4, 1)])[topic].result(30)
    original = topic_instance(env, topic)
    env.record("original", cluster=cluster, topic=topic, topicId=original)
    variables = {"JSON_TOPIC": topic, "JSON_TRIAL": str(env.root), "POINT_KAFKA_PORT": port,
                 "JSON_SOURCE": f"kafka.{cluster}.{original}"}
    publish(env, config, topic)
    reader = Consumer(config | {"group.id": topic, "enable.auto.commit": False})
    try:
        positions = [TopicPartition(topic, p, 1) for p in range(4)]
        reader.commit(offsets=positions, asynchronous=False)
        for step in ("before", "after"):
            offsets = [tp.offset for tp in reader.committed(positions, timeout=30)]
            check(offsets == [1] * 4, "consumer group moved")
            env.record("group", step=step, positions=offsets)
            if step == "before":
                verify(env, variables, "original")
    finally:
        reader.close()

    # Windows 可能在删除已打开的日志段时退出。只处理本轮收到删除回执的主题；
    # 停机后隔离临时卷残留分区，原 KRaft 元数据必须证明主题已删除，禁止重新格式化。
    admin.delete_topics([topic])[topic].result(30)
    del admin
    time.sleep(3)
    broker = env.children[-1]
    env.record("deleted", exitBeforeStop=broker.poll())
    stop(broker)
    volume = (env.root / "kraft").resolve()
    for partition in range(4):
        old = volume / f"{topic}-{partition}"
        if old.exists():
            check(old.resolve().parent == volume and volume.parent == env.root.resolve(), "unexpected partition")
            old.rename(env.root / old.name)
    env.start("restart", env.java + ["-cp", str(env.tools.kafka / "*"), "kafka.Kafka",
                                     env.root / "broker.properties"], int(port))
    admin = AdminClient(config)
    metadata = admin.list_topics(timeout=30)
    check(metadata.cluster_id == cluster and topic not in metadata.topics, "deletion not verified")
    admin.create_topics([NewTopic(topic, 4, 1)])[topic].result(30)
    replacement = topic_instance(env, topic)
    check(replacement != original, "topic identity reused")
    env.record("rebuilt", cluster=cluster, topic=topic, topicId=replacement)
    publish(env, config, topic)
    verify(env, variables, "rebuilt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--kafka", required=True, type=Path)
    parser.add_argument("--mysql", required=True, type=Path)
    args = parser.parse_args()
    args.kafka = args.kafka.resolve()
    args.mysql = args.mysql.resolve()
    check((args.kafka / "kafka_2.13-4.1.2.jar").is_file() and args.mysql.is_file(), "tools missing")
    with tempfile.TemporaryDirectory(prefix="gewu-json-") as directory:
        env = Environment(Path(directory), args)
        try:
            exercise(env)
        finally:
            env.close()
