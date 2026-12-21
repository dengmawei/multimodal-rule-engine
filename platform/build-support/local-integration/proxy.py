"""通过 Nginx 和工作台访问真实包服务，检查委托身份与原始材料回读。"""
from datetime import datetime, timedelta, timezone
import io
import json
import zipfile

from fixture import HOST, check, digest, port, properties, request, secret, stop, write
from registry import Registry


def identities(env, *, acquisition=False, admission=False):
    roles = {"writer": "UPLOAD,READ", "reader": "READ", "other": "READ", "proxy": "DELEGATE"}
    if acquisition:
        roles.update(writer="READ,ACQUISITION_READ,ACQUISITION_WRITE", reader="READ,ACQUISITION_READ",
                     control="RUN_CONTROL,DELEGATE", denied="READ,RUN_START",
                     assets="READ,ASSET_READ,ASSET_WRITE,ACQUISITION_READ", viewer="READ,ASSET_READ")
    if getattr(env.tools, "graph_minio", None):
        roles["editor"] = "READ,UPLOAD,MANAGE,GRAPH_WRITE,ASSET_READ"
    if admission:
        roles["reviewer"] = "READ,GRAPH_WRITE,ASSET_READ,ASSET_WRITE,ACQUISITION_READ,RUN_START,RUN_VIEW"
        if getattr(env.tools, "case", None) in ("trial", "commission"):
            roles["reviewer"] += ",DEBUG_RUN,SAMPLE_RESULT_READ"
        if getattr(env.tools, "case", None) == "commission":
            roles["reviewer"] += ",ACQUISITION_WRITE"
        roles["worker"] = "RUN_MATERIAL_READ"
    tokens = {role: secret() for role in roles}
    realm = {"mode": "ISOLATED_TEST", "accounts": ",".join(roles)}
    expiry = (datetime.now(timezone.utc) + timedelta(hours=1)).isoformat()
    for role, permissions in roles.items():
        tenant = "other" if role == "other" else "local"
        values = {"service": str(role in ("proxy", "control", "worker")).lower(), "tokenHash": digest(tokens[role].encode()),
                  "expiresAt": expiry, "grantCount": 1, "grant.0.tenant": tenant,
                  "grant.0.org": "lab", "grant.0.permissions": permissions}
        realm.update({f"account.{role}.{key}": value for key, value in values.items()})
    return properties(env.root / "identity.properties", realm), tokens


def nginx(env, backend):
    number = port()
    folder = env.root / "gateway"
    (folder / "logs").mkdir(parents=True)
    (folder / "temp").mkdir()
    config = write(folder / "nginx.conf", f"""
daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
    log_format audit '$request_method $status $upstream_status';
    access_log logs/proxy.log audit;
    server {{
        listen {HOST}:{number};
        location /api/ {{
            proxy_pass http://{HOST}:{backend};
            proxy_set_header X-Gewu-Service-Authorization "";
            proxy_next_upstream off;
        }}
        location / {{ return 404; }}
    }}
}}
""")
    command = [env.tools.nginx, "-p", folder.as_posix() + "/", "-c", config.name]
    env.start("nginx-test", command + ["-t"], cwd=folder)
    return env.start("nginx", command, number, cwd=folder), number


def proxy(env, connections):
    registry = Registry(env)
    identity, tokens = identities(env)
    database = properties(env.root / "connections.properties", connections)
    delegation = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    package, _ = registry.service("package", "gewu.t02.enabled=true\n", {
        "gewu.t02.connections-file": database.as_posix(), "gewu.t02.identity-file": identity.as_posix(),
        "gewu.t02.temp-directory": (env.root / "materials").as_posix()})
    workbench, backend = registry.service("workbench", "gewu.t02.proxy-enabled=true\n"
        "gewu.t05.package-service-mode=discovery\ngewu.t05.package-service-id=package-service\n",
        {"gewu.t02.proxy-file": delegation.as_posix()})
    worker, _ = registry.service("worker")
    control, _ = registry.service("control")
    gateway, number = nginx(env, backend)

    # 所有请求都走同一个代理，凭据不进入 URL 或访问日志。亦不向工作台提供固定包服务地址。
    def call(method, path, role, status, body=None):
        headers = {"Content-Type": "application/json"}
        if role:
            headers["Authorization"] = "Bearer " + tokens[role]
        if isinstance(body, bytes):
            headers["Content-Type"] = "application/octet-stream"
        elif body is not None:
            body = json.dumps(body).encode()
        return request(number, "/api/t02/" + path, method, body, headers, status)

    space = "space-" + digest(b"5:local3:lab")
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        archive.writestr("probe.txt", "isolated admission " + env.id)
    raw = buffer.getvalue()
    intent = {"identity": {"spaceId": space, "actorId": "writer", "action": "PACKAGE_UPLOAD",
                           "requestId": "upload-" + env.id},
              "expectedDigest": "sha256:" + digest(raw), "expectedSize": str(len(raw))}
    call("POST", "uploads", None, 401, intent)
    read_only = intent | {"identity": intent["identity"] | {"actorId": "reader"}}
    call("POST", "uploads", "reader", 403, read_only)
    ack = call("POST", "uploads", "writer", 202, intent)
    check(call("POST", "uploads", "writer", 202, intent) == ack, "idempotent admission")
    path = f"spaces/{space}/operations/" + json.loads(ack)["operationId"]
    completed = call("PUT", path + "/content", "writer", 200, raw)
    check(json.loads(completed)["status"] == "SUCCEEDED", "admission failed")
    check(call("GET", path + "/material", "reader", 200) == raw, "material mismatch")
    call("GET", path + "/material", "other", 403)

    # 先确认注册实例已下线，再检查读请求明确不可用。未知写结果不能自动换实例重放。
    stop(package)
    registry.registered("package-service", None)
    call("GET", path + "/material", "reader", 503)
    stop(gateway)
    log = (env.root / "gateway/logs/proxy.log").read_text().splitlines()
    expected = ["POST 401", "POST 403", "POST 202", "POST 202", "PUT 200", "GET 200", "GET 403", "GET 503"]
    check(log == [item + " " + item.split()[1] for item in expected], "proxy upstream audit mismatch")
    env.record("proxy", methodStatusUpstream=log, bytes=len(raw), sha256=digest(raw))
    for child in (workbench, worker, control):
        stop(child)
    for module in ("workbench", "worker", "control"):
        registry.registered(module + "-service", None)
    registry.clear()
    env.record("nacos", group=registry.group, anonymousRead=403, configsReadAndRemoved=len(registry.configs),
               servicesRegisteredAndWithdrawn=4)
