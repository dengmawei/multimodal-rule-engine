"""从独占验收归档重算分段延迟、积压与追平，不读取运行环境。"""
import csv
import io
import json
import math
from pathlib import Path
import sys

from fixture import PLATFORM, check
from point_accounts import reconcile_entries
from point_load import HOLD_US, LOST, PHASES, SUSTAINED, message


def latency(values):
    ordered = sorted(values)
    return {f"p{p}": ordered[math.ceil(len(ordered)*p/100)-1] for p in (50, 99)}


def legacy(name):
    # 保留旧网格的结算口径。全确认后的 90 秒之外即使又有提交，也不能挪回截止线。
    path = PLATFORM / "docs/m0-review/legacy" / (name + ".jsonl")
    setup, sent, *samples, result = map(json.loads, path.read_bytes().splitlines())
    deadline = sent["brokerUs"] + setup["drainSeconds"] * 1_000_000
    check(sent["sent"] == sent["verified"] == setup["devices"] + 1, "legacy input")
    for s in samples:
        check(s["admitted"] + s["outside"] == sent["verified"]
              and s["settled"] + s["unsettled"] == s["admitted"], "legacy backlog")
    last = next(s for s in reversed(samples) if s["endMs"]*1000 <= deadline)
    return dict(result=result["event"], deadlineUs=deadline, last=last)


def sustained_metrics(start, inputs, samples):
    # 使用固定计划边界，禁止把停发后的排空时间折入供给窗口或只检查最后一次读数。
    rate = (len(inputs)-1)*1e6/(inputs[-1]["broker"]-inputs[0]["broker"])
    windows = []
    for second in range(10, 61, 10):
        cutoff = start + second*1_000_000
        sent = sum(row["broker"] < cutoff for row in inputs)
        ack = sum(row["ack"] < cutoff for row in inputs)
        windows.append(dict(second=second, broker=sent, acknowledged=ack, outstanding=sent-ack))
    peak = max(sent-1-ack for _, sent, _, _, _, ack in samples)
    check(4.95 <= rate <= 5.05 and all(w["broker"] == w["second"]*5 for w in windows),
          "sustained input missed schedule")
    check(peak <= 5 and all(w["outstanding"] <= 2 for w in windows), "sustained backlog")
    return dict(windows=windows, peakOutstanding=peak)


