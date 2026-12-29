"""仅汇总旧六路径在本轮私有目录中的当版运行。原件保留在本机，不复制页面或登录材料。"""

import hashlib
import json
import sys
from collections import Counter
from pathlib import Path

from check import require

CHAINS = {
    "batch": ["F1", "F2"],
    "transfer": ["F3"],
    "subscriptions": ["F4"],
    "diagnosis": ["F5", "F6"],
}


def digest(file):
    return hashlib.sha256(file.read_bytes()).hexdigest()


def summary(root, mode, chain, manifest):
    folder = root / mode / chain

    def read(name):
        return json.loads((folder / (name + ".json")).read_bytes())

    # round 在服务退出、制品复核和全量代理状态校验后才由旧驱动写出。
    result = read("round")
    directory = read("directory")
    require(result["chain"] == chain and result["mode"] == directory["mode"] == mode, "wrong mode")
    require(read("manifest") == manifest, "changed candidate")
    sessions = directory["sessions"]
    require(
        [(s["role"], [row[-1] for row in s["writes"]]) for s in sessions]
        == [("reader", [403]), ("writer", [200])],
        "wrong permission",
    )
    codes = [[row[-1] for row in s["external"]] for s in sessions]
    require(
        codes == ([[], []] if mode == "local" else [[200, 503, 503, 200, 200, 200], [200] * 6]), "wrong retry"
    )
    routes = [line.split() for line in (folder / "proxy.log").read_text().splitlines()]
    require(routes and all(r[-1] == r[-2] for r in routes), "proxy failure")
    files = sorted(f for f in folder.iterdir() if f.suffix in (".json", ".jsonl", ".log", ".webm"))
    require(all(f.stat().st_size for f in files), "empty evidence")
    if chain == "batch":
        scope, batch, draft = read("scope"), read("batch"), read("draft")
        require(
            len(directory["points"]) == 198
            and scope["excluded"] == ["P062"]
            and len(scope["members"]) == 99
            and batch["counts"] == [60, 39],
            "wrong groups",
        )
        # 独立算子只使用本轮登记的流，不把受控时钟下的确认当作正式发布。
        replay = read("operators")
        pending, confirmed = replay["answers"]
        require(
            replay["source"] == "controlled-clock+kafka+http"
            and replay["round"] == result["facts"]["round"]
            and all(
                replay["result"]["stream"][key]["value"] == value
                for key, value in directory["stream"]["ref"].items()
            )
            and pending["state"] == "UNKNOWN"
            and confirmed == pending | {"state": "ACKNOWLEDGED", "receiptId": "saved-B-1"},
            "wrong operator replay",
        )
        proof = {
            "graph": draft["graphId"],
            "controlledAttempt": pending["attemptId"],
            "controlledReceipt": confirmed["receiptId"],
            "revision": draft["revision"],
            "excluded": scope["excluded"],
            "counts": batch["counts"],
        }
    elif chain == "subscriptions":
        detail = read("browser")["assets"]["detail"]
        point = detail["point"]["businessPointId"]
        activity = detail["activity"]
        require(
            point == "P101.dp"
            and detail["bindingRevision"] == "7"
            and all(str(activity[key]) == "2" for key in ("epoch", "sequence", "position")),
            "wrong takeover",
        )
        proof = {
            "point": point,
            "binding": detail["bindingRevision"],
            "event": activity["eventId"],
            "position": activity["position"],
            "epoch": activity["epoch"],
            "sequence": activity["sequence"],
        }
    elif chain == "diagnosis":
        journal, browser = read("journal"), read("browser")
        require(
            browser["UNKNOWN"]["eventId"] == journal["eventId"]
            and browser["UNKNOWN"]["delivery"] == "UNKNOWN"
            and journal["failure"]["reason"] == "EVENT_TIME_REGRESSION",
            "wrong diagnostic event",
        )
        proof = {
            "event": journal["eventId"],
            "attempt": journal["attemptId"],
            "receipt": browser["receiptId"],
            "failure": journal["failure"]["reason"],
        }
    else:
        switch, reverse = read("transfer-switch"), read("transfer-reverse")
        (activation,) = switch["commands"]
        if (folder / "trace.json").exists():
            from proxy_evidence import key

            trace = read("trace")
            path = "/api/control/spaces/" + directory["stream"]["ref"]["spaceId"] + "/runs/"
            command = key(
                path + activation["receipt"]["operationId"] + "/commands", activation["receipt"]["requestId"]
            )
            records = [r for r in trace["exchanges"] if r["key"] == command]
            require(
                trace["aligned"]
                and trace["settled"]
                and trace["round"] == result["facts"]["round"]
                and activation["lookup"] == "identical"
                and "replay" not in activation
                and [r["method"] for r in records].count("POST") == 1
                and any(
                    r["stage"] == "transfer-switch-original" and r["outcome"] == "CONFIRMED" for r in records
                ),
                "missing original lookup",
            )
        else:
            require(activation["replay"] == "identical", "missing historical replay")
        require(
            activation["lose"]
            and activation["writes"] == 1
            and activation["receipt"]["phase"] == "CONFIRMED"
            and switch["after"]["run"]["version"] == "V4"
            and reverse["after"]["run"]["version"] == "V3"
            and reverse["after"]["transfer"]["nextPosition"] == "5",
            "wrong rollback",
        )
        proof = {
            "request": activation["receipt"]["requestId"],
            "fromVersion": switch["after"]["run"]["version"],
            "toVersion": reverse["after"]["run"]["version"],
            "nextPosition": reverse["after"]["transfer"]["nextPosition"],
        }
    return {
        "mode": mode,
        "chain": chain,
        "paths": CHAINS[chain],
        "round": result["facts"]["round"],
        "started": result["started"],
        "finished": result["finished"],
        "stream": directory["stream"]["ref"],
        "points": len(directory["points"]),
        "proof": proof,
        "directoryReads": codes,
        "proxyStatuses": dict(sorted(Counter(r[-1] for r in routes).items())),
        "sha256": {f.name: digest(f) for f in files},
    }


def collect(root, evidence):
    base = json.loads((root / "local/batch/manifest.json").read_bytes())
    artifacts = json.loads((evidence / "local-PRESSURE.json").read_bytes())["gateway"]["artifacts"]
    # 绑定十格中相同四个服务和页面入口，旧链另要求所有页面资源摘要一致。
    keys = {Path(k).name: v for k, v in base.items() if k.endswith((".jar", "/index.html"))}
    require(len(keys) == 5 and all(artifacts[k] == v for k, v in keys.items()), "foreign build")
    runs = [summary(root, mode, chain, base) for mode in ("local", "hybrid") for chain in CHAINS]
    require(
        len({r["round"] for r in runs}) == len({r["stream"]["sourceInstanceId"] for r in runs}) == 8,
        "reused deployment",
    )
    return runs


if __name__ == "__main__":
    raw, evidence = map(Path, sys.argv[1:])
    entries = collect(raw, evidence)
    with (evidence / "legacy.json").open("x", encoding="utf8", newline="\n") as stream:
        stream.write(json.dumps(entries, ensure_ascii=False, indent=2) + "\n")
