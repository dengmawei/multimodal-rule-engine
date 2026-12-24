"""隔离压差联验。启动两个 Worker JVM，在同一回环 Kafka 分区换权，再经 Nginx 核对浏览器。"""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

from confluent_kafka.admin import AdminClient, NewTopic
from acquisition import gateway, start_control, start_package
from fixture import Environment, HOST, PLATFORM, check, digest, port, properties, secret, write
from messaging import start_broker
from point_workbench import worker_host
from pressure_delivery import classpath
from proxy import identities
from registry import Registry
from storage import mysql

LAB = Path(__file__).resolve().parent
FIELDS = PLATFORM / "operator-examples/field-calculation"
CONTROL = PLATFORM / "control-service/src/test"
SPACE = "space-" + digest(b"5:local3:lab")


def prepare(env):
    root = env.root
    result = PLATFORM / "operator-examples/result-output"
    subprocess.run([sys.executable, "-B", result / "package-operator.py"], check=True)
    archives = {"asset.input": "asset-input", "asset.associate": "same-asset",
                "field.arithmetic": "field-arithmetic", "gewu.result.publish": "result-output"}
    for name, package in archives.items():
        src = (result / "target/result-output.zip" if package == "result-output"
               else FIELDS / "target/packages" / (package + "-2.0.0.zip"))
        shutil.copyfile(src, root / (name + ".zip"))
    target = json.loads((CONTROL / "resources/point-dependencies/scoped-target.json").read_bytes())
    write(root / "scoped-target.json", json.dumps(target | {"spaceId": SPACE}))

    def classes(name, paths):
        cp = os.pathsep.join(dict.fromkeys([str(root), *paths])).replace(os.sep, "/")
        return "@" + str(write(root / (name + ".args"), '-cp "' + cp + '"'))

    fields = classpath("operator-examples/field-calculation", "FieldSemanticsTest")
    worker = classes("worker", [*classpath("worker-service", "PartitionJournalTest"), *fields,
                                str(PLATFORM / "package-service/target/classes")])
    control = classes("control", classpath("control-service", "PartitionCoordinatorTest"))
    planner = classes("planner", classpath("workbench-service", "SamplingCompilationTest"))
    javac = ["javac", "-encoding", "UTF-8", "--release", "17", "-d", root]
    tests = FIELDS / "src/test/java/io/gewu"
    subprocess.run(javac + [worker, tests / "platform/worker/host/FieldPipelineFixture.java",
                            tests / "examples/fields/Samples.java", LAB / "DependencyWorker.java"], check=True)
    subprocess.run(javac + [control, CONTROL / "scenarios/point-dependencies/DependencyProbe.java"], check=True)
    subprocess.run(env.java + [planner, "io.gewu.platform.workbench.graph.application.SamplingCompilationTest",
                               SPACE, root], check=True)
    env.record("plan", sha256=digest((root / "scoped-pressure.json").read_bytes()),
               packages={key: digest((root / (key + ".zip")).read_bytes()) for key in archives})
    return worker, control


