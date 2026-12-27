"""隔离主机上的正式服务拒绝路径。仅校验接线和失效保护，不产生五图成功收据。"""
import argparse
import json
import os
import re
from pathlib import Path
import tempfile
import time
from types import SimpleNamespace

from confluent_kafka.admin import AdminClient, NewTopic

from acquisition import start_control, start_package
from fixture import Environment, HOST, PLATFORM, check, digest, port, properties, request, secret, write
from messaging import start_broker, topic_instance
from proxy import identities
from storage import cache, mysql


class LocalServices:
    """离线使用各服务现有固定回环地址配置，不读取开发人员注册中心。"""

    def __init__(self, env):
        self.env = env
        self.artifacts = {}

    def service(self, module, settings="", local=None, *, launcher=None):
        env = self.env
        folder = env.root / module
        folder.mkdir()
        name = module + "-service"
        jar = PLATFORM / name / "target" / f"{name}-0.1.0-SNAPSHOT.jar"
        self.artifacts[name] = digest(jar.read_bytes())
        number = port()
        config = properties(folder / "bootstrap.properties", {
            "server.address": HOST, "server.port": number, "spring.profiles.active": "t02-isolated-test",
            **(local or {})})
        if module == "package":
            settings += "\ngewu.graph-references.enabled=true\n"
        with config.open("a", encoding="utf-8") as output:
            output.write(settings)
        command = env.java + ["-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-jar", jar,
                              "--spring.config.additional-location=" + config.as_uri()]
        child = env.start(name, command, number, cwd=folder)
        print(name, "listening", flush=True)
        return child, number


def origin(number):
    return f"http://{HOST}:{number}"


