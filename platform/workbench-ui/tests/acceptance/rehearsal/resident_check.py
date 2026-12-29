"""离线复算原常驻账、网关和接收端证据。只允许在本机 platform/target 使用。"""

import argparse
from hashlib import sha256
import json
from pathlib import Path
import re
import sys

from check import proxy_identity
from ledger import index, instant, require
from segments import digest
from target_evidence import read_events

PLATFORM = Path(__file__).resolve().parents[4]
BACKEND = PLATFORM / "control-service/src/test/scenarios/runtime-resident"
sys.path.insert(0, str(BACKEND))
import audit_resident

CHANNEL = "/channel/resident"
VALIDITY = CHANNEL + "/validity"
UNKNOWN = {"MANAGED_RESULT_UNKNOWN", "WORKER_PREPARATION_RESULT_UNKNOWN", "CHANNEL_RESULT_UNKNOWN"}
REVOKED = {"RUN_PREPARATION_REQUIRED", "RUN_PREPARATION_EXPIRED"}


def managed_path(storage):
    return f"/api/control/spaces/{storage['spaceId']}/rules/stage-planner-v1/managed-runs/{storage['runId']}"


def targets(row):
    return index(row["targets"], ("target", "revision"), "destination")


def check_ready(data, ready):
    plan, storage, signed = data["runtimePlan"], data["approval"], data["signed"]
    decision = signed["atDecision"]
    temp = data["activation"]["scenario"] == "REALTIME"
    timed = data["validity"]
    require(
        signed["result"] == signed["operation"] == "START" and not decision["interrupted"]
        and signed["requestId"] == "prepare" and signed["requestedVersion"] == plan["version"]
        and plan["operationId"] == storage["runId"] == data["activation"]["operationId"]
        and plan["version"] == decision["activeVersion"] == data["activation"]["version"]
        and plan["planFingerprint"] == storage["planFingerprint"]
        and storage["spaceId"] == data["snapshot"]["ref"]["spaceId"]
        and storage["resident"] is True and storage["maxRecords"] == 17
        and (storage["subscriber"] is None) == temp
        and timed == ("validitySourceKey" in storage) and (not timed or temp)
        and storage["endOffsetExclusive"] == (50 if timed else 67)
        and storage["sourcePartition"] == storage["startOffset"] == ready["nextOffset"] == 0,
        "wrong resident approval",
    )
    require(
        ready["phase"] == "READY" and ready["generation"] == 1 and ready["emptyPolls"] > 0
        and instant(ready["readyAt"]) and ready["readyAt"] <= ready["observed"]
        and targets(ready).keys() == ({("A", "7")} if temp else {("A", "7"), ("dp", "7")})
        and all(r["confirmed"] == r["inFlight"] == r["backlog"] == 0 for r in ready["targets"]),
        "not ready for original source",
    )
    if not temp:
        require(ready["point"]["initial"] == "MISSING" and ready["point"]["position"] == 0, "dp cut")
    digest(ready["request"]["value"])
    origins = index(decision["origins"], ("stage", "partition"), "origin")
    require(len(origins) == len(plan["stages"]) == len(ready["stages"]) > 0
            and origins.keys() == {(s["stageId"], "p0") for s in plan["stages"]}, "missing original stage")
    for row in ready["stages"]:
        head = row["head"]
        part = {k: v["value"] for k, v in head["partition"].items()}
        origin = origins.pop((part["stageId"], part["partitionId"]), None)
        require(
            origin and origin["inheritedSequence"] == "0" and int(origin["epoch"]) > 0
            and part["spaceId"] == storage["spaceId"] and part["runScope"] == storage["runId"]
            and part["version"] == plan["version"] and head["commitSeq"] == row["next"] == 0,
            "wrong original stage",
        )


def check_ready_logs(data):
    # 第二代就绪后可能马上清理积压。用 Worker 开始推进之前的原头对照首代停稳头。
    lines = [line for line in data["timing"] if line.startswith("resident-ready ")]
    cuts = [(data["ready"], data["ready"])]
    if data["mode"] == "fault":
        cuts.append((data["restored"], data["stopped"]))
    for line, (view, cut) in zip(lines, cuts, strict=True):
        text, _, heads = line.partition(" heads=")
        fields = dict(re.findall(r"(\w+)=([^ ]+)", text))
        expected = []
        for row in cut["stages"]:
            head = row["head"]
            part = head["partition"]
            expected.append([part["stageId"]["value"], part["partitionId"]["value"], head["commitSeq"],
                             head["frameDigest"]["value"], row["next"]])
        require(
            fields["request"] == view["request"]["value"]
            and int(fields["generation"]) == view["generation"] and int(fields["sourcePartition"]) == 0
            and int(fields["at"]) == view["readyAt"] and int(fields["next"]) == cut["nextOffset"]
            and sorted(json.loads(heads)) == sorted(expected),
            "changed ready prefix",
        )


