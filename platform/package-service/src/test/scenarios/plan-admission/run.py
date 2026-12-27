"""仅允许本轮回环实例。运行前按 README 构建 Java 17 制品及测试依赖。"""
import argparse
from collections import Counter
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

from minio import Minio
from minio.commonconfig import ENABLED
from minio.credentials import StaticProvider
from minio.error import MinioAdminException
from minio.minioadmin import MinioAdmin
from minio.versioningconfig import VersioningConfig
import pymysql

HERE = Path(__file__).resolve().parent
PLATFORM = HERE.parents[4]
sys.path.insert(0, str(PLATFORM / "control-service/src/test/scenarios/metering-http"))
from verify import BASE, ROOT, SPACE, Loopback, fixture
from fixture import Environment, HOST, check, digest, port, properties, request, secret, write
from proxy import identities
from storage import mysql

DELTA = PLATFORM / "operator-examples/measurement-change"
SAMPLES = PLATFORM / "execution-plan/src/test/resources/operator-admission/v1"


def objects(env):
    endpoint = f"{HOST}:{port()}"
    owner, password = "owner" + env.id, secret()
    env.start("minio", [env.tools.minio, "server", "--address", endpoint, env.root / "objects"],
              int(endpoint.split(":")[1]), {"MINIO_ROOT_USER": owner, "MINIO_ROOT_PASSWORD": password,
                                            "MINIO_BROWSER": "off"})
    root = Minio(endpoint, owner, password, secure=False)
    admin = MinioAdmin(endpoint=endpoint, credentials=StaticProvider(owner, password), secure=False)
    deadline = time.monotonic() + 30
    while True:
        try:
            admin.user_list()
            break
        except MinioAdminException as e:
            if "Status: 503," not in str(e) or time.monotonic() >= deadline:
                raise
            time.sleep(.5)
    bucket, prefix = "plan-" + env.id, "originals/"
    root.make_bucket(bucket)
    root.set_bucket_versioning(bucket, VersioningConfig(ENABLED))
    check(root.get_bucket_versioning(bucket).status == ENABLED, "versioning required")
    user, key = "package" + env.id, secret()
    arn = "arn:aws:s3:::" + bucket
    admin.user_add(user, key)
    admin.policy_add(user, policy={"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Action": ["s3:GetBucketLocation", "s3:GetBucketVersioning"], "Resource": [arn]},
        {"Effect": "Allow", "Action": ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject"],
         "Resource": [arn + "/" + prefix + "*"]}]})
    admin.policy_set(user, user=user)
    return root, {"s3.endpoint": "http://" + endpoint, "s3.bucket": bucket, "s3.prefix": prefix,
                  "s3.access-key": user, "s3.secret-key": key}


def archive(files):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as bundle:
        for name, body in files.items():
            bundle.writestr(zipfile.ZipInfo(name), body)
    return output.getvalue()


