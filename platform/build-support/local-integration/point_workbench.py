"""本机独占的工作台联验。资产快照、包代次和 Worker 身份全部来自本轮服务。"""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from confluent_kafka.admin import AdminClient, NewTopic

from acquisition import gateway, start_control, start_package
from asset_bindings import verify_assets
from fixture import Environment, HOST, PLATFORM, check, digest, port, properties, request, secret, stop, write
from graph_points import install, UI
from messaging import start_broker
from point_recovery import compile_probe, start_target, verify_effect
from proxy import identities
from registry import Registry
from storage import mysql


def worker_host(number, token, command=None):
    headers = {"X-Gewu-Worker-Control-Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if command:
        closed = request(number, "/internal/worker/preparations/close", "POST", json.dumps(command).encode(), headers)
        check(json.loads(closed)["state"] == "CLOSED", "missing close acknowledgement")
    return json.loads(request(number, "/internal/worker/point-admission", headers=headers))


class Worker:
    """只操作本轮私有工作目录及 Nacos 分组。固定地址重启后重新读取宿主证据。"""
    def __init__(self, env, registry, tokens):
        self.env, self.registry = env, registry
        folder = env.root / "host"
        folder.mkdir()
        self.token = secret()
        self.settings = {
            "workspace.directory": folder.as_posix(), "worker.id": "pump-host",
            "control.token": self.token, "packages.token": tokens["worker"], "command.capacity": 1,
            "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()}
        self.file = properties(folder / "host.properties", self.settings)
        self.proc, self.number = registry.service("worker", """gewu.worker-preparation.enabled=true
gewu.worker-preparation.package-service-id=package-service
gewu.worker-preparation.point-capabilities=KEYED_STATE_V1
""", {"gewu.worker-preparation.runtime-file": self.file.as_posix()})
        self.original = worker_host(self.number, self.token)
        check(self.original["availableSlots"] == 1 and self.original["capabilities"] == ["KEYED_STATE_V1"],
              "expected a dedicated Worker")
        self.config = registry.configs["worker-service.properties"]

    def change(self, mode, space):
        if mode == "full":
            # 真实关闭命令会保留幂等回执。占用本轮唯一的槽位，不下发准备或执行命令。
            payload = (PLATFORM / "docs/point-admission/frozen.json").read_text(encoding="utf-8")
            sha = "sha256:" + digest(payload.encode())
            proof = self.original["identity"]
            command = dict(commandId="closed", workerId=proof["workerId"], sessionId=proof["sessionId"],
                           spaceId=space, runId="closed-run", runScope="closed-scope", graphId="cold",
                           graphRevision="1", planPayload=payload, planPayloadDigest=sha,
                           runSpecFingerprint="sha256:" + digest(("sample-run-spec-v1\ncold\n1\n" + sha).encode()),
                           bindings=[dict(referenceId="closed-reference", packageDigest=sha,
                                          catalogGeneration="1", validationAttemptId="closed-attempt")],
                           recoveryPoint=None)
            host = worker_host(self.number, self.token, command)
            check(host["availableSlots"] == 0, "worker not full")
            return host

        check(mode in ("denied", "missing", "ready"), "unexpected host transition")
        stop(self.proc)
        data_id = "worker-service.properties"
        content = self.config.replace("KEYED_STATE_V1", "") if mode == "missing" else self.config
        params = dict(dataId=data_id, group=self.registry.group)
        if self.registry.configs[data_id] != content:
            check(self.registry.api("cs/configs", "POST", **params, content=content, type="properties") == b"true",
                  "worker capabilities not published")
            self.registry.wait_config(params, content)
            self.registry.configs[data_id] = content
        worker_id = "outside-scope" if mode == "denied" else "pump-host"
        properties(self.file, self.settings | {"worker.id": worker_id})
        self.proc = self.env.start("worker-service", self.proc.args, self.number, cwd=self.env.root / "worker-service")
        self.registry.registered("worker-service", self.number)
        host = worker_host(self.number, self.token)
        check(host["identity"]["workerId"] == worker_id and host["identity"]["sdkDigest"] ==
              self.original["identity"]["sdkDigest"] and host["availableSlots"] == 1 and
              host["capabilities"] == ([] if mode == "missing" else ["KEYED_STATE_V1"]), "unexpected worker")
        return host


def prepare_assets(env, api, space, tokens, topic, asset):
    def call(action, body=None):
        path = f"/api/control/spaces/{space}/acquisition/" + action
        headers = {"Authorization": "Bearer " + tokens["writer"], "Content-Type": "application/json"}
        return json.loads(request(api, path, "POST" if body else "GET",
                                  json.dumps(body).encode() if body else None, headers))

    source = call("source?topic=" + topic)
    stream = json.loads((PLATFORM / "build-verification/src/test/resources/point-contracts/v1/stream.json").read_bytes())
    stream["ref"].update(spaceId=space, sourceInstanceId=source["sourceInstanceId"])
    devices = [{"deviceId": f"D{i}", "points": [
        {"fieldPath": "properties." + code, "acquisitionPointId": f"cp{i}" + code}
        for code in ("de", "nde")]} for i in (1, 2, 3)]
    check(call("registrations", dict(topic=topic, stream=stream, devices=devices))["devices"] == devices,
          "catalog registration")
    return verify_assets(env, api, tokens, asset, stream, prepare_only=True)


def setup(env, observation=None, *, diagnosis=None, lifecycle=None):
    db, asset = mysql(env, acquisition=True)
    endpoint, cluster = start_broker(env)
    topic = "temperature-" + env.id
    admin = AdminClient({"bootstrap.servers": endpoint})
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    del admin
    space = "space-" + digest(b"5:local3:lab")
    registry = Registry(env)
    identity, tokens = identities(env, acquisition=True, admission=True)
    pkg, settings, files = start_package(env, registry, db, space, identity)
    install(env, pkg, tokens["editor"], space)
    worker = Worker(env, registry, tokens)
    sdk = worker.original["identity"]["sdkDigest"]
    bridge = secret()
    options = ""
    targets = {}
    transfer = getattr(env.tools, "case", None) == "transfer"
    if lifecycle is not None:
        lifecycle.update(endpoint=endpoint, topic=topic, pkg=pkg, control=tokens["control"], asset=asset,
                         reader=tokens["reader"], database=db["control"])
        options = "gewu.run-start.point-lifecycle-enabled=true\n"
    if transfer:
        from point_transfer import receivers
        extra, targets = receivers(env)
        options += extra
    api = start_control(env, registry, db, space, endpoint, topic, tokens,
                        options + f"gewu.run-start.worker-enabled=true\ngewu.run-start.point-worker-grant={space}/pump-host/{sdk}\n",
                        {"workbench.token": bridge, "worker.token": worker.token,
                         "worker.origin": f"http://{HOST}:{worker.number}", "request.timeout-millis": 60000} | targets)
    snapshot = prepare_assets(env, api, space, tokens, topic, asset)

    # 仅为独立样例批准本轮实际来源与 R1 快照。沿用样例连接器描述，不授予任何外发权限。
    profile = json.loads((PLATFORM / "config-examples/graph-temperature-profile.json.example").read_bytes())
    for binding in profile["bindings"]:
        binding["spaceId"] = space
        config = json.loads(binding["configJson"])
        if "snapshot" in config:
            config["snapshot"] = snapshot["ref"]
        if "sourceInstanceId" in config:
            config["sourceInstanceId"] = snapshot["stream"]["ref"]["sourceInstanceId"]
        binding["configJson"] = json.dumps(config, separators=(",", ":"))
    grants = f"{space}/A/7"
    if transfer:
        grants += f",{space}/B/1"
        sink, = [item for item in profile["bindings"] if item["role"] == "SINK"]
        for version in ("V4", "V4-denied", "V5"):
            config = json.loads(sink["configJson"])
            config.update(ruleVersion=version, targets=config["targets"] + [dict(id="B", bindingRevision="1")])
            profile["bindings"].append(sink | dict(configJson=json.dumps(config)))
    write(Path(files["gewu.graph-workbench.profile-file"]), json.dumps(profile))
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    workbench, wb = registry.service("workbench", settings + f"""gewu.t02.proxy-enabled=true
gewu.t05.proxy-enabled=true
gewu.t05.package-service-mode=discovery
gewu.t05.package-service-id=package-service
gewu.graph-workbench.result-target-grants={grants}
gewu.run-preparation.enabled=true
""", files | {"gewu.t02.proxy-file": proxy.as_posix(), "gewu.run-preparation.control-token": bridge})
    if transfer:
        lifecycle.update(assets=tokens["assets"], workbench=workbench, wb=wb, registry=registry,
                         profile=Path(files["gewu.graph-workbench.profile-file"]))
    if observation is not None:
        observation.update(endpoint=endpoint, cluster=cluster, port=port())
    if diagnosis is not None:
        diagnosis.update(endpoint=endpoint, cluster=cluster, topic=topic, denied=tokens["denied"], other=tokens["other"])
    number = gateway(env, api, wb, (space, observation["port"]) if observation else None)
    return worker, dict(number=number, token=tokens["reviewer"], snapshot=snapshot)


def browser(data, output, stage, **params):
    script = "point-observation" if stage == "observation" else "point-admission"
    if stage in ("publish", "pause", "resume", "stop"):
        script = "point-lifecycle"
    if stage.startswith("transfer-"):
        script = "point-transfer"
    subprocess.run(["node", f"tests/acceptance/{script}.mjs"], cwd=UI, check=True, timeout=360,
                   text=True, input=json.dumps(data | params | dict(output=str(output), stage=stage)))
    return json.loads((output / (stage + ".json")).read_bytes())


def observe(env, cp, broker, data, graph, output, trial=False):
    number, password = port(), secret()
    config = write(env.root / "redis.conf", f'bind {HOST}\nport {number}\nsave ""\nappendonly no\nrequirepass {password}\n')
    env.start("redis", [env.tools.redis, config.name], number)
    target, token = start_target(env, lose_on_delivery=3)
    snapshot = data["snapshot"]
    write(env.root / "r1.json", json.dumps(snapshot, ensure_ascii=False, separators=(",", ":")))
    variables = {"COMMIT_KAFKA_PORT": broker["endpoint"].split(":")[1], "COMMIT_CLUSTER_ID": broker["cluster"],
                 "RECEIPT_PORT": str(target), "RECEIPT_TOKEN": token,
                 "PROJECTION_REDIS_PORT": str(number), "PROJECTION_REDIS_PASSWORD": password,
                 "OBSERVATION_PORT": str(broker["port"]), "OBSERVATION_REVIEWER": data["token"],
                 "OBSERVATION_SPACE": snapshot["ref"]["spaceId"], "OBSERVATION_GRAPH": graph,
                 "OBSERVATION_DIGEST": snapshot["ref"]["contentDigest"],
                 "OBSERVATION_SOURCE": snapshot["stream"]["ref"]["sourceInstanceId"]}
    cmd = env.java + ["@" + str(cp), "io.gewu.platform.worker.ingress.PointRecoveryProbe"]
    if trial:
        env.start("trial-seed", cmd + ["trial-seed", env.root], extra=variables, cwd=PLATFORM)

        def audit():
            env.start("audit", cmd + ["audit", env.root], extra=variables, cwd=PLATFORM)
            record = json.loads((env.root / "audit.json").read_bytes())
            store = env.root / "target"
            effects = (store / "applied.log").read_text().splitlines()
            puts = (store / "put-requests.log").read_text().splitlines()
            check(len(effects) == 2 and [line.split()[0] for line in puts] == effects, "unexpected PUTs")
            payloads = [json.loads((store / (effect + ".effect")).read_bytes()) for effect in effects]
            check([p["meanC"] for p in payloads] == [25, 30], "formal outputs")
            record["receiver"] = dict(puts=puts, effects=effects, payloads=payloads,
                                      files={p.name: digest(p.read_bytes()) for p in store.iterdir() if p.is_file()})
            return record

        readings = (PLATFORM / "build-verification/src/test/resources/group-temperature/v1/readings.jsonl")
        samples = readings.read_text().splitlines()[:4]
        comparison = {"before": audit()}
        for stage in ("whole", "associate"):
            browser(data, output, stage, graph=graph, samples=samples)
            comparison[stage] = audit()
            check(comparison[stage] == comparison["before"], "trial modified formal partition or target")
        write(output / "comparison.json", json.dumps(comparison, ensure_ascii=False, indent=2))
        return

    env.start("seed", cmd + ["seed", env.root], extra=variables, cwd=PLATFORM)
    worker = env.start("restart", cmd + ["restart", env.root], broker["port"], extra=variables, cwd=PLATFORM)
    seen = browser(data, output, "observation", root=str(env.root))
    check(worker.wait(timeout=40) == 0, "restart failed")
    evidence = json.loads((env.root / "projection.json").read_bytes())
    store = env.root / "target"
    effect = evidence["effectId"]
    lookups = (store / "lookup-requests.log").read_text().splitlines()
    check(lookups == [effect] * 3, "expected two browser lookups and one coordinator lookup")
    verify_effect(env, target, token, evidence, retry=False)
    check(all(seen["delivery"][k] == evidence[k] for k in ("effectId", "attemptId", "outputId", "payloadDigest",
                                                           "receiptId")), "browser observation differs from journal")
    evidence.update(lookupsBeforeAudit=lookups)
    write(output / "journal.json", json.dumps(evidence, ensure_ascii=False, indent=2))


def verify(env, output, late):
    if env.tools.case == "transfer":
        from point_transfer import verify_transfer
        return verify_transfer(env, output)
    if env.tools.case == "lifecycle":
        from point_lifecycle import verify_lifecycle
        return verify_lifecycle(env, output)
    broker = None if late else {}
    cp = None if late else compile_probe(env)
    worker, data = setup(env, broker)
    graph = browser(data, output, "create")["graph"]
    if env.tools.case == "trial":
        observe(env, cp, broker, data, graph, output, trial=True)
        return
    if late:
        # 迟到的回执对应真实已提交的绑定。使用另一套独占库验证正常返回，避免复用已绑定的 P103。
        browser(data, output, "late", graph=graph)
        return

    states = {}
    for mode, decision in (("full", "WAITING_CAPACITY"), ("denied", "SCOPE_DENIED"),
                           ("missing", "CAPABILITY_MISSING"), ("ready", "STARTABLE")):
        states[mode] = worker.change(mode, data["snapshot"]["ref"]["spaceId"])
        browser(data, output, decision, graph=graph)
    write(output / "workers.json", json.dumps(states, indent=2))
    browser(data, output, "repair", graph=graph)
    observe(env, cp, broker, data, graph, output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("mysql", "kafka", "redis", "nacos", "nginx", "minio", "output"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--case", choices=("all", "late", "normal", "trial", "lifecycle", "transfer"), default="all")
    args = parser.parse_args()
    args.graph_minio = args.minio
    args.output.mkdir(parents=True, exist_ok=False)
    parent = str(args.output.parent)
    extended = "\\\\?\\"
    if sys.platform == "win32" and not parent.startswith("\\\\"):
        parent = extended + parent
    for case in ((args.case,) if args.case in ("trial", "lifecycle", "transfer") else ("late", "normal")):
        if args.case not in ("all", case):
            continue
        output = args.output / case
        output.mkdir()
        with tempfile.TemporaryDirectory(prefix="workbench-", dir=parent) as root:
            env = Environment(Path(root.removeprefix(extended)), args)
            env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
            try:
                verify(env, output, case == "late")
                print("PASS", case, flush=True)
            finally:
                env.close()


if __name__ == "__main__":
    main()