def exercise(env):
    db, _ = mysql(env, acquisition=True)
    cache(env)
    endpoint, cluster = start_broker(env)
    topic = "readings-" + env.id
    admin = AdminClient({"bootstrap.servers": endpoint})
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    source = "kafka." + cluster + "." + topic_instance(env, topic)
    space = "space-" + digest(b"5:local3:lab")
    registry = LocalServices(env)
    identity, tokens = identities(env, acquisition=True, admission=True)
    package, _, _ = start_package(env, registry, db, space, identity)
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"],
                                                        "package-service-url": origin(package)})
    graph = properties(env.root / "graph.properties", {
        "connections.file": properties(env.root / "workbench-db.properties", db["workbench"]).as_posix(),
        "service.actor": "proxy"})
    # 使用本轮实际窗口归档的精确摘要，仅作为预览能力上限，不生成安装回执。
    root = PLATFORM / "operator-examples/window-aggregation"
    archive = root / "target/packages/window-statistics-1.0.0.zip"
    profile = {"profile": "isolated-check", "ordering": ["ordered"], "time": ["point-event-time-ms-v1"],
               "publication": ["every-result"], "resourceClasses": ["standard"], "keyEncodings": ["group-key"],
               "exchange": {"FORWARD": ["ordered"]}, "bindings": [
                   {"spaceId": space, "packageDigest": "sha256:" + digest(archive.read_bytes()), "role": "OPERATOR",
                    "configJson": (root / "package/window-statistics.example.json").read_text(encoding="utf-8")}]}
    trial = env.root / "isolated"
    trial.mkdir()
    _, workbench = registry.service("workbench", """gewu.t02.proxy-enabled=true
gewu.graph-saves.enabled=true
gewu.graph-planning.enabled=true
gewu.graph-workbench.enabled=true
gewu.isolated-trial.enabled=true
""", {"gewu.t02.proxy-file": proxy.as_posix(), "gewu.graph-saves.runtime-file": graph.as_posix(),
      "gewu.graph-workbench.profile-file": write(env.root / "preview.json", json.dumps(profile)).as_posix(),
      "gewu.isolated-trial.directory": trial.as_posix()})
    directory = env.root / "worker-packages"
    directory.mkdir()
    worker_key = secret()
    runtime = properties(env.root / "worker.properties", {
        "worker.id": "isolated-worker", "control.token": worker_key,
        "packages.origin": origin(package), "packages.token": tokens["worker"],
        "workspace.directory": directory.as_posix(),
        "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()})
    _, worker = registry.service("worker", "gewu.worker-preparation.enabled=true\n",
                                 {"gewu.worker-preparation.runtime-file": runtime.as_posix()})

    cases = ["PRESSURE", "REALTIME", "WINDOW", "ALARM", "METER"]
    grants = [{"tenantId": "local", "orgId": "lab", "spaceId": space, "serviceActor": "control",
               "actorId": "reviewer", "ruleId": case, "runId": "run-" + case,
               "expiresAtMillis": int(time.time() * 1000) + 600000, "operations": ["START"]} for case in cases]
    control = start_control(env, registry, db, space, endpoint, topic, tokens,
                            """gewu.run-start.packages-service-id=
gewu.run-start.workbench-service-id=
gewu.run-start.worker-enabled=true
gewu.acquisition.backup-worker-id=isolated-worker
gewu.managed-runs.enabled=true
gewu.managed-runs.grants=""" + json.dumps(grants) + "\n",
                            {"packages.origin": origin(package), "workbench.origin": origin(workbench),
                             "worker.origin": origin(worker), "worker.token": worker_key})
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + tokens["reviewer"]}
    api = "/api/control/spaces/" + space
    graph_api = "/api/workbench/spaces/" + space
    forms = json.loads(request(workbench, graph_api + "/scenario-forms", headers=headers))
    check(set(forms) == set(cases + ["POWER"]), "unexpected form catalog")
    actual = json.loads(request(control, api + "/acquisition/source?topic=" + topic, headers=headers))
    check(actual["sourceInstanceId"] == source and actual["partitions"] == [0, 1], "incorrect Kafka binding")
    backup = actual["observation"]["backup"]
    check(backup["state"] == "DISABLED" and "committedAtMillis" not in backup, "backup must remain unproved")
    env.record("connections", artifacts=registry.artifacts, forms=sorted(forms), source=source,
               backup="DISABLED", rawArchiveVerified=False)

    rejected = []
    for case in cases:
        graph = json.loads(request(workbench, graph_api + "/graphs", "POST",
                                   json.dumps({"requestId": "new-" + case, "title": case}).encode(), headers, 201))
        graph_id = graph["graphId"]
        revision = graph["resultRevision"]
        route = graph_api + "/graphs/" + graph_id + "/revisions/" + revision
        saved = json.loads(request(workbench, route, headers=headers))
        check(not json.loads(saved["graphJson"])["nodes"], "expected empty draft")
        trial_error = json.loads(request(workbench, route + "/isolated-trial-plan", headers=headers, expected=409))
        check(trial_error["code"] == "GRAPH_PLAN_NOT_VALID", "empty draft received a trial plan")

        path = api + "/rules/" + case + "/managed-runs/run-" + case
        command = path + "/commands/start-" + case
        payload = json.dumps({"operation": "START", "revision": "0", "confirmed": True,
                              "version": "v1", "fingerprint": None}).encode()
        request(control, path, headers={"Authorization": "Bearer " + tokens["other"]}, expected=403)
        result = json.loads(request(control, command, "POST", payload, headers, 409))
        check(result["code"] == "RUN_PREPARATION_REQUIRED", "unexpected admission decision")
        check(json.loads(request(control, command, headers=headers, expected=404))["code"] == "COMMAND_NOT_OBSERVED",
              "failed preparation became a command")
        check(json.loads(request(control, path, headers=headers, expected=404))["code"] == "MANAGED_RUN_NOT_FOUND",
              "failed preparation became a run")
        rejected.append(dict(case=case, emptyDraft=graph_id, revision=revision, trial=trial_error["code"],
                             command=result["code"], started=False))
    env.record("negativeChecks", cases=rejected, accepted=0, fiveScenarioSmoke="BLOCKED")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for option in ("mysql", "redis", "kafka", "report"):
        parser.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(dir=Path(os.environ["LOCALAPPDATA"]) / "Temp") as root:
        env = Environment(Path(root), SimpleNamespace(mysql=args.mysql.resolve(strict=True),
                          redis=args.redis.resolve(strict=True), kafka=args.kafka.resolve(strict=True),
                          graph_minio=None, case="trial"))
        try:
            exercise(env)
        except Exception as error:
            # 只回显异常类型与标准业务码，服务日志和临时身份随本轮目录释放。
            for log in env.root.glob("*.log"):
                errors = re.findall(r"\b[\w.]+(?:Exception|Error)\b|\b[A-Z]+(?:_[A-Z]+){2,}\b",
                                    log.read_text(encoding="utf-8", errors="ignore"))
                if errors:
                    print(log.stem, list(dict.fromkeys(errors))[-12:], flush=True)
            for code in re.findall(rb'"code"\s*:\s*"([A-Z_]+)"', getattr(error, "data", b"")):
                print(code.decode(), flush=True)
            raise
        finally:
            env.close()
        args.report.write_text(json.dumps(env.facts, indent=2) + "\n", encoding="utf-8")
