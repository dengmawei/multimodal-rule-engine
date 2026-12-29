"""从独立格原件生成矩阵。运行与审计都可复算，审计格永远不给出外部交付通过。"""

import csv
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[3] / "docs/managed-services"))
from reconcile import require, verify
from reconcile_assembly import audit
from reconcile_assembly import parent as verify_parent

EXPECTED = {
    "PRESSURE": (
        2,
        {"values": [0.7, 0.8], "httpPuts": 2, "originalGets": 1, "subscribed": 2, "sourceOffsets": [0, 1]},
    ),
    "REALTIME": (
        4,
        {
            "values": [25, 30, 35],
            "httpPuts": 3,
            "originalGets": 1,
            "subscribed": None,
            "sourceOffsets": [0, 1, 2, 3],
        },
    ),
    "WINDOW": (4, {"mean": 26, "late": 1}),
    "ALARM": (15, {"triggered": 110, "recovered": 200, "transitions": 2, "distinctObjects": None}),
    "METER": (4, {"deltaKwh": 110, "timelySettlement": True}),
}


def observations(data, control):
    # 不用最终进度补齐历史空白。服务采样时刻和测试机读取时刻只在本机联调时可对照。
    channel = data["channel"]
    curve = data["curve"]
    url = control + "/runs/" + data["runtimePlan"]["operationId"] + "/progress"
    statuses = [int(s) for m, path, s, _ in data["gateway"]["routes"] if m == "GET" and path == url]
    require(curve and [p["status"] for p in curve] == statuses, "progress sample missing")
    rows = [r["progress"] for r in data["progress"]["items"]]
    commits = {r["window"]["context"]["nodeId"]: r["compute"]["committed"] for r in rows}
    totals = {t["targetId"]: t["confirmed"] for r in rows for t in r["targets"]}
    previous = 0
    for point in curve:
        at = point["at"]
        require(at >= previous, "progress clock")
        previous = at
        if point["status"] == 404:
            require(set(point) == {"at", "status"}, "progress invented")
        else:
            require(point["status"] == 200, "progress rejected")
            for node, value in point["committed"].items():
                require(node in commits and 0 <= value <= commits[node], "progress commit")
            for target, (confirmed, pending, age) in point["targets"].items():
                require(
                    target in totals
                    and 0 <= confirmed <= totals[target]
                    and 0 <= pending <= totals[target]
                    and (age is None or age >= 0),
                    "progress target",
                )
        phase = "before" if at < channel["started"] else "after" if at > channel["observed"] else "inside"
        yield [
            data["round"],
            at,
            at - channel["started"],
            phase,
            point["status"],
            *(
                point.get("committed", {}).get(key)
                for key in ("source", "join", "calc", "stats", "out0", "out1")
            ),
            *(v for key in ("A", "dp") for v in point.get("targets", {}).get(key, [None] * 3)),
        ]


def proxy_identity(data, mode, scenario, run):
    """两种通道共享用户、修订、目录和浏览器原命令断言。"""
    plan = data["runtimePlan"]
    catalog, gateway, browser = data["catalog"], data["gateway"], data["browser"]
    require(catalog["mode"] == mode and catalog["version"] == "7", "wrong scenario or mode")
    require(
        gateway["actor"] == "reviewer"
        and browser["chrome"]
        and browser["operationId"] == plan["operationId"]
        and browser["version"] == plan["version"],
        "wrong reviewer or run",
    )
    require(
        [
            (r["action"], r["requestId"], r["phase"], r["instance"], r["effectiveOperation"])
            for r in browser["receipts"]
        ]
        == [
            ("PUBLISH", "publish", "CONFIRMED", "IDLE", None),
            ("START", "start", "CONFIRMED", "RUNNING", run),
        ]
        and all(
            r[k] == plan[k]
            for r in browser["receipts"]
            for k in ("graphId", "graphRevision", "planFingerprint")
        ),
        "wrong original",
    )
    for original in browser["receipts"]:
        require(all(original[k] == v for k, v in data[original["requestId"]].items()), "original mismatch")
    graph = plan["graphId"]
    control = "/api/control/spaces/" + browser["space"]
    release = (
        "/api/workbench/spaces/"
        + browser["space"]
        + "/graphs/"
        + graph
        + "/revisions/"
        + plan["graphRevision"]
    )
    routes = gateway["routes"]
    require(
        all(
            status == upstream
            and (status in ("200", "201", "403", "404", "409") or path.startswith("/v1/") and status == "503")
            for _, path, status, upstream in routes
        ),
        "proxy status",
    )
    require(
        [status for _, url, status, _ in routes if url == release + "/scenario-publication"]
        == ["403", "200", "200", "200"],
        "missing approval or browser check",
    )
    require(
        [
            code
            for method, url, code, _ in routes
            if method == "POST" and url == control + "/point-rules/" + graph + "/commands"
        ]
        == ["200", "200"]
        and ["POST", control + "/acquisition/registrations", "200", "200"] in routes,
        "missing proxy write",
    )
    for action in ("publish", "start"):
        require(
            routes.count(["GET", control + "/point-rules/" + graph + "/commands/" + action, "200", "200"])
            == 2,
            "missing browser original",
        )
    reads = catalog["reads"]
    require(
        [int(code) for verb, url, code, _ in routes if url.startswith("/v1/") and verb == "GET"]
        == [code for _, code in reads],
        "directory audit",
    )
    pages = 3 if scenario in ("WINDOW", "ALARM", "METER") else 2
    require(
        reads
        == (
            []
            if mode == "local"
            else [[1, 200], [2, 503], [2, 503]] + [[p, 200] for p in range(1, pages + 1)]
        ),
        "wrong directory",
    )
    return graph, control, routes