def check_session(data):
    """每代只认一个原请求，里程碑必须来自该代 GET。只在停稳后允许重开。"""
    fault, timed = data["mode"] == "fault", data["validity"]
    expected = [CHANNEL] + ([CHANNEL + "/quiesce/1", CHANNEL + "/reopen/1"] if fault else [])
    negatives = [
        ("GET", CHANNEL, 404, {"CHANNEL_NOT_OBSERVED"}),
        ("POST", CHANNEL, 403, {"FORBIDDEN"}),
        ("POST", "/channel", 409, {"CHANNEL_APPROVAL_REQUIRED"}),
        ("POST", "/channel/segments/1", 409, {"CHANNEL_APPROVAL_REQUIRED"}),
    ]
    if timed:
        negatives.append(("GET", VALIDITY, 403, {"FORBIDDEN"}))
    if fault:
        negatives.append(("POST", CHANNEL + "/quiesce/1", 409, {"CHANNEL_GENERATION_CONFLICT"}))
    negatives.append(("POST", CHANNEL + ("/reopen/2" if fault else "/reopen/1"), 409, REVOKED))
    if timed:
        negatives.append(("GET", VALIDITY, 409, REVOKED))

    calls, views = data["requests"], data["views"]
    require([r["expected"] for r in calls[:5]] == [404, 403, 409, 409, 200]
            and calls[4]["method"] == "POST", "missing preflight")
    milestones = ["ready"] + (["blocked", "stopped", "restored"] if fault else []) + ["final"]
    next_view, previous, generation = 0, 0, 1
    requests = {}
    for i, call in enumerate(calls):
        method, path, status = call["method"], call["path"], call["status"]
        require(previous <= call["startNs"] <= call["finishNs"], "request clock")
        previous = call["finishNs"]
        if call["expected"] != 200:
            require(negatives and status == call["expected"] and "view" not in call, "missing rejection")
            verb, url, code, reasons = negatives.pop(0)
            require((method, path, status) == (verb, url, code) and call["code"] in reasons, "wrong rejection")
            if reasons == REVOKED:
                require(not milestones, "early revoke")
            continue
        if method == "POST":
            require(expected and path == expected.pop(0), "extra write")
            if path.endswith("/quiesce/1"):
                require(milestones[0] == "stopped", "early quiesce")
            if path.endswith("/reopen/1"):
                require(milestones[0] == "restored", "unstable restart")
                generation = 2
        else:
            require(method == "GET" and path in ([CHANNEL, VALIDITY] if timed else [CHANNEL]), "foreign read")
        if status != 200:
            require(
                (status == 503 and call["code"] in UNKNOWN or status is None and call.get("connection"))
                and "view" not in call and i + 1 < len(calls) and calls[i + 1]["method"] == "GET"
                and calls[i + 1]["path"] == (VALIDITY if path == VALIDITY else CHANNEL),
                "unknown requires original GET",
            )
            continue
        if path == VALIDITY:
            continue
        require(call["view"] == next_view, "missing or repeated view")
        view = views[next_view]
        next_view += 1
        request = digest(view["request"]["value"])
        require(
            view["generation"] == generation and view["phase"] != "FAILED"
            and requests.setdefault(generation, request) == request and len(set(requests.values())) == generation,
            "generation or request changed",
        )
        if method == "GET" and milestones and view == data[milestones[0]]:
            milestones.pop(0)
    require(not (expected or negatives or milestones) and next_view == len(views), "incomplete resident history")
    if fault:
        blocked, stopped, restored = (data[k] for k in ("blocked", "stopped", "restored"))
        require(
            (blocked["phase"], stopped["phase"], restored["phase"]) == ("READY", "STOPPED", "READY")
            and blocked["generation"] == stopped["generation"] == 1 and restored["generation"] == 2
            and blocked["nextOffset"] == stopped["nextOffset"] == restored["nextOffset"]
            and all(t["active"] == 0 for t in stopped["targets"])
            and targets(blocked)["A", "7"]["blocked"]
            and all(targets(v)["A", "7"]["unknown"] == 1 for v in (blocked, stopped, restored)),
            "lost blocked prefix",
        )
        if data["approval"]["subscriber"] is not None:
            require(targets(blocked)["dp", "7"]["confirmed"] >= 2, "other target not advancing")
    end = data["final"]
    require(end["phase"] == "COMPLETED" and end["generation"] == generation
            and end["nextOffset"] == data["approval"]["endOffsetExclusive"]
            and targets(end).keys() == targets(data["ready"]).keys()
            and all(t["confirmed"] == len(data["expected"]) and t["backlog"] == t["inFlight"] == 0
                    for t in end["targets"]), "not drained")


