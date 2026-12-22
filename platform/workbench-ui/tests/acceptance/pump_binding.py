"""在独占临时库中验证单点返回、Excel 部分提交及独立读回。"""
import json
from pathlib import Path
import subprocess
import sys

from openpyxl import load_workbook

ui = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ui.parent / "build-support/local-integration"))
import acquisition
import asset_bindings
from fixture import check, request


def verify(env, number, tokens, asset, stream):
    ref = stream["ref"]
    space = ref["spaceId"]
    base = f"/api/control/spaces/{space}"

    def call(path, body=None, role="assets", status=200):
        headers = {"Authorization": "Bearer " + tokens[role], "Content-Type": "application/json"}
        return json.loads(request(number, base + path, "POST" if body else "GET",
                                  json.dumps(body).encode() if body else None, headers, status))

    pressure = json.loads((ui.parent / "contract-json/src/test/resources/source-catalog/v1/local/stream.json").read_bytes())
    pressure["ref"].update(spaceId=space, sourceInstanceId=ref["sourceInstanceId"])
    codes = ("inlet", "outlet")
    pumps = ("061", "063", "064")
    devices = [{"deviceId": "D"+i, "points": [
        {"fieldPath": "properties."+c, "acquisitionPointId": f"D{i}.{c}"} for c in codes]} for i in pumps]
    call("/acquisition/registrations", {"topic": "temperature-"+env.id, "stream": pressure,
                                        "devices": devices}, "writer")
    specs = [{"name": name, "templatePointId": "pump."+c, "pointCode": c, "type": "FLOAT64", "unit": "MPa"}
             for c, name in zip(codes, ("入口压力", "出口压力"))]
    call("/assets/templates", {"id": "pump", "expectedRevision": "0", "name": "循环泵", "points": specs})
    workbook = load_workbook(ui / "public/business-bindings.xlsx")
    for i in pumps:
        call("/assets/assets", {"id": "P"+i, "name": "循环泵 "+i, "expectedRevision": "0",
              "templateId": "pump", "templateRevision": "1", "points": [
                  {"templatePointId": "pump."+c, "businessPointId": f"P{i}.{c}"} for c in codes]})
        for c in codes:
            if (i, c) != ("061", "inlet"):
                workbook.active.append([space, ref["sourceInstanceId"], "pump-pressure", "1", "1",
                                        "D"+i, c, f"D{i}.{c}", "P"+i, f"P{i}.{c}", "2" if i == "061" else "1"])
    path = env.root / "bindings.xlsx"
    workbook.save(path)
    subprocess.run(["node", "tests/acceptance/pump-binding.mjs"], cwd=ui, check=True, timeout=150,
                   text=True, input=json.dumps({"number": number, "space": space, "source": ref["sourceInstanceId"],
                                                "token": tokens["assets"], "workbook": str(path)}))

    stale = {"id": "P061", "expectedRevision": "2", "businessPointId": "P061.outlet",
             "stream": pressure["ref"], "acquisitionPointId": "D061.outlet", "deviceId": "D061",
             "fieldPath": "properties.outlet"}
    conflict = call("/assets/bindings", stale, status=409)
    check(conflict["code"] == "ASSET_REVISION_CONFLICT", "stale asset")
    denied = call("/assets/bindings", stale, "viewer", 403)
    check(denied["code"] == "FORBIDDEN", "read-only")
    data = call("/assets", role="viewer")
    check(not data["writable"] and len(data["assets"]) == 3, "viewer scope")
    for item in data["assets"]:
        i = item["assetId"][1:]
        check(i in pumps and item["revision"] == ("1" if i == "064" else "3"), "revision")
        check({p["pointCode"] for p in item["points"]} == set(codes), "point set")
        for point in item["points"]:
            c = point["pointCode"]
            expected = None if i == "064" else {"stream": pressure["ref"], "deviceId": "D"+i,
                "fieldPath": "properties."+c, "acquisitionPointId": f"D{i}.{c}", "bindingRevision": "1"}
            check(point["businessPointId"] == f"P{i}.{c}" and point.get("binding") == expected, "binding")
    return {"directory": data, "mysql": env.facts["mysql"]["version"],
            "conflict": conflict["code"], "denied": denied["code"]}


if __name__ == "__main__":
    asset_bindings.verify_assets = verify
    acquisition.main()