def analyze(proof, monitors):
    records, timings = proof["records"], proof["timings"]
    check(proof.get("profile", "baseline") in ("baseline", "sustained"), "unexpected profile")
    phases = SUSTAINED if proof.get("profile") == "sustained" else PHASES
    size = sum(count for _, count, _ in phases)
    check(len(records) == len(timings) == size, "incomplete load")
    check(proof["sourceInstance"] == proof["snapshot"]["stream"]["ref"]["sourceInstanceId"], "wrong source")
    for index, record in enumerate(records):
        check(record["raw"] == message(index) and record["alias"] == index, "different workload")
        # 交替更新两台泵，事件时间每条加一秒，独立于真实发送节拍。
        mean = None if not index else 20 + index % 18 + (index-1) % 18
        check(record["meanC"] == mean, "mean mismatch")
    frames = reconcile_entries(proof)
    check(len(proof["entries"]) == 1 + size + 2*(size-1), "extra journal entry")

    # 突发期没有故障，分区每轮先提交再预留队首。按实际追加顺序观察取数变化。
    commits = []
    pending = 0
    for entry in proof["entries"]:
        if entry["candidate"]:
            pending += 1
        change = entry["delivery"]
        if change and change["reply"] is None:
            commits.append(pending)
            pending = 0
            if len(commits) == PHASES[0][1]-1:
                break
    # 首条只建成员，若独占首轮则到下轮才有第一次预留。
    check(sum(commits) == PHASES[0][1] and commits[0] <= proof["batch"] + 1
          and max(commits[1:]) <= proof["batch"],
          "unexpected commits between reservations")

    fault = proof["fault"]
    lost = records[LOST]["delivery"]
    check(fault["effect"] == lost["effectId"] and len(fault["denied"]) > 0
          and fault["lookups"] == fault["denied"] + [fault["effect"]]
          and set(fault["lookups"]) == {fault["effect"]}, "unexpected lookup")
    check(timings[LOST]["reserve"] <= fault["lost"] <= fault["blocked"] <= fault["monitor"] < fault["resume"]
          <= timings[LOST]["ack"] and fault["resume"]-fault["lost"] >= HOLD_US, "wrong recovery boundary")

    end = PHASES[0][1] + PHASES[1][1]
    for stage, state, index, depth in (("backlog", "UNKNOWN", LOST, end-LOST),
                                       ("drained", "ACKNOWLEDGED", end-1, 0)):
        capture = monitors[stage]
        row = capture["row"]
        delivery, = row["deliveries"]
        expected = records[index]["delivery"].copy()
        if state == "UNKNOWN":
            expected.pop("receiptId")
            expected["state"] = state
        check(row["operationId"] == proof["operation"] and row["graphId"] == proof["graph"]
              and row["delivery"] == state and delivery == expected and row["deliveryBacklog"] == str(depth)
              and row["frames"][0]["frameDigest"] == frames[end-1] and row["eventId"] == records[end-1]["eventId"]
              and row["sources"] == [dict(sourceInstance=proof["sourceInstance"], sourcePartition=0, offset=str(end-1))]
              and capture["stage"] == stage and capture["writes"] == [], "monitor mismatch")

    summary = {}
    first = 0
    previous = [0]*6
    for period, (name, count, interval) in zip(proof["periods"], phases, strict=True):
        end = first + count
        start, drain = period["start"], period["drained"]
        check((period["name"], period["count"], period["intervalMs"], period["first"]) == (name, count, interval, first)
              and start >= previous[0] and drain <= start + count*interval*1000 + 90_000_000, "phase mismatch")
        # Windows 上连续两段可能共享同一时钟刻度。用已核实的来源前缀划段，再复核时间。
        samples = [s for s in proof["samples"] if first < s[1] <= end]
        check(samples[-1][1:] == [end, end, end-1, end-1, end-1], "not drained")
        for sample in samples:
            t, broker, commit, reserve, applied, ack = sample
            check(all(a <= b for a,b in zip(previous, sample)) and ack <= reserve <= max(0, commit-1)
                  and commit <= broker <= end and ack <= applied <= max(0, broker-1), "inconsistent curve")
            check(start <= t <= drain and timings[broker-1]["broker"] <= t
                  and (broker == size or t <= timings[broker]["send"]), "broker curve differs from timestamps")
            for field, column, shift in (("commit", 2, 0), ("reserve", 3, 1), ("ack", 5, 1)):
                for i in range(previous[column], sample[column]):
                    check(timings[i+shift][field] == t, "timing differs from first observation")
            previous = sample

        inputs, outputs = timings[first:end], timings[max(1, first):end]
        for i, row in enumerate(inputs):
            check(start+i*interval*1000 <= row["send"] <= row["broker"] <= row["commit"] <= drain,
                  "invalid input timestamp")
        for row in outputs:
            check(row["commit"] <= row["reserve"] <= row["ack"] <= drain, "invalid delivery timestamp")
        last = inputs[-1]["broker"]
        window = start + count*interval*1000
        cutoff = next(s for s in samples if s[1] == end)
        confirmed = samples[-1][5] - max(0, first-1)
        summary[name] = dict(inputs=count, expected=len(outputs), acknowledged=confirmed,
            unconfirmed=len(outputs)-confirmed,
            sendSpanUs=last-start, drainUs=drain-start, afterLastUs=drain-last,
            inputPerSecond=round((count-1)*1e6/(last-inputs[0]["broker"]), 3),
            commitsPerSecond=round(count*1e6/(inputs[-1]["commit"]-start), 3),
            confirmedPerSecond=round(confirmed*1e6/(drain-start), 3),
            atLastBroker=cutoff, confirmedInWindow=sum(r["ack"] <= window for r in outputs),
            peakUncommitted=max(s[1]-s[2] for s in samples),
            peakUnsettled=max(max(0, s[2]-1)-s[5] for s in samples),
            maxSampleGapUs=max(b[0]-a[0] for a,b in zip(samples, samples[1:])),
            latencyUs={a+"To"+b.title(): latency([t[b]-t[a] for t in rows]) for a,b,rows in
                       (("send","broker",inputs), ("broker","commit",inputs), ("commit","reserve",outputs),
                        ("reserve","ack",outputs), ("send","ack",outputs))})
        if name == "sustained":
            summary[name].update(sustained_metrics(start, inputs, samples))
        first = end
    check(all(0 < s[1] <= size for s in proof["samples"])
          and all(a[0] <= b[0] and a[1] <= b[1] for a,b in zip(proof["samples"], proof["samples"][1:])),
          "unassigned or unordered sample")
    summary["burst"]["commitsBeforeEachReservation"] = commits
    summary["recovery"] = dict(blocked=len(fault["denied"]), queries=len(fault["lookups"]),
        unavailableUs=fault["resume"]-fault["lost"], originalAckUs=timings[LOST]["ack"]-fault["resume"],
        catchUpUs=proof["periods"][1]["drained"]-fault["resume"])
    return summary


