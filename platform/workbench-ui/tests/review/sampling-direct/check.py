"""只读复核同轮代理、原命令、双分支收据与直接定位，旧三轮原件保持独立。"""
from pathlib import Path
from runpy import run_path
import json
import subprocess

root = Path(__file__).resolve().parent
previous = run_path(str(root.parent / "sampling-meter/check.py"))
review, require = previous["review"], previous["require"]


def check(mode):
    folder = root / mode
    # 先用原有核账入口逐笔匹配 Nginx、页面和脚本，再核对运行中的获准原图身份。
    sample = review(folder, mode)
    page = json.loads((folder / "approved.json").read_bytes())
    plan = sample["runtimePlan"]
    require(page["navigation"] == "direct" and (folder / "returned.png").stat().st_size > 0,
            "list fallback or missing return")
    require(page["spaceId"] == sample["progress"]["items"][0]["progress"]["compute"]["spaceId"]
            and page["managed"]["rule"] == "managed-meter-reports-v1", "wrong scope")
    require(plan["planFingerprint"] != plan["compiledFingerprint"], "indistinguishable fingerprints")
    for row in (page["observation"], page["run"], sample["compiled"],
                page["commands"]["publish"], page["commands"]["start"]):
        require(row["graphRevision"] == plan["graphRevision"]
                and row["planFingerprint"] == plan["planFingerprint"], "wrong parent plan")
    for key in ("operationId", "version", "graphId"):
        require(page["observation"][key] == plan[key], "different parent")
    require(page["observation"]["runScope"] == plan["operationId"] and page["observation"]["instance"] == "RUNNING"
            and page["observation"]["cause"] == "WAITING_INPUT", "not the running parent")
    for key, instance in (("publish", "IDLE"), ("start", "RUNNING")):
        command = page["commands"][key]
        require(command["graphId"] == plan["graphId"] and command["requestId"] == key
                and command["action"] == key.upper() and command["instance"] == instance
                and command["phase"] == "CONFIRMED", "wrong point command")
    return sample


if __name__ == "__main__":
    history, timely = check("history"), check("timely")
    for key in ("index", "nginx", "artifacts"):
        require(history["gateway"][key] == timely["gateway"][key], "different " + key)
    require(history["round"] != timely["round"] and all(history["runtimePlan"][k] != timely["runtimePlan"][k]
            for k in ("graphId", "operationId")), "reused run")
    subprocess.run(["node", root / "location.mjs"], check=True)