def cell(data, mode, scenario, samples=None):
    summary = verify(data)
    plan, parent = data["runtimePlan"], data["parent"]
    catalog, browser = data["catalog"], data["browser"]
    count, expected = EXPECTED[scenario]
    require(summary["scenario"] == scenario, "wrong scenario or mode")
    require(parent["actions"] == ["STOP"] and parent["managedRevision"] == "2", "wrong revocation")
    verify_parent(parent, plan)
    contexts = [item["progress"]["window"]["context"] for item in data["progress"]["items"]]
    require(
        all(
            c["sourceId"] == catalog["sourceInstanceId"] and c["graph"]["spaceId"] == browser["space"]
            for c in contexts
        ),
        "foreign source",
    )
    graph, control, routes = proxy_identity(data, mode, scenario, summary["run"])
    channel = data["channel"]
    delivery = scenario in ("PRESSURE", "REALTIME")
    require(
        [
            (m, status)
            for m, url, status, _ in routes
            if url.endswith("/managed-runs/" + summary["run"] + "/channel")
        ]
        == [("POST", "200"), ("GET", "200")] + ([("POST", "409")] if delivery else []),
        "wrong channel history",
    )
    require(
        channel["nextOffset"] == count and all(data["verified"][k] == v for k, v in expected.items()),
        "wrong business result",
    )
    if delivery:
        points = list(observations(data, control))
        if samples is not None:
            samples.extend([[mode, scenario] + row for row in points])
        require(
            set(summary["targetElapsedNanos"]) == ({"A", "dp"} if scenario == "PRESSURE" else {"A"})
            and [row["offset"] for row in data["input"]] == list(range(count)),
            "wrong target or offsets",
        )
        if scenario == "PRESSURE":
            require(list(map(float, channel["values"])) == expected["values"], "subscription mismatch")
    else:
        audit("meter_timely" if scenario == "METER" else scenario.lower(), data)
        require(
            not summary["targetElapsedNanos"] and data["verified"]["deliveryVerified"] is False,
            "audit is not delivery",
        )
    return {
        "mode": mode,
        "scenario": scenario,
        "round": data["round"],
        "graph": graph,
        "revision": plan["graphRevision"],
        "run": summary["run"],
        "commits": summary["commits"],
        "result": data["verified"],
        "terminal": "HTTP+POINT" if scenario == "PRESSURE" else "HTTP" if scenario == "REALTIME" else "AUDIT",
    }


def matrix(folder, samples=None):
    rows, artifacts = [], None
    sources = set()
    for mode in ("local", "hybrid"):
        for scenario in EXPECTED:
            data = json.loads((folder / f"{mode}-{scenario}.json").read_bytes())
            row = cell(data, mode, scenario, samples)
            current = data["gateway"]["artifacts"]
            services = {
                f"{name}-service-0.1.0-SNAPSHOT.jar" for name in ("package", "workbench", "control", "worker")
            }
            require(
                services <= current.keys()
                and len(current) >= 7
                and all(re.fullmatch("[0-9a-f]{64}", v) for v in current.values())
                and (artifacts is None or artifacts == current),
                "mixed builds",
            )
            artifacts = current
            source = data["catalog"]["sourceInstanceId"]
            require(
                source not in sources
                and all(row[key] != prior[key] for prior in rows for key in ("graph", "round", "run")),
                "reused evidence",
            )
            sources.add(source)
            rows.append(row)
    return rows


if __name__ == "__main__":
    samples = []
    print(json.dumps(matrix(Path(sys.argv[1]), samples), ensure_ascii=False, indent=2))
    if len(sys.argv) == 3:
        with Path(sys.argv[2]).open("x", newline="", encoding="utf8") as stream:
            writer = csv.writer(stream, lineterminator="\n")
            writer.writerow(
                [
                    "mode",
                    "scenario",
                    "round",
                    "atMs",
                    "relativeMs",
                    "phase",
                    "status",
                    "source",
                    "join",
                    "calc",
                    "stats",
                    "out0",
                    "out1",
                    "confirmedA",
                    "pendingA",
                    "oldestMsA",
                    "confirmedDp",
                    "pendingDp",
                    "oldestMsDp",
                ]
            )
            writer.writerows(samples)
