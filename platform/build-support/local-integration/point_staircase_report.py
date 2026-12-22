"""只读逐笔核账，重建取数、提交、交付与排空曲线。"""
import argparse
from bisect import bisect_left
import csv
from datetime import datetime
import gzip
import io
import json
from pathlib import Path

from fixture import check, digest
from point_accounts import reconcile_entries
from point_load import message
from point_load_report import latency
from point_staircase import BASE, PLAN, SHORT_PLAN, SECOND


def backlog(row):
    _, broker, taken, committed, _, ack = row
    return broker-taken, taken-committed, max(0, committed-1)-ack


def timeline(proof):
    # 按日志原顺序复核每次轮询可见的前缀。首帧缺员，没有对应的交付时间。
    size = len(proof["records"])
    entries = proof["entries"]
    check(len(entries) == 3*size-1 and entries[0]["grant"], "unexpected journal")
    events = []
    for entry in entries[1:]:
        if entry["candidate"]:
            events.append(3)
        else:
            events.append(4 if entry["delivery"]["reply"] is None else 5)

    times = [[sent, broker] for sent, broker in proof["producer"]]
    check(len(times) == size, "wrong producer count")
    previous = [0]*6
    cursor = batch = 0
    for row in proof["samples"]:
        stamp, broker, taken, commit, reserve, ack = row
        check(all(a <= b for a, b in zip(previous, row)) and stamp > previous[0]
              and 0 <= ack <= reserve <= max(0, commit-1) and commit <= taken <= broker <= size
              and broker and times[broker-1][1] <= stamp and (broker == size or stamp <= times[broker][0]),
              "inconsistent samples")
        observed = previous[2]
        while observed < taken:
            at, first, count = proof["batches"][batch]
            check((at, first) == (stamp, observed) and 0 < count <= proof["batch"], "wrong intake batch")
            observed += count
            batch += 1
        check(observed == taken, "partial intake batch")
        for i in range(previous[2], taken):
            times[i].append(stamp)

        counts = previous.copy()
        while cursor < commit + reserve + ack:
            column = events[cursor]
            index = counts[column] + int(column >= 4)
            check(len(times[index]) == column, "wrong journal order")
            times[index].append(stamp)
            counts[column] += 1
            cursor += 1
        check(counts[3:] == row[3:], "sample differs from journal prefix")
        previous = row
    check(batch == len(proof["batches"]) and cursor == len(events)
          and previous[1:] == [size, size, size, size-1, size-1], "unreconciled tail")
    return times


