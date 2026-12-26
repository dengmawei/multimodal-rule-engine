"""离线核对原始曲线、逐目标效果与输入差额。缺日志、断号或错误结果必须报错。"""
import argparse
import csv
import gzip
import hashlib
import json
import math
from pathlib import Path
import shutil
from statistics import mean

WARM = 10000
BATCH = 100


def require(ok, message):
    if not ok:
        raise ValueError(message)


def document(folder, name):
    return json.loads((folder / (name + ".json")).read_text(encoding="utf8"))


def rows(folder, name):
    path = folder / (name + ".csv")
    stream = path.open("rt", encoding="utf8") if path.exists() else gzip.open(str(path) + ".gz", "rt")
    with stream:
        yield from csv.DictReader(stream)


def p99(values):
    return sorted(values)[math.ceil(len(values) * .99) - 1] if values else None


def identity(prefix, domain, *parts):
    wire = json.dumps([domain, parts], separators=(",", ":")).encode()
    return prefix + "-" + hashlib.sha256(wire).hexdigest()


def expected(run, hot, count):
    # 以原报文公式重新计算各组，不依赖 Java 的增量和或实际目标数。每次只保留一万台最近值。
    values = [20 + i % 37 for i in range(WARM)]
    for i in range(count):
        group = 0 if hot else i % 100
        member = i % 100 if hot else (i // 100) % 100
        values[group * 100 + member] = 20 + (WARM + i) % 37
        value = sum(values[group * 100:group * 100 + 100]) / 100
        key = "G" + str(group)
        trigger = identity("trigger", "sampling-trigger-v1", "topic-instance-7", 0, str(i + WARM), "de", key)
        output = identity("output", "business-output-v1", "plant-a", run, "mean", trigger, "out", 0)
        yield key, value, output


def reconcile(details, start, end, total):
    committed = end["committed"]
    reference = list(expected(start["run"], start["scenario"] == "hot", committed))
    deadline = start["seconds"] * 1_000_000
    samples = {target: [] for target in "AB"}
    for row in details:
        target = row["target"]
        i = int(row["index"])
        require(target in samples and i == len(samples[target]) and i < committed, "重复、断号或越过提交头")
        group, value, output = reference[i]
        require(row["group"] == group and float(row["mean"]) == value, "串组或均温不符")
        require(row["receipt"] == f"saved-{target}-{i + 101}", "回执号不符")
        require(row["effect"] == identity("effect", "delivery-effect-v1", output, target, "1"), "效果身份不符")
        sent, saved, ack = (int(row[k]) for k in ("sendUs", "commitUs", "ackUs"))
        history = samples[target]
        require(0 <= sent <= saved <= ack and (not history or all(
            old <= new for old, new in zip(history[-1], (sent, saved, ack)))), "时间倒退")
        history.append((sent, saved, ack))

    results = {}
    for target, events in samples.items():
        n = len(events)
        require(end[target] == dict(effects=n, confirmed=n, pending=committed - n, unknown=0, held=0,
                                    gap=total - n), "逐目标差额不符")
        results[target] = dict(end[target], deadlineAck=sum(a <= deadline for _, _, a in events),
                               sendToCommitP99Us=p99([c - s for s, c, _ in events]),
                               commitToAckP99Us=p99([a - c for _, c, a in events]),
                               sendToAckP99Us=p99([a - s for s, _, a in events]))
    require(all(a[:2] == b[:2] for a, b in zip(samples["A"], samples["B"])), "两端对应的原输入不同")
    return results


def check_curve(curve, start, end, total):
    seconds, cooldown = start["seconds"], start["cooldown"]
    phases = ["load"] * seconds + ["deadline"] + ["cooldown"] * cooldown + ["final"]
    require([r["phase"] for r in curve] == phases, "原始秒曲线缺失")
    last = [0] * 5
    peak = 0
    previous = -1
    for i, row in enumerate(curve):
        at = int(row["timeUs"])
        require(at >= max(previous, min(i, seconds + cooldown) * 1000000), "采样时钟异常")
        previous = at
        counts = [int(row[k]) for k in ["issued", "broker", "committed", "A", "B"]]
        sent, broker, committed, a, b = counts
        require(all(y >= x for x, y in zip(last, counts)) and total >= sent >= broker
                and sent >= committed >= max(a, b), "累计值倒退或超发")
        peak = max(peak, broker - committed)
        last = counts
    require(last == [total, total, end["committed"], end["A"]["confirmed"], end["B"]["confirmed"]],
            "末读不符")
    return dict(peakBrokerMinusCommit=peak, deadline=curve[seconds],
                maxHeapBytes=max(int(r["heapBytes"]) for r in curve))


def timings(batches, start, end):
    require(len(batches) == (WARM + end["committed"]) // BATCH, "批数不符")
    for i, batch in enumerate(batches):
        require(int(batch["rows"]) == BATCH and int(batch["nextPosition"]) == (i + 1) * BATCH,
                "批边界不符")
        warm = i < WARM // BATCH
        require(batch["phase"] == ("warm" if warm else "measure"), "混入预热")
        require(all(int(batch[k]) >= 0 for k in ("computeUs", "commitUs", "extraUs", "deliveryUs")), "负耗时")
        require((int(batch["extraUs"]) > 0) == (not warm and start["scenario"] in ("diagnosis", "trial")),
                "开销档不符")
        require(int(batch["pending"]) == (end["A"]["pending"] if i == len(batches) - 1 else 0), "批积压不符")
    measured = batches[WARM // BATCH:]
    stages = {}
    for key in ("computeUs", "commitUs", "extraUs", "deliveryUs"):
        values = [int(row[key]) for row in measured]
        stages[key] = dict(sum=sum(values), p99=p99(values))
    return dict(batches=len(measured), stages=stages,
                limitingStage=max(stages, key=lambda k: stages[k]["sum"]) if measured else None)


def report(folder):
    start, end, env = (document(folder, name) for name in ("start", "end", "environment"))
    require(start["scenario"] in ("steady", "hot", "diagnosis", "trial") and start["rate"] == 5000
            and 0 < start["seconds"] <= 3600 and start["cooldown"] > 0, "档位异常")
    total = start["seconds"] * start["rate"]
    require(end["brokerEnd"] == total + WARM and 0 <= end["committed"] <= total
            and end["committed"] % BATCH == 0, "Kafka 末端或提交量不符")
    histogram = [(int(r["floorMs"]), int(r["count"])) for r in rows(folder, "broker")]
    require(all(k >= 0 and n > 0 for k, n in histogram) and sum(n for _, n in histogram) == total,
            "回调数不符")
    tail, count = None, 0
    for ms, n in sorted(histogram):
        count += n
        if count * 100 >= 99 * total:
            tail = ms
            break
    curve = check_curve(list(rows(folder, "curve")), start, end, total)
    targets = reconcile(rows(folder, "receipts"), start, end, total)
    timing = timings(list(rows(folder, "batches")), start, end)
    host = list(rows(folder, "host"))
    require(len(host) >= 2 and int(host[-1]["unixMs"]) - int(host[0]["unixMs"]) >= start["seconds"] * 1000,
            "主机采样不足")
    overlap = sum(int(r["otherRuns"]) > 0 for r in host)
    eligible = (not env["smoke"] and env["excludedWorkspace"] and not overlap and start["scenario"] == "steady"
                and start["seconds"] == 3600)
    passed = bool(eligible and end["lastSendUs"] <= 3600_000_000 and
                  all(t["deadlineAck"] == total for t in targets.values()))
    return dict(scenario=start["scenario"], seconds=start["seconds"], planned=total, received=total,
                sentBytes=end["bytes"], lastSendUs=end["lastSendUs"], brokerP99FloorMs=tail,
                committed=end["committed"], uncommitted=total - end["committed"], targets=targets,
                cpuMeanPct=round(mean(float(r["cpuPct"]) for r in host), 2),
                peakProbeMiB=max(int(r["probeRssMiB"]) for r in host),
                peakBrokerMiB=max(int(r["brokerRssMiB"]) for r in host),
                overlapSamples=overlap, hourEligible=bool(eligible), capacityPassed=passed,
                **curve, **timing)


def archive(folder, dest):
    result = report(folder)
    dest.mkdir(parents=True, exist_ok=False)
    for name in ["start.json", "end.json", "environment.json", "host.csv", "broker.csv", "curve.csv", "batches.csv"]:
        shutil.copyfile(folder / name, dest / name)
    if (folder / "broker.json").is_file():
        shutil.copyfile(folder / "broker.json", dest / "broker.json")
    with (folder / "receipts.csv").open("rb") as source, gzip.GzipFile(
            dest / "receipts.csv.gz", "wb", mtime=0) as target:
        shutil.copyfileobj(source, target)
    require(report(dest) == result, "压缩归档回读不符")
    (dest / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf8")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--archive", type=Path)
    args = parser.parse_args()
    summary = archive(args.folder, args.archive) if args.archive else report(args.folder)
    print(json.dumps(summary, indent=2))
