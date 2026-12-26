"""独占来源联验。复用真实发布与暂停路径，使用一次性回环 ClickHouse 和临时身份。"""
import argparse
import base64
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import uuid

from pressure_browser import LocalEnvironment, ui
from confluent_kafka import Consumer, Producer, TopicPartition
from confluent_kafka.admin import AdminClient, NewTopic
from fixture import HOST, PLATFORM, check, properties, request, write
from messaging import topic_instance
from point_workbench import setup, browser
from raw_backup import DDL, await_true


def verify(env):
    output = env.tools.output
    database = "gewu_raw_test_" + env.id
    auth = {"X-ClickHouse-User": os.environ["RAW_TEST_USER"], "X-ClickHouse-Key": os.environ["RAW_TEST_PASSWORD"]}

    def sql(query, path="/?database=" + database):
        return request(env.tools.clickhouse_port, path, "POST", query, auth).decode().strip()

    version = sql("SELECT version()", "/")
    sql("CREATE DATABASE " + database, "/")
    sql(DDL.read_bytes())
    inactive = "z-off-" + env.id

    def backup(environment, endpoint, cluster, topic, space):
        admin = AdminClient({"bootstrap.servers": endpoint})
        admin.create_topics([NewTopic(inactive, 1, 1)])[inactive].result(30)
        source = f"kafka.{cluster}.{topic_instance(environment, topic)}"
        file = properties(env.root / "archive.properties", {"clickhouse.user": auth["X-ClickHouse-User"],
                                                            "clickhouse.password": auth["X-ClickHouse-Key"]})
        # Spring 按来源整体绑定列表，凭据文件占位符必须与其余登记字段位于同一配置源。
        environment.env["WORKER_RAW_CREDENTIALS_FILE"] = file.as_posix()
        return f"""gewu.raw-backup.enabled=true
gewu.raw-backup.origin=http://{HOST}:{env.tools.clickhouse_port}
gewu.raw-backup.database={database}
gewu.raw-backup.sources[0].enabled=true
gewu.raw-backup.sources[0].space-id={space}
gewu.raw-backup.sources[0].source-instance-id={source}
gewu.raw-backup.sources[0].bootstrap-servers={endpoint}
gewu.raw-backup.sources[0].topic={topic}
gewu.raw-backup.sources[0].credentials-file=${{WORKER_RAW_CREDENTIALS_FILE}}
""", f"""gewu.acquisition.backup-worker-id=pump-host
gewu.acquisition.additional-topics={inactive}
"""

    resources = {}
    worker, data = setup(env, lifecycle=resources, backup=backup, planning_budget_millis=60000)
    space = data["snapshot"]["ref"]["spaceId"]
    source = data["snapshot"]["stream"]["ref"]["sourceInstanceId"]
    topic = resources["topic"]
    config = {"bootstrap.servers": resources["endpoint"]}
    producer = Producer(config)
    samples = (PLATFORM / "build-verification/src/test/resources/group-temperature/v1/readings.jsonl").read_bytes()
    samples = samples.splitlines()[:3]
    records = {}
    headers = {"Authorization": "Bearer " + data["token"]}
    base = f"/api/control/spaces/{space}"
    group = f"gewu-raw-{len(space)}-{space}-{source}"

    def read(path):
        return json.loads(request(data["number"], base + path, headers=headers))

    def send(index):
        receipts = []
        producer.produce(topic, samples[index], partition=0,
                         on_delivery=lambda e, m: receipts.append(-1 if e else m.offset()))
        check(producer.flush(15) == 0 and receipts == [index], "Kafka offset")

    verified = []

    def confirm(count, commits):
        # 独立按位置核对原文字节与备份组提交，运行提交序号另从控制面核对。
        def archived():
            rows = sql("SELECT space_id,source_instance_id,kafka_partition,kafka_offset,payload_base64 "
                       "FROM raw_kafka_message ORDER BY kafka_offset FORMAT TabSeparated").splitlines()
            if len(rows) < count:
                return False
            check(rows == [f"{space}\t{source}\t0\t{i}\t{base64.b64encode(raw).decode()}"
                           for i, raw in enumerate(samples[:count])], "archive content")
            return True

        def accepted():
            row, = read("/runs")["items"]
            return row["frames"] and int(row["frames"][0]["commitSeq"]) == commits

        await_true(archived, "archive missing")
        reader = Consumer(config | {"group.id": group, "enable.auto.commit": False})
        try:
            await_true(lambda: reader.committed([TopicPartition(topic, 0)], timeout=10)[0].offset == count,
                       "backup group position")
        finally:
            reader.close()
        await_true(accepted, "run commit")
        verified.append(dict(archiveRows=count, backupNext=count, runCommit=commits))

    def observe(stage):
        params = dict(number=data["number"], token=resources["reader"], space=space, source=source,
                      inactive=inactive, output=str(output), stage=stage)
        subprocess.run(["node", "tests/acceptance/source-observation.mjs"], cwd=ui, text=True,
                       check=True, timeout=100, input=json.dumps(params))
        records[stage] = json.loads((output / (stage + ".json")).read_bytes())
        return records[stage]

    observe("initial")
    graph = browser(data, output, "create")["graph"]
    run = browser(data, output, "publish", graph=graph)["run"]
    send(0)
    send(1)
    confirm(2, 2)
    before = observe("receiving")
    browser(data, output, "pause", graph=graph, run=run)
    send(2)
    confirm(3, 2)
    time.sleep(max(0, int(before["reception"]["validUntilMillis"]) / 1000 - time.time() + 1))
    stale = observe("stale")
    check(stale["reception"] == before["reception"], "pause advanced reception")
    check(int(stale["backup"]["committedAtMillis"]) > int(before["backup"]["committedAtMillis"]),
          "backup did not advance")

    browser(data, output, "resume", graph=graph, run=run)
    confirm(3, 3)
    resumed = observe("resumed")
    check(int(resumed["reception"]["observedAtMillis"]) > int(stale["reception"]["observedAtMillis"]),
          "reception did not resume")
    current, = read("/runs")["items"]
    command = {key: current[key] for key in ("operationId", "runScope", "version", "controlRevision", "ownerEpoch")}
    command.update(action="STOP", requestId=str(uuid.uuid4()))
    receipt = request(data["number"], base + "/runs/" + run + "/commands", "POST", json.dumps(command).encode(),
                      headers | {"Content-Type": "application/json"})
    check(json.loads(receipt)["phase"] == "CONFIRMED" and read("/runs")["items"][0]["instance"] == "STOPPED",
          "stop before disconnect")

    worker.proc.terminate()
    worker.proc.wait(timeout=20)
    observe("unavailable")
    write(output / "observations.json", json.dumps(dict(clickhouse=version, verified=verified, records=records), indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for key in ("mysql", "kafka", "minio", "nacos", "loopback", "nginx", "output"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--clickhouse-port", type=int, required=True)
    args = parser.parse_args()
    args.graph_minio = args.minio
    args.output.mkdir()
    parent = str(args.output.parent)
    extended = "\\\\?\\"
    if os.name == "nt" and not parent.startswith("\\\\"):
        parent = extended + parent
    with tempfile.TemporaryDirectory(dir=parent) as root:
        environment = LocalEnvironment(Path(root.removeprefix(extended)), args)
        environment.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
        try:
            verify(environment)
        finally:
            environment.close()
