"""通过同源代理编辑业务资产，使用独立连接对照两份持久化正文。"""
import json
from pathlib import Path
import subprocess
from urllib.parse import urlencode
import zipfile

from fixture import PLATFORM, check, request


def verify_assets(env, number, tokens, asset, stream, *, prepare_only=False):
    space = stream["ref"]["spaceId"]
    base = f"/api/control/spaces/{space}/assets"

    def call(path="", body=None, role="assets", status=200):
        headers = {"Content-Type": "application/json"}
        if role:
            headers["Authorization"] = "Bearer " + tokens[role]
        data = request(number, base + path, "POST" if body is not None else "GET",
                       json.dumps(body).encode() if body is not None else None, headers, status)
        return json.loads(data)

    def group():
        return call(role="viewer")["groups"][0]

    def read(ref, status=200):
        query = urlencode({k: ref[k] for k in ("revision", "contentDigest")})
        return call("/groups/G1/snapshot?" + query, role="viewer", status=status)

    def binding(i):
        return {"id": f"P10{i}", "expectedRevision": "1", "businessPointId": f"bp10{i}de",
                "stream": stream["ref"], "acquisitionPointId": f"cp{i}de", "deviceId": f"D{i}",
                "fieldPath": "properties.de"}

    def create(i):
        call("/assets", {"id": f"P10{i}", "expectedRevision": "0", "name": f"循环泵 {i}",
                         "templateId": "pump", "templateRevision": "1",
                         "points": [{"templatePointId": key, "businessPointId": f"bp10{i}de"}]})

    def freeze(expected, revision, status=200):
        return call("/snapshots", {"id": "G1", "expectedRevision": expected, "templatePointId": key,
                                   "revision": revision}, status=status)

    call(role=None, status=401)
    for role in ("writer", "other", "denied"):
        check(call(role=role, status=403) == {"code": "FORBIDDEN"}, "asset read denied")
    check(not call(role="viewer")["writable"] and call()["writable"], "write grant")
    key = "pump.driveTemperature"
    spec = {"name": "驱动端温度", "templatePointId": key, "pointCode": "de", "type": "FLOAT64", "unit": "℃"}
    template = {"id": "pump", "expectedRevision": "0", "name": "循环泵", "points": [spec]}
    call("/templates", template, role="viewer", status=403)
    call("/templates", template)
    create(1)
    create(2)

    nde = binding(1) | {"acquisitionPointId": "cp1nde", "fieldPath": "properties.nde"}
    check(call("/bindings", nde, status=400)["code"] == "FIELD_MISMATCH", "wrong end")
    check(call("/bindings", binding(1) | {"deviceId": "D2"}, status=400)["code"]
          == "UNREGISTERED_BINDING", "wrong device")
    call("/bindings", binding(1) | {"stream": stream["ref"] | {"spaceId": "other"}}, status=403)
    call("/bindings", binding(1) | {"stream": stream["ref"] | {"sourceInstanceId": "old"}}, status=409)
    for i in (1, 2):
        call("/bindings", binding(i))
    initial = {"id": "G1", "expectedRevision": "0", "members": ["P101", "P102"]}
    call("/groups", initial)
    freeze("1", "1")
    first = group()["snapshots"][0]
    r1 = read(first)
    check(r1["members"] == initial["members"] and r1["stream"] == stream, "first snapshot")
    for i in (1, 2):
        expected = {k: v for k, v in binding(i).items() if k not in {"stream", "id", "expectedRevision"}}
        check(r1["bindings"][f"P10{i}"] == expected | {"bindingRevision": "1"}, "first binding")
    if prepare_only:
        create(3)
        return r1
    if env.tools.graph_minio:
        from graph_points import browser
        result = browser(env, number, tokens["editor"], r1)
        check(read(first) == r1 and group()["members"] == initial["members"], "snapshot changed")
        return result
    holder(env, first, "retain")

    create(3)
    expanded = initial | {"expectedRevision": group()["revision"], "members": ["P101", "P102", "P103"]}
    call("/groups", expanded)
    check(call("/groups", expanded, status=409)["code"] == "ASSET_REVISION_CONFLICT", "stale update")
    candidate = group()
    query = urlencode({"revision": "1", "contentDigest": first["contentDigest"],
                       "groupRevision": candidate["revision"]})
    diff = call("/groups/G1/comparison?" + query, role="viewer")
    check(diff.pop("before") == r1 and diff["members"] == expanded["members"]
          and diff["added"] == diff["missing"] == diff["bindingChanges"] == ["P103"]
          and not diff["removed"], "candidate difference")
    failure = freeze(candidate["revision"], "2", 400)
    check(failure["code"] == "BINDING_MISSING" and failure["location"]["jsonPointer"] == "/bindings/P103"
          and group() == candidate, "missing member must block")
    call("/bindings", binding(3))
    call("/groups/G1/comparison?" + query, status=409)
    freeze(candidate["revision"], "2", 409)
    current = group()["revision"]
    check(freeze(current, "1", 409)["code"] == "SNAPSHOT_REVISION_CONFLICT", "immutable version")
    freeze(current, "2")
    second = group()["snapshots"][1]
    r2 = read(second)
    check(read(first) == r1 and r2["members"] == expanded["members"]
          and r2["bindings"]["P103"]["acquisitionPointId"] == "cp3de", "frozen membership")
    comparison = {"before": first, "after": second}
    final = call("/differences", comparison, role="viewer")
    check(final == {"members": expanded["members"], "added": ["P103"], "removed": [],
                    "missing": [], "bindingChanges": ["P103"]}, "two snapshot difference")
    call("/differences", comparison | {"after": second | {"spaceId": "other"}}, status=403)
    read(first | {"contentDigest": second["contentDigest"]}, 400)
    holder(env, first, "release")

    # 扩展点各自只改变一台实例。分别核对类型和单位，拒绝后重读确保没有留下半条绑定。
    conflicts = []
    for i, kind, unit, reason in ((1, "INT32", "℃", "TYPE_MISMATCH"), (2, "FLOAT64", "K", "UNIT_MISMATCH")):
        point = {"businessPointId": f"bp10{i}nde", "pointCode": "nde", "name": "非驱动端温度",
                 "type": kind, "unit": unit}
        receipt = call("/extensions", {"id": f"P10{i}", "expectedRevision": "2", "point": point})
        attempt = binding(i) | {"businessPointId": point["businessPointId"], "expectedRevision": receipt["revision"],
                                "fieldPath": "properties.nde", "acquisitionPointId": f"cp{i}nde"}
        failure_detail = call("/bindings", attempt, status=400)
        check(failure_detail["code"] == reason, "wrong type or unit diagnosis")
        conflicts.append({"assetId": attempt["id"], "code": reason,
                          "pointer": failure_detail["location"]["jsonPointer"]})
    directory = call(role="viewer")
    points = {a["assetId"]: a["points"] for a in directory["assets"]}
    check(len(points["P103"]) == len(directory["templates"][0]["points"]) == 1
          and all(len(points[p]) == 2 and not points[p][1].get("binding") for p in ("P101", "P102")),
          "extension or failed binding changed unrelated points")

    with asset() as connection, connection.cursor() as cursor:
        cursor.execute("SELECT snapshot_body FROM asset_binding_snapshot "
                       "WHERE space_id=%s AND group_id='G1' ORDER BY revision", (space,))
        check([json.loads(row[0]) for row in cursor.fetchall()] == [r1, r2], "durable snapshots")
    return {"mysql": env.facts["mysql"]["version"], "before": r1, "candidate": diff,
            "rejection": failure, "after": r2, "difference": final, "conflicts": conflicts,
            "holder": "R1 held two members across R2, released and late retain rejected"}


def asset_libraries(env):
    # 使用实际交付的资产模块和驱动。凭据留在本轮私有文件，运行身份不允许从页面指定。
    libs = env.root / "holder-libs"
    if not libs.exists():
        libs.mkdir()
        jar = PLATFORM / "control-service/target/control-service-0.1.0-SNAPSHOT.jar"
        with zipfile.ZipFile(jar) as archive:
            for name in archive.namelist():
                if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                    (libs / Path(name).name).write_bytes(archive.read(name))
    return libs


def holder(env, ref, action):
    libs = asset_libraries(env)
    source = Path(__file__).with_name("SnapshotHolder.java")
    subprocess.run(env.java + ["-cp", str(libs / "*"), str(source), str(env.root / "asset.properties"),
                               ref["spaceId"], ref["contentDigest"], action],
                   env=env.env, cwd=env.root, check=True, timeout=45)
