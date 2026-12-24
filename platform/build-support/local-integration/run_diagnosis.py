"""独占本机服务，使用实际控制入口观察 Kafka 分区、目标回执和 Worker 确定失败。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from urllib.parse import urlencode
import zipfile

from confluent_kafka import Producer
from fixture import Environment, HOST, PLATFORM, check, properties, request, write
from messaging import consume
from point_recovery import start_target
from point_workbench import browser, setup, UI


class DiagnosisEnvironment(Environment):
    def compile(self):
        # 仅测试宿主装入 Worker 的计算类。使用本轮控制制品中的依赖，不改变部署制品或服务发现。
        libs = self.root / "libs"
        libs.mkdir()
        jar = PLATFORM / "control-service/target/control-service-0.1.0-SNAPSHOT.jar"
        with zipfile.ZipFile(jar) as archive:
            for name in archive.namelist():
                if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                    (libs / Path(name).name).write_bytes(archive.read(name))
        # 探针只借用 Worker 字节码。其 ClickHouse 模板与应用配置归 Worker 所有，
        # 整个 classes 目录入路径会让控制服务的 MyBatis 误加载另一服务的 SQL。
        worker = PLATFORM / "worker-service/target/classes"
        with zipfile.ZipFile(libs / "diagnosis-worker-classes.jar", "w") as archive:
            for path in (worker / "io/gewu/platform/worker").rglob("*.class"):
                archive.write(path, path.relative_to(worker))
        self.cp = os.pathsep.join(map(str, (self.root, PLATFORM / "control-service/target/classes",
                                           libs / "*")))
        target = PLATFORM / "build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java"
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", self.cp, "-d", self.root,
                        Path(__file__).with_name("RunDiagnosisProbe.java"), target], check=True)

    def start(self, name, command, *args, **kwargs):
        if name == "control-service":
            index = command.index("-jar")
            command = command[:index] + ["-cp", self.cp, "io.gewu.platform.worker.ingress.RunDiagnosisProbe",
                                         *command[index + 2:]]
        return super().start(name, command, *args, **kwargs)


def verify(env, output):
    env.compile()
    broker = {}
    _, data = setup(env, diagnosis=broker)
    # 每一步实际成功后才通知宿主。运行材料写完前不得开始消费。
    (env.root / "workspace-ready").touch(exist_ok=False)
    graph = browser(data, output, "create")["graph"]
    (env.root / "graph-created").touch(exist_ok=False)
    browser(data, output, "repair", graph=graph)
    r1 = data["snapshot"]
    space = r1["ref"]["spaceId"]
    assets = f"/api/control/spaces/{space}/assets"

    def call(path, body=None):
        headers = {"Authorization": "Bearer " + data["token"], "Content-Type": "application/json"}
        return json.loads(request(data["number"], path, "POST" if body else "GET",
                                  json.dumps(body).encode() if body else None, headers))

    revision = call(assets)["groups"][0]["revision"]
    call(assets + "/snapshots", dict(id="G1", expectedRevision=revision,
                                     templatePointId="pump.driveTemperature", revision="2"))
    ref = call(assets)["groups"][0]["snapshots"][1]
    r2 = call(assets + "/groups/G1/snapshot?" + urlencode({k: ref[k] for k in ("revision", "contentDigest")}))
    check(r2["members"] == ["P101", "P102", "P103"], "frozen membership")
    draft = call(f"/api/workbench/spaces/{space}/graphs/{graph}")
    nodes = {n["operatorType"]: n["nodeId"] for n in json.loads(draft["graphJson"])["nodes"]}
    node_ids = dict(input=nodes["gewu.point.input"], associate=nodes["gewu.member.association"],
                    mean=nodes["gewu.set.mean"], output=nodes["gewu.result.output"])

    # 回读实际来源位置。第二次采样恰好令首泵过期，第四次输入为确定的事件时间回退。
    samples = (PLATFORM / "build-verification/src/test/resources/group-temperature/v1/readings.jsonl").read_bytes().splitlines()
    config = {"bootstrap.servers": broker["endpoint"]}
    producer = Producer(config)
    raw = [samples[0], samples[1].replace(b"1767225600000", b"1767225615000"),
           samples[0].replace(b"1767225600000", b"1767225616000"), samples[2]]
    for line in raw:
        producer.produce(broker["topic"], line, partition=1)
    check(producer.flush(15) == 0, "Kafka sends")
    del producer
    rows, end = consume(config, broker["topic"], "read_committed")
    check(rows == list(enumerate(raw)) and end == 4, "source positions")
    (env.root / "readings.jsonl").write_bytes(b"\n".join(line for _, line in rows))
    target, token = start_target(env, lose_on_delivery=1)
    settings = dict(space=space, graph=graph, broker=broker["endpoint"], cluster=broker["cluster"],
                    origin=f"http://{HOST}:{target}", token=token, reviewer=data["token"],
                    revision=draft["revision"], fingerprint=draft["analysis"]["plan"]["planFingerprint"])
    for key, snapshot in (("r1", r1), ("r2", r2)):
        settings[key] = snapshot["ref"]["contentDigest"]
        write(env.root / (key + ".json"), json.dumps(snapshot, ensure_ascii=False, separators=(",", ":")))
    properties(env.root / "probe.properties", settings)
    (env.root / "drive").touch()
    # 计划复核和 Kafka 建日志属于探针准备，第二帧提交后再独立计时浏览器的观测请求。
    deadline = time.monotonic() + 100
    while not (env.root / "missing-committed").exists():
        check(time.monotonic() < deadline, "missing member frame not committed")
        time.sleep(.2)
    params = dict(root=str(env.root), output=str(output), graph=graph, nodes=node_ids,
                  denied=broker["denied"], other=broker["other"])
    subprocess.run(["node", "tests/acceptance/run-diagnosis.mjs"], cwd=UI, check=True,
                   timeout=160, text=True, input=json.dumps(data | params))

    deadline = time.monotonic() + 45
    while not (env.root / "audited").exists():
        check(time.monotonic() < deadline, "journal audit not complete")
        time.sleep(.2)
    audit = json.loads((env.root / "audit.json").read_bytes())
    failure = json.loads((env.root / "failure.json").read_bytes())
    report = json.loads((output / "browser.json").read_bytes())
    for cause, boundary in (("MISSING", "second"), ("PENDING", "head"), ("UNKNOWN", "head"), ("FAILED", "head")):
        frame = report[cause]["frames"][0]
        saved = audit[boundary]
        check(frame["frameDigest"] == saved["frameDigest"]["value"]
              and frame["commitSeq"] == str(saved["commitSeq"])
              and frame["nextPosition"] == str(saved["nextPosition"]), cause + " commit mismatch")
    lost = report["UNKNOWN"]["deliveries"][0]
    check(all(lost[k] == audit[k] for k in ("effectId", "outputId", "attemptId")), "delivery mismatch")
    check(audit["progress"]["state"] == "ACKNOWLEDGED" and audit["progress"]["receiptId"]["value"] == report["receiptId"]
          and audit["progress"]["delivery"]["payloadDigest"]["value"] == lost["payloadDigest"]
          and audit["eventId"] == report["UNKNOWN"]["eventId"], "receipt mismatch")
    check(audit["head"] == failure["before"] and failure["eventId"] == report["FAILED"]["eventId"]
          and failure["reason"] in report["FAILED"]["reason"], "failure mismatch")
    store = env.root / "target"
    logs = {key: (store / (key + ".log")).read_text().splitlines()
            for key in ("put-requests", "applied", "lookup-requests")}
    effect = lost["effectId"]
    check(logs["put-requests"] == [effect + " " + lost["attemptId"]] and logs["applied"] == [effect]
          and logs["lookup-requests"] == [effect] * 3, "duplicate or missing target operation")
    audit.update(failure=failure, target=logs, snapshots=[r1["ref"], r2["ref"]], nodes=node_ids)
    write(output / "journal.json", json.dumps(audit, ensure_ascii=False, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("mysql", "kafka", "nacos", "nginx", "minio", "output"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=True)
    args = parser.parse_args()
    args.graph_minio = args.minio
    args.output.mkdir(parents=True, exist_ok=False)
    parent = str(args.output.parent)
    extended = "\\\\?\\"
    if sys.platform == "win32" and not parent.startswith("\\\\"):
        parent = extended + parent
    with tempfile.TemporaryDirectory(prefix="diag-", dir=parent) as root:
        env = DiagnosisEnvironment(Path(root.removeprefix(extended)), args)
        env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
        try:
            verify(env, args.output)
            print("PASS run diagnosis", flush=True)
        finally:
            env.close()


if __name__ == "__main__":
    main()
