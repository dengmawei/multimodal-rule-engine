"""通过独立 MySQL、Nacos 和 Nginx 验证真实模板与图草稿，重启工作台后复核。"""
import argparse
import json
from pathlib import Path
import sys
import tempfile
from urllib.parse import urlencode

from fixture import Environment, check, request, stop
from point_workbench import setup, browser


def prepare_group(api, token, snapshot, profile):
    """第二组仅复用一台泵。只为实际冻结的输入、关联配置追加本轮精确许可。"""
    base = f'/api/control/spaces/{snapshot["ref"]["spaceId"]}/assets'

    def call(path, data=None):
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
        return json.loads(request(api, base + path, "POST" if data else "GET",
                                  json.dumps(data).encode() if data else None, headers))

    call("/bindings", dict(id="P103", expectedRevision="1", businessPointId="bp103de",
                           stream=snapshot["stream"]["ref"], acquisitionPointId="cp3de",
                           deviceId="D3", fieldPath="properties.de"))
    members = ["P102", "P103"]
    call("/groups", dict(id="G2", expectedRevision="0", members=members))
    call("/snapshots", dict(id="G2", expectedRevision="1", templatePointId="pump.driveTemperature", revision="1"))
    group, = [g for g in call("")["groups"] if g["groupId"] == "G2"]
    ref, = group["snapshots"]
    query = urlencode({k: ref[k] for k in ("revision", "contentDigest")})
    second = call("/groups/G2/snapshot?" + query)
    check(second["members"] == members and second["stream"] == snapshot["stream"], "second group binding")

    for binding in list(profile["bindings"]):
        config = json.loads(binding["configJson"])
        if "snapshot" in config:
            config["snapshot"] = second["ref"]
            if "members" in config:
                config.update(groupId="G2", members=members)
            profile["bindings"].append(binding | dict(configJson=json.dumps(config)))


def verify(env, output):
    services = {}
    _, data = setup(env, scenario=services, prepare_scenario=prepare_group,
                    planning_budget_millis=env.tools.planning_budget_millis)
    graph = browser(data, output, "create")["graph"]
    result = browser(data, output, "scenario-create", graph=graph,
                     **{role: services[role] for role in ("reader", "editor", "other")})

    workbench, port = services["workbench"], services["wb"]
    stop(workbench)
    env.start("workbench-service", workbench.args, port, cwd=env.root / "workbench-service")
    services["registry"].registered("workbench-service", port)
    browser(data, output, "scenario-restart", result=result, mysql=env.facts["mysql"]["version"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("mysql", "kafka", "nacos", "nginx", "minio", "output"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--planning-budget-millis", type=int,
                        help="独占 Nacos 的整图规划预算，500～75000 ms，省略时沿用服务默认 30000 ms")
    args = parser.parse_args()
    args.graph_minio = args.minio
    args.case = "trial"
    args.output.mkdir(parents=True, exist_ok=False)
    parent = str(args.output.parent)
    extended = "\\\\?\\"
    if sys.platform == "win32" and not parent.startswith("\\\\"):
        parent = extended + parent
    with tempfile.TemporaryDirectory(prefix="scenario-", dir=parent) as root:
        env = Environment(Path(root.removeprefix(extended)), args)
        env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
        try:
            verify(env, args.output)
            print("PASS scenario templates", flush=True)
        finally:
            env.close()


if __name__ == "__main__":
    main()