def check_managed(data, routes):
    """原授权、受管操作、撤权分开核查。拒绝须有正确业务码，网关缺失或上游错位仍失败。"""
    base = managed_path(data["approval"])
    prepare, revoke = "/commands/prepare", "/commands/revoke"
    grants = data["managed"]
    expected = [("POST", prepare), ("GET", prepare), ("GET", "")]
    if data["validity"]:
        expected.append(("GET", prepare))
    expected += [("POST", revoke), ("GET", revoke), ("GET", ""), ("GET", prepare)]
    require([(r["method"], r["path"]) for r in grants] == expected
            and all(r["status"] == 200 for r in grants)
            and all(r["reply"] == data["signed"] for r in grants if r["path"] == prepare)
            and grants[2]["reply"]["origins"] == data["signed"]["atDecision"]["origins"]
            and not grants[2]["reply"]["interrupted"] and grants[-2]["reply"]["interrupted"]
            and grants[-4]["reply"] == grants[-3]["reply"]
            and grants[-4]["reply"]["result"] == data["revoked"] == "INTERRUPTED", "grant or revoke")
    channels = [r for r in routes if "/managed-runs/" in r[1]]
    # 后端请求索引只计通道调用。授权复查在末次读钟前，撤权后才做反向断言。
    ordered = list(data["requests"])
    if data["validity"]:
        ordered.insert(data["gate"][1]["request"], grants[3])
    tail = 2 if data["validity"] else 1
    ordered = grants[:3] + ordered[:-tail] + grants[-4:-2] + ordered[-tail:] + grants[-2:]
    require(channels == [[r["method"], base + r["path"], str(r["status"]), str(r["status"])]
                         for r in ordered], "gateway managed route")


def check_moves(rows, events, raw):
    """以目标实际原子移动区间为准。接收文件首次可见区间和 Worker 确认时间各自保留。"""
    expected = [(row, op) for row in rows if row["target"] == "A" for op in row["actions"]]
    for event, (row, op) in zip(events, expected, strict=True):
        outcome = "MOVE" if op["operation"] == "SEND" else "FOUND" if op["finding"] == "CONFIRMED" else "BLOCKED"
        payload = raw["received"][row["effect"]]["payload"]
        require(
            event["outcome"] == outcome and event["target"] == "A" and event["effect"] == row["effect"]
            and event["attempt"] == row["attempt"]
            and event["payloadDigest"] == "sha256:" + sha256(payload.encode()).hexdigest(),
            "receiver action mismatch",
        )
        if outcome == "MOVE":
            row["moveMs"] = [event["beforeMoveMs"], event["afterMoveMs"]]


def check_expiry(data, expiry):
    # 业务截止由两泵最后一次 SAMPLE 决定。已落账的日志、有效期响应和当前态各自举证。
    anchor = data["anchorMs"]
    source = data["source"]
    due = anchor + 135000
    require(
        data["gate"][1]["finish"][0] < anchor <= data["schedule"][0]["sentMillis"]
        and [(offset, row["deviceId"], row["timestamp"]) for offset, _, row in source[48:50]]
        == [(48, "D101", anchor + 120000), (49, "D102", anchor + 120000)]
        and data["liveRead"]["finish"][0] < due == data["liveRead"]["report"]["progress"]["nextDueMs"],
        "wrong business cutoff",
    )
    after = data["expiryRead"]["report"]
    progress = after["progress"]
    require(
        expiry == after["lastExpiry"] and expiry["state"] == "UNKNOWN" and expiry["dueMs"] == due
        and due <= expiry["wakeMs"] <= progress["wakeMs"] <= progress["submitMs"] <= progress["confirmedMs"]
        and after["validity"]["throughMs"] >= due
        and progress["generation"] == data["final"]["generation"]
        and progress["expiries"] == 1 and progress["valid"] == 0 and progress["nextOffset"] == 50,
        "missing or early terminal expiry",
    )