def materials(env, cp):
    legacy = (PLATFORM / "plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip").read_bytes()
    delta = (DELTA / "verify/gewu-meter-delta-1.0.0.zip").read_bytes()
    check(digest(legacy) == "369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478", "legacy ZIP")
    check(digest(delta) == "1f242461c7d93dbdbbdbcf945e6ab5ba99fa2250315f901aaa70f85b7ab06f27", "delta ZIP")
    check(delta == (DELTA / "target/packages/gewu-meter-delta-1.0.0.zip").read_bytes(), "delta rebuild")
    subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-cp", cp, "-d", env.root,
                    HERE / "ScenarioPlanner.java", HERE / "AdmissionProbe.java"], cwd=env.root,
                   env=env.env, check=True, creationflags=subprocess.CREATE_NO_WINDOW)
    entry = "scenario.ScenarioPlanner"
    manifest = dict(packageFormatVersion="1.1-candidate", packageId="admission-ports", packageVersion="1.0.0",
                    operatorType="scenario.ports", definition="definition.json", configSchema="schemas/config.schema.json",
                    compatibility=dict(backendSdkMajor=1, frontendBridgeMajor=1, javaRelease=17,
                                       contractProfile="wp01-candidate-1"),
                    providedCapabilities=["PORT_DISCOVERY_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME",
                                          "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW"],
                    requiredCapabilities=["KEYED_STATE_V1"],
                    backend=dict(mode="java-plugin", entryJar="backend/operator.jar", plannerClass=entry,
                                 factoryClass=entry),
                    frontend=dict(mode="iframe", entry="frontend/index.html", previewContextProfile="PACKAGE_PREVIEW_V1",
                                  requestedCapabilities=[]))
    helper = "io/gewu/examples/change/Measurements.class"
    with zipfile.ZipFile(io.BytesIO(delta)) as outer, zipfile.ZipFile(io.BytesIO(outer.read("backend/operator.jar"))) as jar:
        plugin = archive({"scenario/ScenarioPlanner.class": (env.root / "scenario/ScenarioPlanner.class").read_bytes(),
                          helper: jar.read(helper)})
    ports = archive({"manifest.json": json.dumps(manifest), "definition.json": '{"operatorType":"scenario.ports"}',
                     "schemas/config.schema.json": '{"$schema":"https://json-schema.org/draft/2020-12/schema",'
                                                   '"type":"object","required":["mode"],"properties":{"mode":'
                                                   '{"enum":["legacy","counter","shift","join"]}}}',
                     "frontend/index.html": "<!doctype html><title>Test ports</title>", "backend/operator.jar": plugin})
    return {"legacy": legacy, "delta": delta, "ports": ports}


