"""复算本轮同组制品的五图六次运行，历史轮与新建全天班分开核账。"""
import hashlib
import json
import sys
from decimal import Decimal
from pathlib import Path

import reconcile_live
from reconcile import require, verify

DOCS = Path(__file__).resolve().parent
PLATFORM = DOCS.parents[1]
ROOT = DOCS / "samples" / "assembly"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read(path, expected):
    raw = path.read_bytes()
    require(digest(raw) == expected, "receipt changed: " + path.name)
    return json.loads(raw)


def payload(event):
    return json.loads(event)["value"]["payload"]["data"]["values"]


def parent(summary, plan):
    require(all(summary[k] == plan[k] for k in ("operationId", "version", "graphRevision", "planFingerprint"))
            and summary["graphId"] == plan["graphId"] and summary["runScope"] == plan["operationId"]
            and summary["instance"] == "RUNNING" and summary["calculation"] == "INTERRUPTED"
            and summary["cause"] == "MANAGED_INTERRUPTED" and summary["actions"] == ["STOP"]
            and summary["controlRevision"] == summary["managedRevision"] == "2"
            and not summary.get("stageCurve") and not summary.get("eventExpired")
            and not summary["frames"] and not summary["history"], "parent mismatch")


def audit(name, sample):
    channel = sample["channel"]
    require(sample["verified"]["mode"] == "DISCARD_AUDITED"
            and not sample["verified"]["deliveryVerified"] and not channel.get("effects"), "audit endpoint")
    if name == "window":
        marks = sample["cutoffs"]["marks"]
        event, = map(payload, channel["values"])
        require({m["member"] for m in marks} == {"P101", "P102"} and len(marks) == 2
                and all(m["throughMillis"] == 10000 and m["nextOffset"] == 3 for m in marks)
                and channel["nextOffset"] == 4 and channel["late"] == 1
                and Decimal(event["mean"]["data"]["value"]) == 26, "window cutoff or mean")
    elif name == "alarm":
        fired, cleared = map(payload, channel["alarms"])
        count, = map(payload, channel["values"])
        marks = sample["markers"]["marks"]
        start = min(m["throughMillis"] for m in marks) // 1000
        require(len(marks) == 22 and channel["nextOffset"] == 15 and channel["late"] == 0
                and fired["episodeId"] == cleared["episodeId"] and count["groups"]["kind"] == "null"
                and count["groupsStatus"]["data"]["value"] == "MISSING_OBJECT"
                and count["transitions"]["data"]["value"] == "2", "alarm counts")
        for event, transition, second in ((fired, "TRIGGERED", 110), (cleared, "RECOVERED", 200)):
            require(event["transition"]["data"]["value"] == transition
                    and event["policy"]["data"]["value"] == "STRICT"
                    and int(event["effectiveTime"]["data"]["epochSeconds"]) == start + second, "alarm timing")
    else:
        require(sample["meterEvidence"]["timely"] == (name == "meter_timely")
                and sample["revoked"] == dict(result="INTERRUPTED", original="START", originalRequestId="prepare"),
                "meter command or calendar")


def pressure(sample):
    raw, redis = sample["raw"], sample["redis"]
    require(redis["dedicatedInstances"] == 2 and redis["sameKeyIndependent"]
            and redis["peerAuthDenied"] == 4 and not redis["keysLeft"], "redis")
    require(raw["offsets"] == [2, None] and len(set(raw["payloadDigest"])) == 2
            and raw["backup"]["state"] == "ENABLED" and sample["verified"] == dict(
                values=[0.7, 0.8], httpPuts=2, originalGets=1, sourceOffsets=[0, 1], subscribed=2)
            and sample["revoked"] == dict(result="INTERRUPTED", blocked="RUN_PREPARATION_REQUIRED",
                                           original="START"), "pressure archive or original")