def check_costs(data):
    """只对成功轮要求完整关账。计算和交付是并行线程，各自的耗时不相加。"""
    planning = data["planningTimings"]
    require(planning == sorted(planning, key=lambda row: row["at"]), "planning order")
    required = {
        "sampling-plan": ("draftDiscover", "draftResolve", "draftUs", "expandedPairs", "expandedUs"),
        "sampling-ready": ("graphAndPackagesUs", "sessionUs"),
        "sampling-recheck": ("readUs", "validationUs", "unpackAndPlanUs"),
    }
    require({r["kind"] for r in planning} == required.keys(), "missing planning evidence")
    plan = data["runtimePlan"]
    phases = set()
    for row in planning:
        require(row["at"] and all(row.get(k, "").isdecimal() for k in required[row["kind"]]), "planning cost")
        if row["kind"] == "sampling-plan":
            require((row["revision"], row["plan"]) == (str(plan["graphRevision"]), plan["planFingerprint"]),
                    "foreign planning result")
        if row["kind"] == "sampling-recheck":
            require(row["source"] in ("ISOLATED", "REUSED")
                    and all(row.get(k) for k in ("approval", "node", "discovery", "content")), "recheck evidence")
            phases.add(row["phase"])
    # 仅审核过的固定包记录重验。不把各服务分散的节点记录拼成一次完整规划。
    require(phases == {"DISCOVER", "RESOLVE"}, "missing recheck phase")

    generations = [data["ready"]] + ([data["restored"]] if data["mode"] == "fault" else [])
    lanes = {}
    for view in generations:
        identity = (view["request"]["value"], view["generation"])
        lanes[identity] = {("compute",)} | {("delivery", *key) for key in targets(view)}
    stages = {stage["stageId"] for stage in plan["stages"]}
    for line in data["timing"]:
        require(not line.startswith("RESIDENT_FAILED "), "worker failure")
        if not line.startswith("resident-cost "):
            continue
        fields = dict(re.findall(r"(\w+)=([^ ]+)", line))
        identity = (fields["request"], int(fields["generation"]))
        key = (fields["lane"],)
        if fields["lane"] == "delivery":
            require(fields["partition"] == "p0" and fields["stage"] in stages, "cost stage")
            key += (fields["target"], fields["revision"])
        require(
            key in lanes.get(identity, ()) and fields["sourcePartition"] == "0"
            and all(fields[k].isdecimal() for k in ("elapsedUs", "calls", "callbackUs")),
            "foreign or repeated resident cost",
        )
        lanes[identity].remove(key)
    require(not any(lanes.values()), "missing resident cost")


def replay(folder, save_ledger=False):
    folder = folder.resolve(strict=True)
    require(folder.is_relative_to(PLATFORM / "target"), "private target required")

    def read(name):
        return json.loads((folder / name).read_bytes())

    data = read("resident.json")
    ledger = {}
    try:
        raw = read("resident.private.json")
        audit_resident.audit(data, raw, ledger)
        require("failure" not in data and not any(k.endswith("Failure") for k in data), "failed resident round")
        mode, scenario = data["directoryMode"], data["activation"]["scenario"]
        require(mode in ("local", "hybrid") and scenario in ("PRESSURE", "REALTIME")
                and data["mode"] in ("normal", "fault"), "foreign scenario")
        trace = read("trace.json")
        require(trace["round"] == data["round"] and trace["aligned"] and trace["settled"], "publication proxy")
        require(data["browser"]["space"] == data["approval"]["spaceId"]
                and all(data["services"][name] == data["gateway"]["artifacts"][name + "-service-0.1.0-SNAPSHOT.jar"]
                        for name in ("control", "worker", "workbench", "package")), "deployment drift")
        _, _, routes = proxy_identity(data, mode, scenario, data["approval"]["runId"])
        observed = [line.split()[1:] for line in (folder / "routes.log").read_text().splitlines() if " /api/" in line]
        require(observed and routes[-len(observed):] == observed, "route evidence changed")
        check_ready(data, data["ready"])
        check_session(data)
        check_ready_logs(data)
        check_costs(data)
        check_managed(data, routes)
        if data["validity"]:
            check_expiry(data, ledger["expiry"])
        check_moves(ledger["rows"], read_events(folder), raw)
        ledger["reconciled"] = True
    except Exception as error:
        ledger["failure"] = type(error).__name__
        if "timedHttp" in ledger:
            ledger["timedHttp"] = audit_resident.timed_http(ledger["rows"])
        raise
    finally:
        # 只用后端从完整原报建立的分母。未取齐时不按已见目标、计数或计划推造行。
        rows = ledger.get("rows", [])
        groups = {k: [r for r in rows if r["target"] == k] for k in sorted({r["target"] for r in rows})}
        ledger["metrics"] = {k: audit_resident.metric(group) for k, group in groups.items()}
        ledger["gaps"] = {k: audit_resident.gaps(group, ledger["source"]) for k, group in groups.items()}
        if save_ledger:
            with (folder / "proxy-ledger.json").open("x", encoding="utf8") as output:
                json.dump(ledger, output, indent=2, ensure_ascii=False)
    return {k: ledger[k] for k in ("reconciled", "layout", "metrics", "gaps", "timedHttp", "expiry") if k in ledger}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--save-ledger", action="store_true", help="仅补算尚无 proxy-ledger.json 的独占原件目录")
    args = parser.parse_args()
    print(json.dumps(replay(args.folder, args.save_ledger)))