def services(env, db, store, archives):
    loopback = Loopback(env)
    identity, tokens = identities(env, acquisition=True)
    workspace, scratch = env.root / "workspace", env.root / "planning"
    workspace.mkdir()
    scratch.mkdir()
    # 只在本轮临时白名单加入一个从未上传的固定测试摘要，区分信任拒绝与目录缺失。
    trusted = [*archives.values(), b"trusted-but-uninstalled"]
    trust = write(env.root / "trust.txt", "".join(f"{SPACE} sha256:{digest(b)}\n" for b in trusted))
    settings = {"workspace.directory": workspace.as_posix(), "host.id": "lab", "workspace.id": env.id,
                "service.actor": "validation", "trust.file": trust.as_posix(),
                "runtime.java": Path(shutil.which("java")).as_posix()}
    for name in ("plugin-verifier", "contracts", "operator-sdk"):
        key = {"plugin-verifier": "verifier", "operator-sdk": "sdk"}.get(name, name)
        settings["runtime." + key] = (PLATFORM / name / "target" / (name + "-0.1.0-SNAPSHOT.jar")).as_posix()
    for name in ("contract-json", "jackson-annotations", "jackson-core", "jackson-databind"):
        jar, = (PLATFORM / "plugin-verifier/target/planning-runtime/lib").glob(name + "-*.jar")
        settings["runtime." + name] = jar.as_posix()
    runtime = properties(env.root / "runtime.properties", settings).as_posix()
    _, packages = loopback.service("package", "", {
        "gewu.t02.enabled": "true", "gewu.t05.enabled": "true", "gewu.run-references.enabled": "true",
        "gewu.t02.connections-file": properties(env.root / "package.properties", db["package"] | store).as_posix(),
        "gewu.t02.identity-file": identity.as_posix(), "gewu.t02.temp-directory": (env.root / "upload").as_posix(),
        "gewu.t05.runtime-file": runtime, "gewu.package-planning.enabled": "true",
        "gewu.package-planning.rpc-enabled": "true", "gewu.package-planning.rpc-workspace": scratch.as_posix(),
        "gewu.package-planning.runtime-file": runtime})
    control_runtime = properties(env.root / "control.properties", {
        "connections.file": properties(env.root / "run.properties", db["control"]).as_posix(),
        "service.actor": "control", "packages.token": tokens["control"], "workbench.token": secret(),
        "packages.origin": f"http://{HOST}:{packages}", "workbench.origin": f"http://{HOST}:{port()}",
        "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()})
    _, control = loopback.service("control", "", {
        "gewu.run-start.enabled": "true", "gewu.assets.enabled": "true", "gewu.assets.space-id": SPACE,
        "gewu.run-start.runtime-file": control_runtime.as_posix(),
        "gewu.acquisition.database-file": properties(env.root / "assets.properties", db["asset"]).as_posix()})
    return packages, control, tokens


def api(number, token, path, body=None, expected=200):
    binary = isinstance(body, bytes)
    headers = {"Authorization": "Bearer " + token,
               "Content-Type": "application/octet-stream" if binary else "application/json"}
    method = "PUT" if binary else "GET" if body is None else "POST"
    raw = body if binary or body is None else json.dumps(body).encode()
    return json.loads(request(number, path, method, raw, headers, expected))


def publish(env, control, tokens):
    def post(path, body):
        return api(control, tokens["assets"], path, body)

    scope = fixture("scope")
    points = [dict(templatePointId="t" + p["pointId"], name=p["pointId"], pointCode=p["pointId"],
                   type="FLOAT64", unit=p["unit"]) for p in scope["points"]]
    post(ROOT + "/templates", dict(id="meter", expectedRevision="0", name="电表", points=points))
    for asset in ("A", "B", "C"):
        post(ROOT + "/assets", dict(id=asset, expectedRevision="0", name="设备" + asset, templateId="meter",
             templateRevision="1", points=[dict(templatePointId=p["templatePointId"],
             businessPointId=("" if asset == "A" else asset) + p["pointCode"]) for p in points]))
    for name in ("scope", "calendar-v3", "calendar-v4"):
        post(BASE + "/publish", dict(name=name, resource=fixture(name)))
    for name in ("scope", "calendar-v3", "calendar-v4"):
        ref = fixture(name)["ref"]
        path = BASE + "/" + "/".join(ref[k] for k in ("kind", "resourceId", "version"))
        received = request(control, path, headers={"Authorization": "Bearer " + tokens["editor"]})
        check(json.loads(received) == fixture(name), "exact readback " + name)
        (env.root / (name + ".json")).write_bytes(received)
        check(api(control, tokens["denied"], path, expected=403) == {"code": "ACCESS_DENIED"}, "asset denial")
    print("PASS asset HTTP scope v1, calendar v3 after v4, read denial", flush=True)


def install(number, token, name, data):
    key = "sha256:" + digest(data)
    intent = {"identity": {"spaceId": SPACE, "actorId": "editor", "action": "PACKAGE_UPLOAD",
                           "requestId": "upload-" + name}, "expectedDigest": key, "expectedSize": str(len(data))}
    op = api(number, token, "/api/t02/uploads", intent, 202)["operationId"]
    upload = api(number, token, f"/api/t02/spaces/{SPACE}/operations/{op}/content", data)
    check(upload["status"] == "SUCCEEDED", "upload rejected")
    base = f"/api/t05/spaces/{SPACE}/installations"
    state = api(number, token, base, {"requestId": "install-" + name, "sourceOperationId": op,
                                     "packageDigest": key}, 202)
    path = base + "/" + state["operationId"]
    deadline = time.monotonic() + 80
    while state["packageState"] in ("UPLOADED", "VALIDATING"):
        check(time.monotonic() < deadline, "validation timeout")
        time.sleep(.4)
        state = api(number, token, path)
    check(state["packageState"] == "AVAILABLE", name + " " + str(state.get("diagnostics")))
    while not api(number, token, path + "/resources")["resourcesReleased"]:
        check(time.monotonic() < deadline, "validation still held")
        time.sleep(.4)
    print("PASS installed", name, key, "generation", state["catalogGeneration"], flush=True)
    return key, state["catalogGeneration"]


def run(env):
    cp = os.pathsep.join(str(path) for path in [
        env.root, PLATFORM / "plugin-verifier/target/planning-runtime/lib/*",
        PLATFORM / "execution-plan/target/classes", DELTA / "target/classes"])
    archives = materials(env, cp)
    db, _ = mysql(env, acquisition=True)
    root, store = objects(env)
    packages, control, tokens = services(env, db, store, archives)
    publish(env, control, tokens)
    params = [str(packages), SPACE, str(SAMPLES)]
    for name, data in archives.items():
        params.extend(install(packages, tokens["editor"], name, data))

    # 同键再存不同版本。只操作本轮桶，确认实际规划仍持有目录原版。
    credentials = db["package"]
    with pymysql.connect(host=HOST, port=int(credentials["jdbc.url"].split(":")[3].split("/")[0]),
                         user=credentials["jdbc.username"], password=credentials["jdbc.password"],
                         database="gewupackage", autocommit=True) as dbconn, dbconn.cursor() as cur:
        cur.execute("SELECT object_key,version_id,digest FROM package_upload WHERE space_id=%s", (SPACE,))
        records = cur.fetchall()
        check(len(records) == len(archives), "upload coverage")
        bucket = store["s3.bucket"]
        for key, version, sha in records:
            check(version and version != "null", "missing object version")
            name = store["s3.prefix"] + key
            with root.get_object(bucket, name, version_id=version) as body:
                check("sha256:" + digest(body.read()) == sha, "version digest")
            newer = root.put_object(bucket, name, io.BytesIO(b"replacement"), 11)
            check(newer.version_id != version and root.stat_object(bucket, name).version_id == newer.version_id,
                  "latest did not change")
        print("PASS 3 versioned objects and distinct latest replacements", flush=True)
        probe = subprocess.run([*env.java, "-cp", cp, "AdmissionProbe", *params], cwd=env.root,
                               env=env.env | {"AUTHOR": tokens["editor"], "SERVICE": tokens["proxy"]},
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8",
                               timeout=240, creationflags=subprocess.CREATE_NO_WINDOW)
        print(probe.stdout, end="", flush=True)
        probe.check_returncode()
        # 只读核对。逐包比较两个阶段的持有记录和 RPC 原始依据，不能只查总数或最新目录。
        cur.execute("SELECT read_id,released,digest,catalog_generation,catalog_operation_id,validation_attempt_id,"
                    "inventory_digest FROM package_planning_read WHERE space_id=%s", (SPACE,))
        reads = cur.fetchall()
        expected = (env.root / "reads.tsv").read_text(encoding="utf-8").splitlines()
        check(Counter("\t".join(map(str, row[2:])) for row in reads) == Counter(expected), "RPC basis mismatch")
        check(all(r[1] for r in reads), "planning reads not released")
        check({r[2] for r in reads} == {r[2] for r in records}, "planning missed package")
        cur.execute("SELECT use_id,released FROM package_material_reference WHERE space_id=%s AND purpose='PLANNING'",
                    (SPACE,))
        check(set(cur.fetchall()) == {(row[0], 1) for row in reads}, "material lease mismatch")
        print("PASS matched RPC basis and released planning reads and material references", len(reads), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for option in ("mysql", "minio"):
        parser.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    args.minio = args.minio.resolve(strict=True)
    args.graph_minio = args.minio
    # 同本仓库 local-integration/run.py，版本化对象的磁盘路径可能超过 MAX_PATH。
    # 仅临时卷管理使用扩展路径，Java、MySQL、MinIO 接收普通盘符路径。
    parent = Path(tempfile.gettempdir()).resolve()
    with tempfile.TemporaryDirectory(prefix="plan-admission-", dir="\\\\?\\" + str(parent)) as folder:
        lab = Environment(parent / Path(folder).name, args)
        try:
            run(lab)
        finally:
            lab.close()
            print("PASS stopped owned processes", len(lab.children), flush=True)
    check(not Path(folder).exists(), "temporary data retained")
    print("PASS temporary directory removed")