def realtime(index, live):
    # 复用上一轮原件。只补旧摘录未保存的完整父摘要，按入口原有的 JSON 字节核对其归属。
    row, = [r for r in live["runs"] if r["name"] == "compute5"]
    reconcile_live.check(row)
    require(row["exit"] == 0 and row["environment"]["head"] == index["product"]
            and row["environment"]["jars"] == index["jars"], "compute artifacts")
    summary = index["computeParent"]
    parent(summary, {**row["plan"], "graphId": index["runs"]["realtime"]["graph"]})
    revoked = {k: row["interruption"][k] for k in ("result", "blocked", "original")}
    service = dict(verified=row["verified"], revoked=revoked, parent=summary)
    raw = (json.dumps(service, ensure_ascii=False, indent=2) + "\n").replace("\n", "\r\n").encode()
    require(digest(raw) == row["sha256"]["service.json"], "original compute service")
    return row["environment"]["round"], row["plan"]["operationId"], [p["committed"] for p in row["settled"]]


def main(index, jars=False):
    live = read(ROOT.parent / "stage-live.json", index["liveSha256"])
    require(index["jars"] == live["runs"][-2]["environment"]["jars"] and len(index["jars"]) == 4, "JAR set")
    config = read(ROOT.parent / "joint/build.json", index["previousBuildSha256"])["configSha256"]
    for path, sha in config.items():
        require(digest((PLATFORM / path).read_bytes()) == sha, "changed config: " + path)
    for script, sha in index["acceptance"].items():
        source = PLATFORM / "build-support/local-integration" / (script + ".py")
        require(digest(source.read_bytes()) == sha, "changed script: " + script)
    # FE26 联验构建方式不同。两次代理收据只作同源旁证，不能补入本组制品计数。
    for case in ("history", "timely"):
        path = PLATFORM / "workbench-ui/tests/review/sampling-direct" / case / "services.json"
        require(json.loads(path.read_bytes())["gateway"]["artifacts"] == index["meterProxyJars"]
                and index["meterProxyJars"] != index["jars"], "meter artifact comparison")
    if jars:
        for name, sha in index["jars"].items():
            path = PLATFORM / name / "target" / (name + "-0.1.0-SNAPSHOT.jar")
            require(digest(path.read_bytes()) == sha, "JAR changed: " + name)
    rounds, runs, graphs = set(), set(), set()
    for name in ("window", "alarm", "meter", "meter_timely", "pressure", "realtime"):
        record = index["runs"][name]
        if name == "realtime":
            isolated, run, commits = realtime(index, live)
        else:
            sample = read(ROOT / (name + ".json"), record["sha256"])
            summary = verify(sample)
            require(summary["scenario"] == name.split("_")[0].upper()
                    and record["graph"] == sample["runtimePlan"]["graphId"], "scenario or graph")
            parent(sample["parent"], sample["runtimePlan"])
            if name == "pressure":
                pressure(sample)
                require(sample["clickhouse"]["ddl"] == index["archiveDDL"]
                        and summary["targetElapsedNanos"] == record["targetElapsedNanos"], "archive or timing")
            else:
                audit(name, sample)
            isolated, run, commits = sample["round"], summary["run"], summary["commits"]
        require(record["round"] == isolated and record["operation"] == run and record["commits"] == commits,
                "receipt index")
        rounds.add(isolated)
        runs.add(run)
        graphs.add(record["graph"])
        print(name, run, commits)
    require(len(rounds) == len(runs) == len(graphs) == 6, "shared run or graph")
    sample = read(ROOT / "trial.json", index["trial"]["sha256"])
    window, report = sample["window"], sample["trial"]["report"]
    request = report["trial"]["request"]
    require(window["graph"] == request["base"]["graphId"] == index["trial"]["graph"]
            and window["revision"] == request["base"]["graphRevision"] and window["graph"] not in graphs
            and sample["round"] == index["trial"]["round"] and sample["round"] not in rounds
            and window["formal"] is sample["trial"]["formal"] is False
            and request["action"] == "TRIAL" and report["passed"] is True
            and report["trial"]["outputMode"] == "ISOLATED"
            and not ({"activation", "signed", "channel", "attempts"} & sample.keys()), "trial crossed boundary")
    print("trial", window["graph"], "ISOLATED")


if __name__ == "__main__":
    if not __debug__ or sys.argv[1:] not in ([], ["--jars"]):
        raise SystemExit("python -B -X utf8 reconcile_assembly.py [--jars]")
    main(json.loads((ROOT / "index.json").read_bytes()), bool(sys.argv[1:]))
