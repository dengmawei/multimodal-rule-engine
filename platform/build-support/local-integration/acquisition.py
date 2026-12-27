"""独占实例验收采集目录。启动前先构建服务 JAR、工作台 dist，并按本机联调说明隔离入站访问。"""
import argparse
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile

from confluent_kafka import Producer
from confluent_kafka.admin import AdminClient, NewTopic

from fixture import Environment, HOST, PLATFORM, check, digest, port, properties, request, secret, write
from messaging import start_broker, topic_instance
from proxy import identities
from registry import Registry
from storage import mysql


def gateway(env, control, workbench, observation=None, preview=None):
    number = preview[0] if preview else port()
    plugin = preview[1] if preview else number
    resources = ""
    if preview:
        # 随包页面仅能向独立来源取资源，不转发管理身份，也不向插件开放业务 API。
        resources = f"""
    server {{
        listen {HOST}:{plugin};
        server_name localhost;
        location / {{ return 404; }}
        location /plugin/t06/ {{
            proxy_pass http://{HOST}:{preview[2]};
            proxy_set_header Host $http_host;
            proxy_set_header Authorization "";
            proxy_set_header X-Gewu-Service-Authorization "";
            proxy_set_header Cookie "";
            proxy_hide_header Set-Cookie;
        }}
    }}"""
    folder = env.root / "gateway"
    (folder / "logs").mkdir(parents=True)
    (folder / "temp").mkdir()
    dist = PLATFORM / "workbench-ui/dist"
    check((dist / "index.html").is_file(), "build workbench-ui first")
    observe = ""
    if observation:
        space, upstream = observation
        observe = f"location /api/control/spaces/{space}/runs {{ proxy_pass http://{HOST}:{int(upstream)}; }}"
    audit = "access_log off;"
    if getattr(env.tools, "audit_proxy", False):
        # 仅记路径和上下游状态，排除查询串、凭据和正文。
        audit = """log_format review '$msec $request_method $uri $status $upstream_status';
    access_log logs/routes.log review;"""
    config = write(folder / "nginx.conf", f"""
daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
    types {{ text/html html; text/css css; application/javascript js; }}
    {audit}
    {resources}
    server {{
        listen {HOST}:{number};
        root "{dist.as_posix()}";
        proxy_set_header X-Gewu-Service-Authorization "";
        proxy_next_upstream off;
        {observe}
        location /api/control/ {{ proxy_pass http://{HOST}:{control}; }}
        location /api/t05/ {{ proxy_pass http://{HOST}:{workbench}; }}
        location /api/workbench/ {{ proxy_read_timeout 120s; proxy_pass http://{HOST}:{workbench}; }}
        location = /workbench-runtime.json {{
            default_type application/json;
            return 200 '{{"pluginOrigin":"http://localhost:{plugin}"}}';
        }}
    }}
}}
""")
    cmd = [env.tools.nginx, "-p", folder.as_posix() + "/", "-c", config.name]
    env.start("nginx-test", cmd + ["-t"], cwd=folder)
    env.start("nginx", cmd, number, cwd=folder)
    return number