def workers(env, registry, tokens, cp, broker, cluster, topic):
    registry.publish("worker-service", """spring.application.name=worker-service
gewu.worker-preparation.enabled=true
gewu.worker-preparation.package-service-id=package-service
gewu.worker-preparation.point-capabilities=KEYED_STATE_V1
""")
    children = []
    sessions = []
    ports = set()

    def wait(name):
        deadline = time.monotonic() + 120
        while not (env.root / name).is_file():
            check(all(child.poll() is None for child in children), "worker exited before " + name)
            check(time.monotonic() < deadline, "timeout " + name)
            time.sleep(.25)
        return (env.root / name).read_text(encoding="utf-8")

    for epoch in (1, 2):
        name = "pressure-" + str(epoch)
        folder = env.root / name
        folder.mkdir()
        number, token = port(), secret()
        ports.add(number)
        host = properties(folder / "host.properties", {
            "workspace.directory": folder.as_posix(), "worker.id": name, "control.token": token,
            "packages.token": tokens["worker"], "command.capacity": 1,
            "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()})
        config = properties(folder / "bootstrap.properties", registry.bootstrap("worker-service", {
            "gewu.worker-preparation.runtime-file": host.as_posix()}))
        command = env.java + [f"-Duser.home={folder}", cp, "io.gewu.platform.worker.host.DependencyWorker",
                              env.root, SPACE, broker, cluster, topic, str(epoch), f"--server.port={number}",
                              "--spring.config.additional-location=" + config.as_uri()]
        children.append(env.start(name, command, number, cwd=folder))
        proof = worker_host(number, token)
        identity = proof["identity"]
        check(identity["workerId"] == name and proof["availableSlots"] == 1, "worker identity")
        sessions.append(identity["sessionId"])
        deadline = time.monotonic() + 40
        while True:
            hosts = json.loads(registry.api("ns/instance/list", serviceName="worker-service",
                                            groupName=registry.group))["hosts"]
            if len(hosts) == epoch and {h["port"] for h in hosts if h["healthy"] and h["ip"] == HOST} == ports:
                break
            check(time.monotonic() < deadline, "worker discovery")
            time.sleep(.25)
        grant = digest(sessions[-1].encode())
        env.record(name, epoch=epoch, healthy=len(hosts), sessionHash=grant, sdk=identity["sdkDigest"])
        write(folder / "permit", grant).rename(env.root / ("grant-" + str(epoch)))
        check(wait("first" if epoch == 1 else "second") == "COMMITTED", "missing commit")

    check(len(set(sessions)) == 2 and len({p.pid for p in children}) == 2, "worker sessions")
    check(wait("audit") == "NOT_COMMITTED", "stale attempt")
    env.record("journal", fenced=wait("fenced"), lookup=wait("audit"), replayEpoch=3,
               committed=[json.loads(wait("committed-" + str(i) + ".json")) for i in (1, 2)])
    return children


def verify(env):
    cp, probe = prepare(env)
    db, _ = mysql(env, acquisition=True)
    database = properties(env.root / "projection.properties", db["asset"])
    control = env.java + [probe, "DependencyProbe", database, PLATFORM, SPACE, env.root]
    subprocess.run(control, check=True)
    broker, cluster = start_broker(env)
    topic = "pressure-" + env.id
    admin = AdminClient({"bootstrap.servers": broker})
    config = {"cleanup.policy": "delete", "retention.ms": "-1", "retention.bytes": "-1"}
    admin.create_topics([NewTopic(topic, 1, 1, config=config)])[topic].result(30)
    del admin
    registry = Registry(env)
    identity, tokens = identities(env, acquisition=True, admission=True)
    start_package(env, registry, db, SPACE, identity)
    children = workers(env, registry, tokens, cp, broker, cluster, topic)
    outcome = subprocess.check_output(control + ["project"], text=True).strip()
    check(outcome.endswith("STALE_POINT_WINDOW"), "late projection")
    env.record("projection", late="STALE_POINT_WINDOW", pendingDecision="UNKNOWN")
    api = start_control(env, registry, db, SPACE, broker, topic, tokens,
                        f"gewu.assets.enabled=true\ngewu.assets.space-id={SPACE}\n")
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    _, wb = registry.service("workbench", """gewu.t02.proxy-enabled=true
gewu.t05.proxy-enabled=true
gewu.t05.package-service-mode=discovery
gewu.t05.package-service-id=package-service
""", {"gewu.t02.proxy-file": proxy.as_posix()})
    data = dict(number=gateway(env, api, wb), output=str(env.tools.output), space=SPACE,
                tokens={role: tokens[role] for role in ("assets", "viewer", "denied")})
    subprocess.run(["node", "tests/acceptance/point-dependencies.mjs"], cwd=PLATFORM / "workbench-ui",
                   text=True, input=json.dumps(data), check=True, timeout=145)
    check(all(child.poll() is None for child in children), "worker exited during browser verification")
    confirm_projection(env.facts, json.loads((env.tools.output / "browser.json").read_bytes()))
    registry.clear()


def confirm_projection(facts, browser):
    # 比较同一笔已提交点更新的身份和时刻。相同数值不能证明页面读取了本轮结果。
    from datetime import datetime, timezone
    rows = facts["journal"]["committed"]
    check(len(rows) == 2 and rows[0]["updateId"] != rows[1]["updateId"], "commit count")
    last = rows[-1]
    activity = browser["assets"]["detail"]["activity"]
    check("sha256:" + activity["eventId"] == last["updateId"], "browser event identity")
    check(float(activity["value"]) == last["fields"]["value"], "browser reading")
    instant = datetime.fromtimestamp(last["eventTime"]["epochSeconds"], timezone.utc)
    check(last["eventTime"]["nanoAdjustment"] == 0 and
          datetime.fromisoformat(activity["sampleTime"].replace("Z", "+00:00")) == instant, "sample time")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("mysql", "kafka", "nacos", "nginx", "output"):
        parser.add_argument("--" + name, type=lambda p: Path(p).resolve(), required=True)
    args = parser.parse_args()
    args.graph_minio = None
    args.output.mkdir(parents=True, exist_ok=False)
    parent = Path(os.environ["LOCALAPPDATA"]) / "Temp"
    check(not parent.resolve().is_relative_to(PLATFORM.parent), "private temp required")
    with tempfile.TemporaryDirectory(prefix="dp-", dir=parent) as folder:
        env = Environment(Path(folder), args)
        env.java.extend(["-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                         "-Dspring.cloud.nacos.config.timeout=30000"])
        try:
            verify(env)
        except Exception:
            for path in env.root.glob("*.log"):
                for line in path.read_text(encoding="utf-8", errors="replace").splitlines()[-55:]:
                    if line.startswith(("java.", "org.", "Caused by:")) or "DependencyWorker.java:" in line:
                        print(path.name, line[:220])
            raise
        finally:
            env.close()
    write(args.output / "workers.json", json.dumps(env.facts, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