def chart(runs):
    """按原采样时刻画阶梯线。各列独立从供给开始对时，保留同一纵轴。"""
    titles = ["突发 · 5 条/秒", "故障 · 5 条/秒", "降速 · 0.5 条/秒"]
    if runs[0].get("profile") == "sustained":
        titles.append("持续 · 5 条/秒")
    width = 99 + 327*len(titles)
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} 528" role="img">',
             '<title>两档取数的未提交输入和待结清交付，阴影为回执不可查期间</title>',
             f'<rect width="{width}" height="528" fill="#fff"/>',
             '<g font-family="Microsoft YaHei, sans-serif" font-size="15" fill="#233b4d">',
             '<text x="30" y="34" font-size="20" font-weight="bold">积压随时间变化</text>',
             '<text x="410" y="32" fill="#006a97">━  已收 Kafka 回执、未提交</text>',
             '<text x="640" y="32" fill="#b14512">━  已提交、待结清</text>',
             '<rect x="845" y="18" width="24" height="15" fill="#ebe5fb"/>',
             '<text x="878" y="32">回执不可查</text>']
    limit = max(4, math.ceil(max(max(s[1]-s[2], s[2]-1-s[5])
                for run in runs for s in run["samples"])/4)*4)
    for col, title in enumerate(titles):
        x = 94 + 327*col
        span = max(run["periods"][col]["drained"]-run["periods"][col]["start"] for run in runs)
        seconds = math.ceil(span/10_000_000)*10
        parts.append(f'<text x="{x}" y="74" font-weight="bold">{title}</text>')
        for i, run in enumerate(runs):
            bottom = 245 + 210*i
            period = run["periods"][col]
            def pos(t):
                return x + (t-period["start"])*292/(seconds*1e6)
            if col == 0:
                parts.append(f'<text x="12" y="{bottom-76}">批量 {run["batch"]}</text>')
            if col == 1:
                left, right = [pos(run["fault"][k]) for k in ("lost", "resume")]
                parts.append(f'<rect x="{left:.2f}" y="{bottom-150}" width="{right-left:.2f}" height="150" fill="#ebe5fb"/>')
            for tick in range(5):
                y = bottom - tick*37.5
                parts.append(f'<path d="M{x} {y}h292" stroke="#dae3e8"/>')
                parts.append(f'<text x="{x-6}" y="{y+5}" text-anchor="end" font-size="12">{tick*limit//4}</text>')
            for tick in range(3):
                parts.append(f'<text x="{x+tick*146}" y="{bottom+21}" text-anchor="middle">{tick*seconds//2}s</text>')
            for line, color in enumerate(("#006a97", "#b14512")):
                path = [f'M{x} {bottom}']
                prior = 0
                for t, sent, committed, _, _, ack in run["samples"]:
                    if period["first"] < sent <= period["first"] + period["count"]:
                        depth = (sent-committed, max(0, committed-1)-ack)[line]
                        if prior != depth:
                            path.append(f'H{pos(t):.2f}V{bottom-depth*150/limit:.2f}')
                            prior = depth
                path.append(f'H{pos(period["drained"]):.2f}')
                parts.append(f'<path d="{"".join(path)}" stroke="{color}" stroke-width="2" fill="none"/>')
    parts.append('<text x="94" y="511">横轴为各段起发后的秒数，纵轴为条数或笔数。曲线截至该段全部确认。</text></g></svg>')
    return "\n".join(parts) + "\n"


def events(runs):
    """按输入偏移导出可直接查阅的时间表。首帧无交付，保留空值。"""
    buffer = io.StringIO()
    writer = csv.writer(buffer, lineterminator="\n")
    writer.writerow(["batch", "phase", "offset", "device", "temperatureC", "meanC", "sendUs", "brokerUs",
                     "commitUs", "reserveUs", "ackUs", "endToEndUs", "effectId"])
    for run in runs:
        for phase in run["periods"]:
            for i in range(phase["first"], phase["first"]+phase["count"]):
                record, timing = run["records"][i], run["timings"][i]
                raw = json.loads(record["raw"])
                writer.writerow([run["batch"], phase["name"], i, raw["deviceId"], raw["properties"]["de"],
                                 record["meanC"], timing["send"], timing["broker"], timing["commit"],
                                 timing.get("reserve"), timing.get("ack"),
                                 timing["ack"]-timing["send"] if "ack" in timing else None,
                                 record.get("delivery", {}).get("effectId")])
    return buffer.getvalue()


def review(root):
    results = {}
    previous = None
    for batch in (2, 16):
        path = root / f"batch-{batch}"
        proof = json.loads((path / "run.json").read_bytes())
        check(proof["batch"] == batch, "wrong batch")
        if previous:
            check(previous.get("profile") == proof.get("profile"), "different workloads")
            check(previous["artifacts"] == proof["artifacts"] and all(previous[key] != proof[key] for key in
                  ("operation", "sourceInstance", "topic", "graph")), "different build or reused resources")
        previous = proof
        monitors = {name: json.loads((path / (name+".json")).read_bytes()) for name in ("backlog", "drained")}
        results[str(batch)] = analyze(proof, monitors)
    results["legacy"] = {name: legacy(name) for name in ("smoke", "rate5000", "rate10000")}
    return results


if __name__ == "__main__":
    root = Path(sys.argv[1])
    report = review(root)
    print(json.dumps(report, indent=2))
    if "--write" in sys.argv:
        runs = [json.loads((root / f"batch-{n}/run.json").read_bytes()) for n in (2,16)]
        for name, content in (("summary.json", json.dumps(report, indent=2) + "\n"),
                              ("backlog.svg", chart(runs)), ("events.csv", events(runs))):
            (root / name).write_text(content, encoding="utf-8", newline="\n")
