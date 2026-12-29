"""复核脱敏原件。网页只对照可见字段，计量截止与数量使用服务侧核账器。"""
from collections import Counter
import json
from pathlib import Path
import sys

root = Path(__file__).resolve().parent
sys.path.insert(0, str(root.parents[3] / "docs/managed-services"))
from reconcile import require, verify


def review(folder, meter):
    def read(name):
        return json.loads((folder / (name + ".json")).read_bytes())

    sample = read("services")
    # 压差先保存运行中原件，重启后才写入撤权记录。不得拿其他轮次的中断填补。
    stop = sample if meter else read("stopped")
    if not meter:
        require(stop["script"][:len(sample["script"])] == sample["script"]
                and stop["controlRestarted"] and stop["unchangedPuts"] == 2
                and stop["revoked"]["blocked"] == "RUN_PREPARATION_REQUIRED", "pressure restart")
        require(sample["verified"] == dict(values=[0.7, 0.8], httpPuts=2, originalGets=1,
                                           sourceOffsets=[0, 1], subscribed=2), "pressure delivery")
        # 首次 PUT 丢回执，对同一效果、同一尝试只查一次。不能把查证计为重发。
        first, lookup, second = [e for e in sample["channel"]["effects"] if e["target"] == "A"]
        require(first["operation"] == second["operation"] == "SEND" and lookup["operation"] == "LOOKUP"
                and all(first[k] == lookup[k] for k in ("effect", "attempt"))
                and not first["confirmed"] and lookup["confirmed"] == second["confirmed"] == 1,
                "pressure original lookup")
    summary = verify(dict(sample, revoked=stop["revoked"]))
    run, plan = summary["run"], sample["runtimePlan"]
    calls = list(stop["script"])
    phases = ["denied", "approved", "revoked"] + ([] if meter else ["restarted"])
    for phase in phases:
        page = read(phase)
        require(page["phase"] == phase and page.get("meter") == meter and page["passed"]
                and not page["writes"] and not page["errors"]
                and all(method == "GET" for method, _, _ in page["calls"]), phase)
        calls.extend(page["calls"])
        if phase == "denied":
            require(page["denial"] == ("METER" if meter else "SAMPLING") + "_PUBLICATION_DENIED"
                    and any(path.endswith("/scenario-publication") and status == 403
                            for _, path, status in page["calls"]), "approval bypass")
        if phase in ("revoked", "restarted"):
            require(page["prepare"] == sample["signed"] and page["revoke"] == stop["decision"]
                    and page["current"] == stop["decision"]["atDecision"]
                    and page["current"]["interrupted"] and not page["current"]["allowedOperations"],
                    "original command or current authority")
            require(page["progress"] in (dict(status=404, code="POINT_OBSERVATION_NOT_FOUND"),
                                         dict(status=200, unchanged=True)), "stale progress")
            for row in (page["parent"], page["refreshed"], stop["parent"]):
                require(all(row[key] == plan[key] for key in ("operationId", "graphId", "graphRevision",
                                                             "planFingerprint", "version"))
                        and row["instance"] == "RUNNING" and row["actions"] == ["STOP"]
                        and row["cause"] == "MANAGED_INTERRUPTED" and row["calculation"] == "INTERRUPTED"
                        and row["managedRevision"] == "2" and not row["frames"] and not row["history"]
                        and not row.get("stageCurve"), "stale parent")

    # Nginx 记录不含查询参数和请求头。对齐每次业务请求，保留重复读取的次数。
    audit = Counter()
    for line in (folder / "proxy.txt").read_text(encoding="utf8").splitlines():
        method, path, status, upstream = line.split()
        if path.startswith("/api/"):
            require(status == upstream and status in ("200", "403", "404", "409"), "proxy response")
            audit[method, path, int(status)] += 1
    require(audit == Counter(map(tuple, calls)), "unaccounted request")
    require([status for method, _, status in calls if method == "POST"] ==
            [200] * 5 + ([] if meter else [409]), "unexpected command")

    active = read("approved")
    managed = active["managed"]
    require(managed["operationId"] == run and managed["original"] == sample["signed"]
            and managed["current"]["origins"] == sample["signed"]["atDecision"]["origins"]
            and active["returned"] == dict(operationId=run, version=plan["version"], focused=True), "wrong run")
    stages = active["progress"]["stages"]
    require(len(stages) == len(sample["progress"]["items"]) == (4 if meter else 5), "stage count")
    for stage, item in zip(stages, sample["progress"]["items"]):
        source = item["progress"]
        require(stage["node"] == source["window"]["context"]["nodeId"]
                and all(stage[key] == source[key] for key in ("compute", "targets", "source")), "stage identity")
        if meter:
            require(stage["window"] == source["window"], "meter window")
    if meter:
        require(sample["meterEvidence"]["timely"] == (meter == "timely")
                and sample["verified"]["deltaKwh"] == (110 if meter == "timely" else 260)
                and active["commands"]["start"]["effectiveOperation"] == run
                and active["run"]["planFingerprint"] == plan["planFingerprint"], "meter mode")
    print(folder.name, run, summary["commits"], "proxy", sum(audit.values()))
    return sample


if __name__ == "__main__":
    samples = [review(root / name, name if name != "pressure" else None)
               for name in ("history", "timely", "pressure")]
    for field in ("index", "artifacts", "nginx"):
        require(all(s["gateway"][field] == samples[0]["gateway"][field] for s in samples), field)
    require(len({s["round"] for s in samples}) == len({s["runtimePlan"]["operationId"] for s in samples})
            == len({s["runtimePlan"]["graphId"] for s in samples}) == 3, "reused round")
