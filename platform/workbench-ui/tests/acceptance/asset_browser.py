"""复用单机采集联验的临时服务和真实采集点，独立运行浏览器写入及只读回查。"""
import json
from pathlib import Path
import subprocess
import sys

ui = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ui.parent / "build-support/local-integration"))
import acquisition
import asset_bindings
from fixture import check, request


def verify_browser(env, number, tokens, asset, stream):
    space = stream["ref"]["spaceId"]
    subprocess.run(["node", "tests/acceptance/assets.mjs"], cwd=ui, check=True, timeout=150,
                   text=True, input=json.dumps({"number": number, "space": space,
                       "source": stream["ref"]["sourceInstanceId"], "token": tokens["assets"]}))
    headers = {"Authorization": "Bearer " + tokens["viewer"]}
    base = f"/api/control/spaces/{space}/assets"
    data = json.loads(request(number, base, headers=headers))
    check(not data["writable"], "independent viewer required")
    group = data["groups"][0]
    ref = group["snapshots"][0]
    comparison = json.loads(request(number, base + "/groups/G1/comparison?revision=1&contentDigest="
        + ref["contentDigest"] + "&groupRevision=" + group["revision"], headers=headers))
    check(comparison["before"]["members"] == ["P101", "P102"] and comparison["added"] == ["P103"]
          and not comparison["missing"] and group["members"] == ["P101", "P102", "P103"], "wrong scope")
    for i, row in enumerate(data["assets"], 1):
        source = row["points"][0]["binding"]
        check((row["assetId"], source["deviceId"], source["acquisitionPointId"], source["fieldPath"])
              == (f"P10{i}", f"D{i}", f"cp{i}de", "properties.de"), "wrong binding")
    return {"directory": data, "comparison": comparison, "mysql": env.facts["mysql"]["version"]}


if __name__ == "__main__":
    # 一个空库只运行一条写入流程，保留原采集联验和服务退出清理。
    asset_bindings.verify_assets = verify_browser
    acquisition.main()