def start_package(env, registry, db, space, identity, preview=None):

    def jar(name):
        return (PLATFORM / name / "target" / f"{name}-0.1.0-SNAPSHOT.jar").as_posix()

    (env.root / "workspace").mkdir()
    runtime = properties(env.root / "install.properties", {
        "workspace.directory": (env.root / "workspace").as_posix(), "host.id": "lab",
        "workspace.id": "local", "service.actor": "validation",
        "trust.file": write(env.root / "deny.txt", "").as_posix(),
        "runtime.java": Path(shutil.which("java")).as_posix(), "runtime.verifier": jar("plugin-verifier"),
        "runtime.contracts": jar("contracts"), "runtime.sdk": jar("operator-sdk")})
    # 普通采集联验只使用身份委托和空目录。画布联验另建独占桶，校验原包后才写入信任清单。
    package_settings, graph_settings, graph_files, package_files = "", "", {}, {}
    storage = {
        "s3.endpoint": f"http://{HOST}:{port()}", "s3.access-key": secret(), "s3.secret-key": secret(),
        "s3.bucket": "unused", "s3.prefix": "unused/"}
    if env.tools.graph_minio:
        from graph_points import configure
        storage, package_settings, graph_settings, graph_files, package_files = configure(env, db, space, runtime)
    if getattr(env.tools, "run_materials", False):
        # 固定 Worker 从独立受保护目录读取已持有的原包。普通编辑和试算不启用运行取材。
        scratch = env.root / "runtime-materials"
        scratch.mkdir()
        package_settings += "gewu.run-materials.enabled=true\n"
        package_files["gewu.run-materials.workspace"] = scratch.as_posix()
    if preview:
        origins = {"management.origin": f"http://{HOST}:{preview[0]}", "plugin.origin": f"http://localhost:{preview[1]}"}
        key = env.root / "resource.key"
        key.write_bytes(secrets.token_bytes(32))
        folder = env.root / "resources"
        folder.mkdir()
        package_settings += "gewu.t06.enabled=true\n"
        package_files["gewu.t06.runtime-file"] = properties(env.root / "preview.properties", origins | {
            "resource.key-file": key.as_posix(), "resource.temp-directory": folder.as_posix()}).as_posix()
        graph_settings += "gewu.t06.workbench-enabled=true\n"
        graph_files["gewu.t06.workbench-file"] = properties(env.root / "sessions.properties", origins | {
            "connections.file": (env.root / "graph-db.properties").as_posix(), "service.actor": "proxy"}).as_posix()
    package = properties(env.root / "package.properties", db["package"] | storage)
    _, package_port = registry.service("package", "gewu.t02.enabled=true\ngewu.t05.enabled=true\ngewu.run-references.enabled=true\n" + package_settings, {
        "gewu.t02.connections-file": package.as_posix(), "gewu.t02.identity-file": identity.as_posix(),
        "gewu.t02.temp-directory": (env.root / "materials").as_posix(), "gewu.t05.runtime-file": runtime.as_posix()} | package_files)
    return package_port, graph_settings, graph_files


def services(env, db, space, endpoint, topic):
    registry = Registry(env)
    identity, tokens = identities(env, acquisition=True)
    package_port, graph_settings, graph_files = start_package(env, registry, db, space, identity)
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    _, workbench = registry.service("workbench", "gewu.t02.proxy-enabled=true\ngewu.t05.proxy-enabled=true\n"
        "gewu.t05.package-service-mode=discovery\ngewu.t05.package-service-id=package-service\n" + graph_settings,
        {"gewu.t02.proxy-file": proxy.as_posix()} | graph_files)
    if env.tools.graph_minio:
        from graph_points import install
        install(env, package_port, tokens["editor"], space)

    api = start_control(env, registry, db, space, endpoint, topic, tokens)
    return gateway(env, api, workbench), tokens