def period_metrics(batch, period, rows, times):
    name, rate, seconds = period["name"], period["rate"], period["seconds"]
    start, first, drain = period["start"], period["first"], period["drained"]
    end = first + seconds*rate
    cutoff = start + seconds*SECOND
    check(rows[0][0] >= start and cutoff <= drain <= cutoff + 600*SECOND and rows[-1][0] == drain
          and rows[-1][1:] == [end, end, end, end-1, end-1], "invalid drain")
    inputs = times[first:end]
    outputs = times[max(first, 1):end]
    for i, t in enumerate(inputs):
        check(start + i*SECOND//rate <= t[0] <= t[1] <= t[2] <= t[3] <= drain, "invalid input time")
    received = (len(inputs)-1)*SECOND/(inputs[-1][1]-inputs[0][1])
    check(abs(received/rate-1) <= .01, "missed input rate")

    stamps = [row[0] for row in rows]
    curve = []
    # 各段从零计数，计划窗口左闭右开，排空后的最后一点单列。
    for elapsed in range(10, seconds+1, 10):
        boundary = start + elapsed*SECOND
        index = bisect_left(stamps, boundary)
        check(index and rows[index-1][1] == first+elapsed*rate, "missed input window")
        curve.append(("load", elapsed, rows[index-1]))
    for elapsed in range(seconds+10, (drain-start)//SECOND+1, 10):
        curve.append(("drain", elapsed, rows[bisect_left(stamps, start + elapsed*SECOND)-1]))
    curve.append(("empty", round((drain-start)/SECOND, 6), rows[-1]))
    origin = [first]*3 + [max(0, first-1)]*2
    points = [[batch, name, stage, elapsed, row[0]-start, *[n-base for n, base in zip(row[1:], origin)],
               *backlog(row)] for stage, elapsed, row in curve]
    last = points[seconds//10-1]
    # 直接用三个分段差值复算，独立于在线停档逻辑。
    growth = sum(last[-3:]) - (sum(points[seconds//10-3][-3:]) if seconds >= 30 else 0)
    peak = [max(values) for values in zip(*(backlog(row) for row in rows))]
    delays = {"sendBroker": (0, 1), "brokerIntake": (1, 2), "intakeCommit": (2, 3),
              "commitReserve": (3, 4), "reserveAck": (4, 5), "endToEnd": (0, 5)}
    stats = {key: latency([t[b]-t[a] for t in (inputs if b <= 3 else outputs)])
             for key, (a, b) in delays.items()}
    legacy = {}
    if name == "steady":
        # 原 60 秒判据只做对照。十分钟实测出现积压也必须如实出报告。
        violations = [point[3] for point in points if point[2] == "load" and sum(point[-3:]) > 2]
        legacy = dict(checkpointsAboveTwo=len(violations), firstAboveTwoSec=next(iter(violations), None),
                      withinPriorLimits=not violations and max(sum(backlog(row)) for row in rows) <= 5)
    return dict(inputs=len(inputs), confirmations=len(outputs), inputPerSecond=round(received, 3),
                windowCounts=last[5:10], windowPerSecond=[round(n/seconds, 3) for n in last[5:10]],
                endingBacklogs=last[-3:], peakBacklogs=peak, growthLast20s=growth,
                overload=name not in ("warmup", "fault") and growth > rate,
                peakOutstanding=max(sum(backlog(row)) for row in rows),
                maxSampleGapUs=max(b-a for a, b in zip([start]+stamps, stamps)),
                maxSendLagUs=max(t[0]-start-i*SECOND//rate for i, t in enumerate(inputs)),
                latencyUs=stats, drainUs=drain-cutoff, afterLastBrokerUs=drain-inputs[-1][1],
                confirmedPerSecondIncludingDrain=round(len(outputs)*SECOND/(drain-start), 3), **legacy), points


def analyze(proof, batch, plan=PLAN):
    check(proof["profile"] == "staircase" and proof["batch"] == batch, "wrong profile or batch")
    env, snapshot = proof["environment"], proof["snapshot"]
    check(env["privateDirectoryRemoved"] and env["childrenExited"] > 0 and env["mysql"]["version"].startswith("8.0.")
          and len(env["registryLoopback"]) == 2 and min(env["registryLoopback"]) > 0, "invalid environment")
    check(proof["topic"] == "temperature-" + env["round"]
          and proof["sourceInstance"] == snapshot["stream"]["ref"]["sourceInstanceId"]
          and snapshot["ref"]["revision"] == "1" and snapshot["ref"]["groupId"] == "G1"
          and snapshot["members"] == ["P101", "P102"], "wrong snapshot")
    for i, rec in enumerate(proof["records"]):
        check((rec["alias"], rec["raw"]) == (i, message(i)), "input differs from frozen sequence")
    reconcile_entries(proof)
    times = timeline(proof)
    periods, samples = proof["periods"], proof["samples"]
    check((len(plan) if plan == SHORT_PLAN else 3) <= len(periods) <= len(plan), "missing or extra step")
    first = previous = cursor = 0
    metrics, curve = {}, []
    for p, (name, rate, seconds) in zip(periods, plan):
        check((p["name"], p["rate"], p["seconds"], p["first"]) == (name, rate, seconds, first)
              and p["start"] >= previous, "wrong phase")
        first += rate*seconds
        previous = p["drained"]
        begin = cursor
        while cursor < len(samples) and samples[cursor][1] <= first:
            cursor += 1
        metrics[name], points = period_metrics(batch, p, samples[begin:cursor], times)
        curve.extend(points)
        if plan == PLAN and name.startswith("step") and metrics[name]["overload"]:
            check(p == periods[-1], "continued beyond first overloaded step")
    check(first == len(times) and cursor == len(samples) and
          (len(periods) == len(plan) or metrics[periods[-1]["name"]]["overload"]), "incomplete staircase")
    if plan == SHORT_PLAN:
        # 独立从最后一段第三个输入导出应查证的原效果，核对阻塞期间的完整日志前缀。
        fault = proof["fault"]
        offset = periods[-1]["first"] + 2
        original = proof["records"][offset]["delivery"]
        held = fault["held"]
        denied = len(fault["denied"])
        check(periods[-1]["name"] == "fault" and held in samples and
              held[1:] == [first, first, first, offset, offset-1] and
              times[offset][0] <= fault["lost"] <= held[0] <= fault["resume"] <= times[offset][5] and
              fault["effect"] == original["effectId"] and denied >= 2 and
              fault["denied"] == [fault["effect"]] * denied and
              fault["lookups"] == fault["denied"] + [fault["effect"]], "wrong original lookup or recovery")
    return dict(firstOverload=next((n for n, m in metrics.items() if n != "fault" and m["overload"]), None),
                phases=metrics), curve


def verify_start(proof, publish):
    # 工作台启动回执必须对应本轮日志的初始头，不能跨环境借用相同规则的启动记录。
    state = publish["after"]
    run = state["run"]
    release, start = [command["receipt"] for command in publish["commands"]]
    check((release["action"], start["action"]) == ("PUBLISH", "START")
          and release["phase"] == start["phase"] == "CONFIRMED"
          and release["graphId"] == start["graphId"] == state["graphId"] == proof["graph"]
          and state["instance"] == "RUNNING" and run["version"] == "V3"
          and run["id"] == start["effectiveOperation"] == state["operationId"] == proof["operation"]
          and run["planFingerprint"] == release["planFingerprint"] == start["planFingerprint"]
          and run["targets"] == ["A R7"] and run["members"] == proof["snapshot"]["members"]
          and state["transfer"]["commitSeq"] == "0"
          and state["transfer"]["frameDigest"] == proof["entries"][0]["grant"]["inherited"]["frameDigest"]["value"],
          "wrong launch evidence")


def chart(groups):
    """各面板按实测量级标注纵轴，横向比较同一段的检查点。"""
    height = 90 + len(groups)*194
    svg = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1080 {height}" '
           'font-family="Microsoft YaHei, sans-serif" font-size="14" fill="#283b51">',
           '<title>每十秒三段积压与停发后排空</title>',
           '<rect width="100%" height="100%" fill="white"/>']
    colors = ["#1655a3", "#008375", "#bc4819"]
    for x, color, name in zip((100, 265, 430), colors, ("未接管", "计算中", "待交付")):
        svg.append(f'<path stroke="{color}" stroke-width="3" d="M{x} 25h24"/>'
                   f'<text x="{x+32}" y="30">{name}</text>')
    svg.append('<text x="675" y="30">每 10 秒末读 · 灰色为排空期 · 各图纵轴独立</text>')
    for x, title in ((120, "定速 5 条/秒"), (760, "升载 10 条/秒")):
        svg.append(f'<text x="{x}" y="66" font-weight="bold">{title}</text>')
    for index, (label, rows) in enumerate(groups.items()):
        y = 91 + index*194
        svg.append(f'<text x="14" y="{y+55}">批量 {label.split("-")[0]}</text>')
        if "-" in label:
            svg.append(f'<text x="14" y="{y+77}">补测</text>')
        for phase, x, width, tick in (("steady", 120, 560, 120), ("step10", 760, 292, 10)):
            points = [r for r in rows if r[1] == phase]
            if not points:
                continue
            stop = max(r[3] for r in points if r[2] == "load")
            high = max(2, max(max(r[-3:]) for r in points))
            scale = width / points[-1][3]
            svg.append(f'<rect x="{x+stop*scale:.2f}" y="{y}" width="{width-stop*scale:.2f}" '
                       'height="122" fill="#edf0f3"/>')
            for amount in (0, high//2, high):
                v = y + 122*(1-amount/high)
                svg.append(f'<path stroke="#cfd8e0" d="M{x} {v:.2f}h{width}"/>'
                           f'<text x="{x-8}" y="{v+5:.2f}" text-anchor="end">{amount}</text>')
            for second in range(0, int(points[-1][3])+1, tick):
                svg.append(f'<text x="{x+second*scale:.2f}" y="{y+144}" text-anchor="middle">{second}s</text>')
            for col, color in enumerate(colors, -3):
                coords = " ".join(f"{x+r[3]*scale:.2f},{y+122*(1-r[col]/high):.2f}" for r in points)
                svg.append(f'<polyline stroke="{color}" stroke-width="2" fill="none" '
                           f'points="{x},{y+122} {coords}"/>')
    return "\n".join(svg + ["</svg>", ""])


def report(root, write=False, short_commit=None):
    environment = json.loads((root / "environment.json").read_bytes())
    check(environment["commit"] == (short_commit or BASE), "wrong baseline")
    jars = environment["artifacts"]
    for name in ("package-service", "workbench-service", "control-service", "worker-service"):
        check(jars[f"{name}/target/{name}-0.1.0-SNAPSHOT.jar"] == environment["tools"]["sha256"][name],
              "artifact mismatch")
    # Windows 检出可能转换换行，环境清单统一按 UTF-8 LF 核对，原始压缩包按字节核对。
    result = {"environmentSha256": digest((root / "environment.json").read_text(encoding="utf-8").encode())}
    curve = io.StringIO()
    writer = csv.writer(curve, lineterminator="\n")
    writer.writerow("batch phase stage seconds observedUs broker intake commit reserve ack outside computing delivery".split())
    groups = {}
    seen = set()
    previous_finish = None
    runs = [("2", 2, root), ("16", 16, root)]
    repeat = root / "repeat"
    if short_commit:
        runs = runs[:1]
    elif repeat.exists():
        extra = json.loads((repeat / "environment.json").read_bytes())
        check(extra | {"driver": environment["driver"]} == environment, "repeat environment drift")
        result["repeatEnvironmentSha256"] = digest((repeat / "environment.json").read_text(encoding="utf-8").encode())
        runs.append(("2-repeat", 2, repeat))
    for label, batch, folder in runs:
        path = folder / f"batch-{batch}/run.json.gz"
        with gzip.open(path, "rb") as stream:
            proof = json.load(stream)
        verify_start(proof, json.loads((path.parent / "publish.json").read_bytes()))
        env = proof["environment"]
        start = datetime.fromisoformat(env["startedUtc"])
        finish = datetime.fromisoformat(env["finishedUtc"])
        check((not previous_finish or previous_finish <= start) and
              (finish-start).total_seconds()*SECOND >= proof["periods"][-1]["drained"],
              "overlapping or truncated execution")
        previous_finish = finish
        keys = {proof[k] for k in ("operation", "graph", "sourceInstance", "topic")}
        check(not keys & seen, "environment reused")
        seen.update(keys)
        summary, points = analyze(proof, batch, SHORT_PLAN if short_commit else PLAN)
        result[label] = summary | dict(archiveSha256=digest(path.read_bytes()))
        groups[label] = points
        writer.writerows([label, *row[1:]] for row in points)
        print(label, summary["firstOverload"], len(proof["records"]), len(proof["receiver"]))
    files = [("summary.json", json.dumps(result, indent=2)+"\n"), ("curve.csv", curve.getvalue())]
    if not short_commit:
        files.append(("backlog.svg", chart(groups)))
    for file, content in files:
        if write:
            (root / file).write_text(content, encoding="utf-8", newline="\n")
        else:
            check((root / file).read_text(encoding="utf-8") == content, "stale " + file)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--short-commit", help="按调度短测计划核验指定提交")
    args = parser.parse_args()
    report(args.folder, args.write, args.short_commit)
