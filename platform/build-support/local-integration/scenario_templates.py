"""通过独立 MySQL、Nacos 和 Nginx 验证真实模板与图草稿，重启工作台后复核。"""
import argparse
from pathlib import Path
import sys
import tempfile

from fixture import Environment, stop
from point_workbench import setup, browser


def verify(env, output):
    services = {}
    _, data = setup(env, scenario=services)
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
