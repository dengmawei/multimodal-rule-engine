"""真实算子与资产代理验收。只在本轮独占工作区上架，不发布规则或授予目标写权限。"""
import json
import subprocess
import time
from fixture import PLATFORM, UnexpectedStatus, check, digest, properties, request, write
from storage import storage

UI = PLATFORM / "workbench-ui"


def materials():
    guides = json.loads((UI / "src/catalog/group-temperature-guide.json").read_bytes())
    for key, row in guides.items():
        if row["packageVersion"] != "1.0.0":
            continue
        path = PLATFORM / "operator-examples/group-temperature/target/packages" / (row["packageId"] + "-1.0.0.zip")
        data = path.read_bytes()
        check("sha256:" + digest(data) == key, "unexpected package digest")
        yield key, row, data


def configure(env, db, space, runtime):
    packages = list(materials())
    check(len(packages) == 4, "four packages required")
    # 安装策略在服务引导时读入。本轮可显式限定待安装归档，不合并其他测试的授权。
    trusted = getattr(env.tools, "trusted_archives", packages)
    write(env.root / "deny.txt", "".join(f"{space} {key}\n" for key, _, _ in trusted))
    lib = PLATFORM / "plugin-verifier/target/planning-runtime/lib"
    with runtime.open("a", encoding="utf-8") as output:
        for name in ("contract-json", "jackson-annotations", "jackson-core", "jackson-databind"):
            jar, = lib.glob(name + "-*.jar")
            output.write(f"runtime.{name}={jar.as_posix()}\n")
    scratch = env.root / "planning"
    scratch.mkdir()
    key, mean, _ = next(item for item in packages if item[1]["packageId"] == "set-mean")
    profile = {"profile": "point-preview", "ordering": ["ordered"], "time": ["point-event-time-ms-v1"],
               "publication": ["every-result"], "resourceClasses": ["standard"], "keyEncodings": ["group-key"],
               "exchange": {"FORWARD": ["ordered"]}, "bindings": [
                   {"spaceId": space, "packageDigest": key, "role": "OPERATOR",
                    "configJson": json.dumps(mean["example"])}]}
    files = {"gewu.graph-saves.runtime-file": properties(env.root / "graph.properties", {
        "connections.file": properties(env.root / "graph-db.properties", db["workbench"]).as_posix(),
        "service.actor": "proxy"}).as_posix(),
        "gewu.graph-workbench.profile-file": write(env.root / "profile.json", json.dumps(profile)).as_posix()}
    return storage(env), """gewu.graph-references.enabled=true
gewu.t08.enabled=true
gewu.package-planning.enabled=true
gewu.package-planning.rpc-enabled=true
""", """gewu.graph-saves.enabled=true
gewu.graph-planning.enabled=true
gewu.graph-workbench.enabled=true
gewu.graph-workbench.asset-service-id=control-service
""", files, {"gewu.package-planning.rpc-workspace": scratch.as_posix(),
              "gewu.package-planning.runtime-file": runtime.as_posix()}


def install(env, number, token, space):
    install_archives(number, token, space, materials())


def install_archives(number, token, space, archives):
    def call(path, body=None, status=200):
        binary = isinstance(body, bytes)
        headers = {"Authorization": "Bearer " + token,
                   "Content-Type": "application/octet-stream" if binary else "application/json"}
        method = "PUT" if binary else "GET" if body is None else "POST"
        raw = body if binary or body is None else json.dumps(body).encode()
        try:
            return json.loads(request(number, "/api/" + path, method, raw, headers, status))
        except UnexpectedStatus as error:
            print(path, json.loads(error.data).get("code"), flush=True)
            raise

    pins = {}
    for key, row, data in archives:
        name = row["packageId"]
        intent = {"identity": {"spaceId": space, "actorId": "editor", "action": "PACKAGE_UPLOAD",
                               "requestId": "upload-" + name}, "expectedDigest": key, "expectedSize": str(len(data))}
        op = call("t02/uploads", intent, 202)["operationId"]
        result = call(f"t02/spaces/{space}/operations/{op}/content", data)
        check(result["status"] == "SUCCEEDED", "upload failed")
        base = f"t05/spaces/{space}/installations"
        state = call(base, {"requestId": "install-" + name, "sourceOperationId": op, "packageDigest": key}, 202)
        deadline = time.monotonic() + 60
        while state["packageState"] in ("UPLOADED", "VALIDATING") and time.monotonic() < deadline:
            time.sleep(.4)
            state = call(base + "/" + state["operationId"])
        check(state["packageState"] == "AVAILABLE", name + " " + str(state.get("diagnostics")))
        # AVAILABLE 与验证资源释放分别提交。等待原尝试完成释放，再申请上架。
        while not call(base + "/" + state["operationId"] + "/resources")["resourcesReleased"]:
            check(time.monotonic() < deadline, "validation resources held")
            time.sleep(.4)
        # VersionDecision 规定的四种受管包仍须 LIST。其余正式包按本轮受信清单与安装代次校验。
        if name in {"point-input", "member-association", "set-mean", "result-output"} or row.get(
                "operatorType") in {"gewu.point.input", "gewu.member.association", "gewu.set.mean", "gewu.result.output"}:
            call(f"t08/spaces/{space}/catalog/{key}/versions/LIST",
                 {"requestId": "list-" + name, "expectedGeneration": state["catalogGeneration"], "reason": "verified"})
            print("listed", name, flush=True)
        pins[name] = dict(packageDigest=key, catalogGeneration=state["catalogGeneration"])
    return pins


def browser(env, number, token, snapshot):
    evidence = env.root / "facts.json"
    subprocess.run(["node", "tests/acceptance/graph-points.mjs"], cwd=UI, check=True, timeout=300,
                   text=True, input=json.dumps({"number": number, "snapshot": snapshot, "token": token,
                                                "facts": str(evidence), "output": str(env.tools.report.parent)}))
    return json.loads(evidence.read_bytes())
