"""只在本轮隔离空间建百泵目录。验证浏览器补绑、创建生产组和草稿落库。"""
import argparse
import csv
import json
from pathlib import Path
import subprocess
import sys
import tempfile

ui = Path(__file__).resolve().parents[2]
lab = ui.parent / "build-support/local-integration"
sys.path.insert(0, str(lab))
from fixture import Environment, check, request
from point_workbench import setup


def verify(env, output, explain=False):
    actors = {}
    _, data = setup(env, scenario=actors, planning_budget_millis=60000 if explain else None)
    space = data["snapshot"]["ref"]["spaceId"]
    number = data["number"]
    headers = {"Authorization": "Bearer " + data["token"], "Content-Type": "application/json"}

    def call(path, body=None):
        return json.loads(request(number, f"/api/control/spaces/{space}"+path,
                                  "POST" if body else "GET", json.dumps(body).encode() if body else None, headers))

    with (lab / "pump-samples/v1/pumps.csv").open() as source:
        rows = list(csv.DictReader(source))
    import_pressure = getattr(env.tools, "import_pressure", None)
    if import_pressure:
        stream = import_pressure(env, number, space, data["token"], actors["reader"], rows)
    else:
        sample = ui.parent / "contract-json/src/test/resources/source-catalog/v1/local/stream.json"
        stream = json.loads(sample.read_bytes())
        stream["ref"].update(spaceId=space, sourceInstanceId=data["snapshot"]["stream"]["ref"]["sourceInstanceId"])

    paths = {field["pointCode"]: field["fieldPath"] for field in stream["fields"]}
    paths["delta"] = "properties.delta"
    direct = dict(stream, ref=dict(stream["ref"], streamId="pump-direct"),
                  fields=[dict(stream["fields"][0], pointCode="delta", fieldPath="properties.delta")])
    for model, name, codes, labels in ((stream, "pair", ["inlet", "outlet"], ["入口压力", "出口压力"]),
                                       (direct, "direct", ["delta"], ["直报压差"])):
        devices = ["D"+row["pump"][1:] for row in rows if bool(row["direct"]) == (name == "direct")]
        if not import_pressure or name == "direct":
            call("/acquisition/registrations", {"topic": "temperature-"+env.id, "stream": model,
                 "devices": [{"deviceId": d, "points": [{"acquisitionPointId": d+"."+c, "fieldPath": paths[c]}
                                                           for c in codes]} for d in devices]})
        call("/assets/templates", {"id": name, "expectedRevision": "0", "name": name, "points": [
            {"name": label, "templatePointId": "pump."+c, "pointCode": c, "type": "FLOAT64", "unit": "MPa"}
            for c, label in zip(codes, labels)]})
    for row in rows:
        pump = row["pump"]
        codes = ["delta"] if row["direct"] else ["inlet", "outlet"]
        call("/assets/assets", {"id": pump, "name": "循环泵 "+pump, "expectedRevision": "0",
             "templateId": "direct" if row["direct"] else "pair", "templateRevision": "1",
             "points": [{"templatePointId": "pump."+c, "businessPointId": pump+"."+c} for c in codes]})
        for i, c in enumerate(codes):
            point = row["direct" if c == "delta" else c]
            if point:
                call("/assets/bindings", dict(id=pump, expectedRevision=str(i+1), businessPointId=pump+"."+c,
                     stream=(direct if c == "delta" else stream)["ref"], acquisitionPointId=point,
                     deviceId=point.split(".")[0], fieldPath=paths[c]))
    original = {"pressure-"+g: [r["pump"] for r in rows if r["group"] == g] for g in ("G1", "G2")}
    for group, members in original.items():
        call("/assets/groups", dict(id=group, expectedRevision="0", members=members))

    print("Prepared 100 pumps", flush=True)
    subprocess.run(["node", "tests/acceptance/pressure-batch.mjs"], cwd=ui, check=True, timeout=540 if explain else 180,
                   text=True, input=json.dumps(dict(number=number, space=space, token=data["token"],
                                                    reader=actors["reader"], editor=actors["editor"],
                                                    output=str(output), explain=explain)))

    fresh = call("/assets")
    groups = {g["groupId"]: sorted(g["members"]) for g in fresh["groups"]}
    check(all(groups[k] == v for k, v in original.items()), "consumers changed")
    expected = [f"P{i:03d}" for i in range(1, 101) if i != 62]
    check(groups["producer-pressure-G1"] == expected[:60] and groups["producer-pressure-G2"] == expected[60:],
          "production split")
    check(groups["unified"] == expected, "production union")
    pumps = {a["assetId"]: a for a in fresh["assets"]}
    for pump in expected:
        points = {p["pointCode"]: p["binding"]["acquisitionPointId"] for p in pumps[pump]["points"]}
        check(points == {c: "D"+pump[1:]+"."+c for c in ("inlet", "outlet")}, "pair "+pump)
    result = dict(mysql=env.facts["mysql"]["version"], consumers=[60, 40], producers=[60, 39], bindings=198,
                  direct=pumps["P062"]["points"][0]["binding"]["acquisitionPointId"])
    (output / "groups.json").write_text(json.dumps(result, indent=2), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--explain", action="store_true", help="录制草稿操作并核对两份计划解释")
    for key in ("mysql", "kafka", "nacos", "nginx", "minio", "output"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(strict=False), required=True)
    args = parser.parse_args()
    args.graph_minio = args.minio
    args.case = "commission"
    args.output.mkdir(parents=True, exist_ok=False)
    parent = str(args.output.parent)
    if sys.platform == "win32" and not parent.startswith("\\\\"):
        parent = "\\\\?\\" + parent
    with tempfile.TemporaryDirectory(prefix="pressure-", dir=parent) as root:
        env = Environment(Path(root.removeprefix("\\\\?\\")), args)
        env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
        try:
            verify(env, args.output, args.explain)
            print("PASS pressure batch")
        finally:
            env.close()
