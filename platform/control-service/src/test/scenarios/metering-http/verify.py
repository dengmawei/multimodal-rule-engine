"""独占回环实例，经真实 HTTP 验证控制服务与包服务委托。只接受本机二进制路径。"""
import argparse
import copy
import http.client
import json
from pathlib import Path
import sys
import tempfile

HERE = Path(__file__).resolve().parent
PLATFORM = HERE.parents[4]
sys.path.insert(0, str(PLATFORM / "build-support/local-integration"))
from fixture import Environment, HOST, check, digest, port, properties, request, secret, stop, write
from acquisition import start_package
from proxy import identities, nginx
from storage import mysql

SPACE = "space-" + digest(b"5:local3:lab")
ROOT = f"/api/control/spaces/{SPACE}/assets"
BASE = ROOT + "/metering/ASSET/A"
GROUP = ROOT + "/metering/GROUP/lineA"
CAL = "/PRODUCTION_CALENDAR/line/"


class Loopback:
    """只在离线验证中使用固定回环地址。宿主仍以正式 OpenFeign 客户端调用包服务。"""
    def __init__(self, env):
        self.env = env
        self.children = {}

    def service(self, module, settings, local):
        name = module + "-service"
        folder = self.env.root / name
        folder.mkdir()
        number = port()
        boot = properties(folder / "bootstrap.properties", {
            "spring.profiles.active": "t02-isolated-test", "server.address": HOST,
            "server.port": number, **local})
        write(boot, boot.read_text(encoding="utf-8") + settings)
        jar = PLATFORM / name / "target" / f"{name}-0.1.0-SNAPSHOT.jar"
        child = self.env.start(name, [*self.env.java, "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                                     "-jar", jar, "--spring.config.additional-location=" + boot.as_uri()],
                               number, cwd=folder)
        self.children[module] = child, number
        return child, number

    def reload_package(self):
        # 隔离身份只在启动时加载。仅重启本轮包服务，控制端、用户令牌和数据保持原样。
        child, number = self.children["package"]
        stop(child)
        self.env.start("package-revoked", child.args, number, cwd=self.env.root / "package-service")


def fixture(name):
    path = PLATFORM / "contract-json/src/test/resources/metering-calendar/v1" / (name + ".json")
    value = json.loads(path.read_bytes())
    value["ref"]["spaceId"] = SPACE
    return value


def exercise(env):
    db, connect = mysql(env, acquisition=True)
    services = Loopback(env)
    identity, tokens = identities(env, acquisition=True)
    # 即使配置了资产写权，凭据过期或委托属于其他租户也须拒绝。另保留有效无权用户。
    realm = dict(line.split("=", 1) for line in identity.read_text(encoding="utf-8").splitlines())
    realm["account.reader.expiresAt"] = "2020-01-01T00:00:00Z"
    for account in ("reader", "other"):
        realm[f"account.{account}.grant.0.permissions"] = "READ,ASSET_READ,ASSET_WRITE"
    properties(identity, realm)
    packages, _, _ = start_package(env, services, db, SPACE, identity)
    runtime = properties(env.root / "control.properties", {
        "connections.file": properties(env.root / "run.properties", db["control"]).as_posix(),
        "service.actor": "control", "packages.token": tokens["control"], "workbench.token": secret(),
        "packages.origin": f"http://{HOST}:{packages}", "workbench.origin": f"http://{HOST}:{port()}",
        "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()})
    _, control = services.service("control", f"""gewu.run-start.enabled=true
gewu.assets.enabled=true
gewu.assets.space-id={SPACE}
""", {"gewu.run-start.runtime-file": runtime.as_posix(),
      "gewu.acquisition.database-file": properties(env.root / "asset.properties", db["asset"]).as_posix()})
    _, gateway = nginx(env, control)
    calls = []

    def api(path, body=None, role="assets", status=200, error=None, discard=False):
        headers = {"Content-Type": "application/json"}
        if role:
            headers["Authorization"] = "Bearer " + tokens[role]
        raw = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
        verb = "POST" if raw else "GET"
        calls.append(verb)
        if discard:
            # 请求只发一次。放弃响应正文，随后只能用原索引及原精确版本查证。
            client = http.client.HTTPConnection(HOST, gateway, timeout=15)
            try:
                client.request(verb, path, raw, headers)
                client.getresponse().close()
            finally:
                client.close()
            return None

        data = json.loads(request(gateway, path, verb, raw, headers, status))
        if error:
            check(data == {"code": error}, "wrong code or leaked detail " + error)
        return data

    def revision():
        return api(BASE)["directoryRevision"]

    def bind(path, version, **options):
        ref = None if version is None else dict(spaceId=SPACE, resourceId="line", publishedVersion=version,
                                                origin="ASSET_INHERITED")
        return api(path + "/default", dict(expectedRevision=revision(), calendar=ref), **options)

    def revoke_writer():
        realm["account.assets.grant.0.permissions"] = "READ"
        properties(identity, realm)
        services.reload_package()
        api(BASE, status=403, error="ACCESS_DENIED")

    for role, status in [(None, 401), ("reader", 401), ("denied", 403), ("other", 403)]:
        api(BASE, role=role, status=status, error="ACCESS_DENIED")
    api(BASE.replace(SPACE, "other"), status=403, error="ACCESS_DENIED")
    api(BASE + "/publish", {}, "viewer", 403, "ACCESS_DENIED")
    api(BASE + "/default", {}, "viewer", 403, "ACCESS_DENIED")
    api(BASE, status=404, error="RELATION_ENDPOINT_MISSING")
    print("PASS bearer expiry, tenant, write denial and target existence", flush=True)

    scope = fixture("scope")
    ids = [point["pointId"] for point in scope["points"]]
    specs = [dict(templatePointId="t" + p["pointId"], name=p["pointId"], pointCode=p["pointId"],
                  type="FLOAT64", unit=p["unit"]) for p in scope["points"]]
    api(ROOT + "/templates", dict(id="meter", expectedRevision="0", name="电表", points=specs))
    for asset in ("A", "B", "C"):
        api(ROOT + "/assets", dict(id=asset, expectedRevision="0", name="设备" + asset, templateId="meter",
            templateRevision="1", points=[dict(templatePointId="t" + p, businessPointId=p if asset == "A"
                                               else asset + p) for p in ids]))
    for group in ("lineA", "peer"):
        api(ROOT + "/groups", dict(id=group, expectedRevision="0", members=["A"]))

    if env.tools.serve:
        # 人工联验仅准备旧版和上级默认。凭据只写入当前临时目录，控制台不打印令牌。
        api(BASE + "/publish", dict(name="一线班表", resource=fixture("calendar-v3")))
        bind(GROUP, "3")
        check(api(BASE)["calendar"]["publishedVersion"] == "3", "seed inheritance")
        origin = f"http://{HOST}:{gateway}"
        session = write(env.root / "workbench.json", json.dumps({
            "origin": origin, "spaceId": SPACE, "tokens": {k: tokens[k] for k in ("assets", "viewer", "denied")}}))
        for sample in ("calendar-v4", "scope"):
            write(env.root / (sample + ".json"), json.dumps(fixture(sample), ensure_ascii=False))
        print("READY", origin, session, flush=True)
        if input("Enter to stop, or revoke to remove writer access: ").strip() == "revoke":
            revoke_writer()
            print("REVOKED", flush=True)
            input("Enter to stop: ")
        return

    empty = api(BASE)
    check(set(empty) == set("spaceId target directoryRevision canPublish canSetDefault calendar sourceLabel "
                            "localDefault resources".split()), "index shape")
    check(empty["spaceId"] == SPACE and empty["target"] == dict(kind="ASSET", id="A") and
          empty["canPublish"] and empty["canSetDefault"] and not empty["resources"] and
          empty["calendar"] is None and empty["sourceLabel"] is None and empty["localDefault"] is None, "empty")
    rev = revision()
    old, new = fixture("calendar-v3"), fixture("calendar-v4")
    publish = BASE + "/publish"
    original = dict(name="一线班表", resource=old)
    check(api(publish, original) == {"directoryRevision": str(int(rev) + 1)}, "revision after publish")
    check(api(publish, original) == {"directoryRevision": str(int(rev) + 1)}, "idempotency")
    changed = copy.deepcopy(old)
    changed["days"][0]["shifts"][0]["name"] = "改名"
    api(publish, original | {"resource": changed}, status=409, error="RESOURCE_VERSION_CONFLICT")
    api(publish, original | {"name": "覆盖"}, status=409, error="RESOURCE_VERSION_CONFLICT")
    changed["ref"]["spaceId"] = "other"
    api(publish, original | {"resource": changed}, status=403, error="ACCESS_DENIED")
    changed = copy.deepcopy(new)
    changed["days"][1]["shifts"][0]["endMillis"] = "1768741199999"
    api(publish, original | {"resource": changed}, status=400, error="CALENDAR_GAP")
    api(BASE + CAL + "4", status=404, error="CALENDAR_VERSION_MISSING")
    api(BASE + "/METERING_SCOPE/workshop/1", status=404, error="METERING_VERSION_MISSING")
    api(BASE + "/default", dict(expectedRevision=rev, calendar=None), status=409, error="ASSET_REVISION_CONFLICT")
    before = revision()
    bind(BASE, "4", status=404, error="CALENDAR_VERSION_MISSING")
    ref = dict(spaceId=SPACE, resourceId="line", publishedVersion="3", origin="ASSET_INHERITED")
    for forged in [ref | dict(sourceId="peer"), ref | dict(origin="RULE_SPECIFIED")]:
        api(BASE + "/default", dict(expectedRevision=before, calendar=forged), status=400, error="INVALID_REQUEST")
    api(BASE + "/default", dict(expectedRevision=before, calendar=ref | dict(spaceId="other")),
        status=403, error="ACCESS_DENIED")
    check(revision() == before and api(BASE)["localDefault"] is None, "failed default changed directory")
    bind(GROUP, "3")
    check(api(BASE)["sourceLabel"] == "lineA" and api(BASE)["localDefault"] is None, "inherit group")
    print("PASS v1 publication, idempotency, conflicts, missing exact versions and inheritance", flush=True)

    start = len(calls)
    api(publish, dict(name="调班", resource=new), discard=True)
    index = api(BASE)
    check(index["calendar"]["publishedVersion"] == "3" and any(
        r["ref"] == new["ref"] and r["name"] == "调班" for r in index["resources"]), "publish readback")
    check(api(BASE + CAL + "4") == new and api(BASE + CAL + "3") == old, "exact old and new")
    check(calls[start:] == ["POST", "GET", "GET", "GET"], "publish replay")
    start = len(calls)
    bind(BASE, "4", discard=True)
    current = api(BASE)
    check(current["sourceLabel"] == "设备A" and current["localDefault"] == new["ref"] and
          int(current["directoryRevision"]) == int(index["directoryRevision"]) + 1, "local readback")
    check(calls[start:] == ["GET", "POST", "GET"], "bind replay")
    start = len(calls)
    bind(BASE, None, discard=True)
    restored = api(BASE)
    check(restored["localDefault"] is None and restored["calendar"] == index["calendar"] and
          int(restored["directoryRevision"]) == int(current["directoryRevision"]) + 1, "remove readback")
    check(calls[start:] == ["GET", "POST", "GET"], "remove replay")
    peer = GROUP.replace("lineA", "peer")
    bind(peer, "4")
    api(BASE, status=409, error="CALENDAR_SOURCE_AMBIGUOUS")
    api(peer + "/default", dict(expectedRevision=api(peer)["directoryRevision"], calendar=None))
    print("PASS discarded write responses, GET-only verification, 13/11 shifts, restore, ambiguity", flush=True)

    invalid = copy.deepcopy(scope)
    invalid["points"][0]["objects"].append("foreign")
    api(publish, dict(name="范围", resource=invalid), status=400, error="UNKNOWN_COVERAGE_OBJECT")
    invalid = copy.deepcopy(scope)
    invalid["points"][0]["pointId"] = "foreign"
    api(publish, dict(name="范围", resource=invalid), status=400, error="UNKNOWN_METER")
    invalid = copy.deepcopy(scope)
    invalid["points"][0]["includes"].append("M01")
    api(publish, dict(name="范围", resource=invalid), status=400, error="METER_INCLUSION_CYCLE")
    api(publish, dict(name="范围", resource=scope))
    check(api(BASE + "/METERING_SCOPE/workshop/1", role="viewer") == scope, "scope exact body")
    # 仅在本轮隔离资产库插入不同持有者和其它空间的同名引用，页面没有建立持有者的入口。
    with connect() as connection, connection.cursor() as cursor:
        cursor.executemany("""INSERT INTO asset_resource_hold
            (space_id, graph_id, graph_revision, node_id, location_kind, location_id, owner_id,
             resource_kind, resource_id, resource_version, released)
            VALUES (%s, %s, '8', 'shift', 'ASSET', 'A', %s, 'PRODUCTION_CALENDAR', 'line', '3', %s)""",
            [(SPACE, "energy", "owner1", False), (SPACE, "energy", "owner2", False),
             (SPACE, "retired", "owner3", True), ("other", "foreign", "owner4", False)])
        cursor.execute("SELECT COUNT(*) FROM asset_resource_version WHERE space_id=%s", (SPACE,))
        check(cursor.fetchone()[0] == 3, "unexpected version count")
    visible = api(BASE)
    viewer = api(BASE, role="viewer")
    api(BASE + CAL + "3", role="other", status=403, error="ACCESS_DENIED")
    api(BASE, role="denied", status=403, error="ACCESS_DENIED")
    check(len(visible["resources"]) == len(viewer["resources"]) == 3, "index incomplete")
    check(not viewer["canPublish"] and not viewer["canSetDefault"] and
          all(not r["affected"] for r in viewer["resources"]), "viewer impact leaked")
    for row in visible["resources"]:
        expected = [dict(graphId="energy", graphRevision="8", nodeId="shift")] if row["ref"] == old["ref"] else []
        check(row["affected"] == expected and row["status"] == "EXPIRED", "affected or status")
    print("PASS metering ownership, inclusion, 3 versions, deduplicated and restricted impacts", flush=True)
    revoke_writer()
    api(BASE + CAL + "3", status=403, error="ACCESS_DENIED")
    api(BASE + "/default", dict(expectedRevision=visible["directoryRevision"], calendar=ref),
        status=403, error="ACCESS_DENIED")
    api(publish, original, status=403, error="ACCESS_DENIED")
    check(api(BASE, role="viewer") == viewer, "directory changed on revocation")
    print("PASS same bearer after asset grant revocation on all four routes", flush=True)
    # 与真实代理访问日志逐条核对，只记录方法与上下游状态，不能重复发送写入。
    audit = (env.root / "gateway/logs/proxy.log").read_text(encoding="utf-8").splitlines()
    check([line.split()[0] for line in audit] == calls, "unexpected proxy request sequence")
    check(all(len(line.split()) == 3 and line.split()[1] == line.split()[2] for line in audit),
          "gateway did not preserve upstream status")
    print("PASS metering HTTP", "GET", calls.count("GET"), "POST", calls.count("POST"), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serve", action="store_true", help="临时提供独占页面联验环境，回车停止")
    for option in ("mysql", "nginx"):
        parser.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    args.nginx = args.nginx.resolve(strict=True)
    args.graph_minio = None
    with tempfile.TemporaryDirectory(prefix="metering-http-") as root:
        lab = Environment(Path(root), args)
        try:
            exercise(lab)
        finally:
            lab.close()