def start_control(env, registry, db, space, endpoint, topic, tokens, extra_settings="", runtime=None, *, launcher=None):
    control = properties(env.root / "control.properties", {
        "connections.file": properties(env.root / "run.properties", db["control"]).as_posix(),
        "service.actor": "control", "packages.token": tokens["control"], "workbench.token": secret(),
        "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()} | (runtime or {}))
    _, api = registry.service("control", f"""gewu.run-start.enabled=true
gewu.run-start.packages-service-id=package-service
gewu.run-start.workbench-service-id=workbench-service
gewu.acquisition.enabled=true
gewu.kafka-source.bootstrap-servers={endpoint}
gewu.kafka-source.topic={topic}
gewu.kafka-source.space-id={space}
""" + extra_settings, {"gewu.run-start.runtime-file": control.as_posix(),
      "gewu.acquisition.database-file": properties(env.root / "asset.properties", db["asset"]).as_posix(),
      "gewu.kafka-source.credentials-file": properties(env.root / "broker-client.properties",
                                                       {"security.protocol": "PLAINTEXT"}).as_posix()}, launcher=launcher)
    return api


def exercise(env):
    db, asset = mysql(env, acquisition=True)
    endpoint, cluster = start_broker(env)
    topic = "temperature-" + env.id
    settings = {"bootstrap.servers": endpoint}
    admin = AdminClient(settings)
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    topic_id = topic_instance(env, topic)
    check(admin.list_topics(timeout=15).cluster_id == cluster, "cluster mismatch")

    samples = PLATFORM / "build-verification/src/test/resources"
    records = (samples / "group-temperature/v1/readings.jsonl").read_text(encoding="utf-8").splitlines()[:2]
    records += [records[0], records[1].replace('"nde":42', '"nde":"42"')]
    positions = []
    writer = Producer(settings)
    for raw in records:
        writer.produce(topic, raw.encode(), partition=1,
                       on_delivery=lambda e, m: positions.append(None if e else (m.partition(), m.offset())))
    check(writer.flush(15) == 0 and positions == [(1, i) for i in range(4)], "Kafka receipts")

    del writer, admin
    space = "space-" + digest(b"5:local3:lab")
    number, tokens = services(env, db, space, endpoint, topic)

    def call(path, body=None, role="writer", status=200, scope=space):
        headers = {"Content-Type": "application/json"}
        if role:
            headers["Authorization"] = "Bearer " + tokens[role]
        data = request(number, f"/api/control/spaces/{scope}/acquisition/" + path,
                       "POST" if body is not None else "GET",
                       json.dumps(body).encode() if body is not None else None, headers, status)
        return json.loads(data)

    def counts():
        with asset() as session, session.cursor() as cursor:
            result = []
            for table in ("asset_stream_revision", "acquisition_device", "acquisition_point"):
                cursor.execute(f"SELECT COUNT(*) FROM {table}")
                result.append(cursor.fetchone()[0])
            return result

    call("topics", role=None, status=401)
    for role in ("other", "denied"):
        call("topics", role=role, status=403)
    call("topics", scope="another", status=403)
    call("source?topic=forbidden", status=403)
    check(call("topics") == {"topics": [topic]}, "topic visibility")
    source = call("source?topic=" + topic)
    check(source == {"topic": topic, "clusterId": cluster, "topicId": topic_id,
                     "partitions": [0, 1], "sourceInstanceId": f"kafka.{cluster}.{topic_id}"}, "origin")
    stream = json.loads((samples / "point-contracts/v1/stream.json").read_bytes())
    stream["ref"].update(spaceId=space, sourceInstanceId=source["sourceInstanceId"])
    base = {"topic": topic, "stream": stream}
    preview = base | {"partition": 1, "position": "0", "limit": 4}
    rows = call("preview", preview, role="reader")["samples"]
    check(len(rows) == 4, "sample size")
    for i, row in enumerate(rows):
        raw = json.loads(records[i])
        check(row["partition"] == 1 and row["position"] == str(i) and row["rawJson"] == records[i], "position")
        if i == 3:
            check(row["pointer"] == "/properties/nde" and not row["readings"], "invalid nde")
            continue
        check(len(row["readings"]) == 2, "point count")
        for field, reading in zip(stream["fields"], row["readings"]):
            check(reading == {"source": {"stream": stream["ref"], "partition": 1, "position": str(i)},
                "deviceId": raw["deviceId"], "timestampMillis": str(raw["timestamp"]), "field": field,
                "value": {"kind": "float64", "data": {"value": str(float(raw["properties"][field["pointCode"]]))}}},
                "parsed point mismatch")

    def device(i):
        return {"deviceId": f"D{i}", "points": [
            {"fieldPath": "properties." + code, "acquisitionPointId": f"cp{i}" + code}
            for code in ("de", "nde")]}

    batch = base | {"devices": [device(1), device(2)]}
    old = stream | {"ref": stream["ref"] | {"sourceInstanceId": f"kafka.{cluster}.old"}}
    for action, body in (("preview", preview), ("registrations", batch)):
        check(call(action, body | {"stream": old}, status=409)["code"] == "SOURCE_INSTANCE_CHANGED", "stale source")
    call("registrations", batch, role="reader", status=403)
    check(counts() == [0, 0, 0], "unexpected write")
    path = "catalog?streamId=pump-temperature&streamRevision=1&parserRevision=3"
    call(path, status=404)
    for _ in range(2):
        check(call("registrations", batch)["devices"] == batch["devices"], "registration")
        check(counts() == [1, 2, 4], "idempotency")

    exported = call(path, role="reader")
    expected = [point | {"deviceId": dev["deviceId"]} for dev in batch["devices"] for point in dev["points"]]
    check(exported == {"stream": stream, "points": expected, "nextAfter": None}, "directory export")
    first = call(path + "&limit=1")
    second = call(path + "&limit=1&after=D1")
    check(first["nextAfter"] == "D1" and second["nextAfter"] is None
          and first["points"] + second["points"] == expected, "device paging")

    conflict = base | {"devices": [device(3), device(4)]}
    conflict["devices"][1]["points"][1]["acquisitionPointId"] = "cp1de"
    rejected = call("registrations", conflict, status=409)
    check(rejected["code"] == "ACQUISITION_POINT_CONFLICT", "point conflict")
    changed = stream | {"fields": [stream["fields"][0] | {"unit": "K"}, stream["fields"][1]]}
    check(call("registrations", batch | {"stream": changed}, status=409)["code"] == "STREAM_REVISION_CONFLICT",
          "frozen stream")
    check(counts() == [1, 2, 4] and call(path) == exported, "partial registration")

    if env.tools.browser:
        subprocess.run(["node", "tests/acceptance/acquisition.mjs"], cwd=PLATFORM / "workbench-ui",
                       input=json.dumps({"number": number, "space": space, "token": tokens["writer"],
                                         "reader": tokens["reader"], "denied": tokens["denied"]}),
                       text=True, check=True, timeout=90)
        check(counts() == [1, 2, 4] and call(path) == exported, "browser replay")
    if env.tools.assets:
        from asset_bindings import verify_assets
        call("registrations", base | {"devices": [device(3)]})
        return verify_assets(env, number, tokens, asset, stream)
    return {"source": source, "samples": rows, "catalog": exported, "conflict": rejected,
            "countsAfterRollback": counts(), "mysql": env.facts["mysql"]["version"], "browser": env.tools.browser}


def main():
    parser = argparse.ArgumentParser()
    for name in ("mysql", "kafka", "nacos", "nginx", "report"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--browser", action="store_true")
    parser.add_argument("--assets", action="store_true")
    parser.add_argument("--graph-minio", type=Path, help="独占 MinIO 可执行文件，启用均温画布代理联验")
    args = parser.parse_args()
    if args.graph_minio:
        args.assets = True
        args.minio = args.graph_minio
    check(not args.report.exists(), "use a new report path")
    # 对象键含有空间、操作和上传编号。Windows 回收临时卷时需要长路径，服务本身仍用普通路径。
    parent = None
    extended = "\\\\?\\"
    if args.graph_minio:
        parent = str(args.report.resolve().parent)
        if sys.platform == "win32" and not parent.startswith("\\\\"):
            parent = extended + parent
    with tempfile.TemporaryDirectory(prefix="acquisition-", dir=parent) as root:
        env = Environment(Path(root.removeprefix(extended)), args)
        env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
        try:
            evidence = exercise(env)
        except Exception:
            # 诊断只打印本次服务的异常类型，避免泄漏引导配置和临时令牌。
            for log in env.root.glob("*.log"):
                if log.stem in {"mysql", "initialize"}:
                    continue
                for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.startswith("Caused by:"):
                        name, _, reason = line[11:].partition(": ")
                        print(log.name, name, reason if reason.replace("_", "").isalpha() else "")
            raise
        finally:
            env.close()
    with args.report.open("x", encoding="utf-8") as output:
        json.dump(evidence, output, ensure_ascii=False, indent=2)
        output.write("\n")


if __name__ == "__main__":
    main()
