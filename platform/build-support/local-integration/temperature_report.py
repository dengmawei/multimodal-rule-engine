"""离线核对原始曲线、逐目标效果与输入差额。缺日志、断号或错误结果必须报错。"""
import argparse
from array import array
import csv
import gzip
import hashlib
import json
import math
from collections import deque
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


def batch_reconcile(details, start, end, total):
    """并行分片的收据号可乱序，输入按本端已确认前缀逐笔核对。只缓存尚未配对的输入。"""
    committed = end["committed"]
    reference = expected(start["run"], start["scenario"] == "hot", committed)
    counts = dict(A=0, B=0)
    on_time = dict(A=0, B=0)
    seen = {k: bytearray(committed) for k in counts}
    last = {k: (0, 0, 0) for k in counts}
    latency = {k: [array("Q") for _ in range(3)] for k in counts}
    pending = {}
    for row in details:
        target = row["target"]
        i = int(row["index"])
        require(target in counts and i == counts[target] and i < committed, "重复、断号或越过提交头")
        times = tuple(int(row[k]) for k in ("sendUs", "commitUs", "ackUs"))
        sent, saved, ack = times
        require(0 <= sent <= saved <= ack and all(a <= b for a, b in zip(last[target], times)), "时间倒退")
        last[target] = times
        if i in pending:
            (group, value, output), pair = pending.pop(i)
            require(pair == times[:2], "两端对应的原输入不同")
        else:
            group, value, output = next(reference)
            pending[i] = ((group, value, output), times[:2])
            require(len(pending) <= 2000, "超出交付窗口")
        require(row["group"] == group and float(row["mean"]) == value, "串组或均温不符")
        require(row["effect"] == identity("effect", "delivery-effect-v1", output, target, "1"), "效果身份不符")
        serial = int(row["receipt"].split("-")[-1])
        j = serial - 101
        require(row["receipt"] == f"saved-{target}-{serial}" and 0 <= j < end[target]["confirmed"]
                and j < committed and not seen[target][j], "回执号重复或越界")
        seen[target][j] = 1
        counts[target] += 1
        on_time[target] += ack <= start["seconds"] * 1_000_000
        for samples, elapsed in zip(latency[target], (saved - sent, ack - saved, ack - sent)):
            samples.append(elapsed)

    results = {}
    for k, n in counts.items():
        require(end[k] == dict(effects=n, confirmed=n, pending=committed - n, unknown=0, held=0,
                               gap=total - n) and 0 <= committed - n <= 2000, "逐目标差额不符")
        compute, deliver, elapsed = map(p99, latency[k])
        results[k] = dict(end[k], deadlineAck=on_time[k], sendToCommitP99Us=compute,
                          commitToAckP99Us=deliver, sendToAckP99Us=elapsed,
                          lastAckUs=last[k][2] if n else None)
    return results


def batch_progress(targets, start, end, total):
    """截止按两端共同的连续前缀计数。末读仍有差额时无法推断排空耗时。"""
    prefix = min(t["deadlineAck"] for t in targets.values())
    final = min(t["confirmed"] for t in targets.values())
    drain = None
    if final == total:
        drain = max(t["lastAckUs"] for t in targets.values()) - end["lastSendUs"]
        require(drain >= 0, "排空时间倒退")
    result = dict(deadlineBoth=prefix, deadlinePerSecond=round(prefix / start["seconds"], 2),
                  deadlineGap=total - prefix, finalGap=total - final, drainAfterLastSendUs=drain)
    if "costs" in end:
        costs = end["costs"]
        joined = 0
        for k in "AB":
            count = costs.get("joined" + k, 0)
            require(0 <= count <= (0 if start["scenario"] == "hot" else
                                   targets[k]["confirmed"] // BATCH * 7 // 8), "连续轮数越界")
            joined += count
        require(0 <= end["deadlineReceived"] <= total and
                max(t["deadlineAck"] for t in targets.values()) <= end["deadlineCommitted"] <= end["committed"]
                and end["deadlineCommitted"] % BATCH == 0, "截止计数不符")
        require(all(v >= 0 for v in costs.values()) and
                costs["computeRecords"] == costs["computeTransactions"] == end["committed"] // BATCH
                and costs["deliveryRecords"] == 2 * sum(t["confirmed"] for t in targets.values())
                and (costs["deliveryTransactions"] + joined) * (1 if start["scenario"] == "hot" else BATCH)
                == costs["deliveryRecords"], "计量期事务与交付记录不符")
        result.update(deadlineReceived=end["deadlineReceived"], deadlineCommitted=end["deadlineCommitted"],
                      costs=costs)
    return result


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
        if "postsA" in end and not warm:
            require(0 <= int(batch["pending"]) <= 2000 and int(batch["deliveryUs"]) == 0, "异步交付窗口异常")
        else:
            require(int(batch["pending"]) == (end["A"]["pending"] if i == len(batches) - 1 else 0), "批积压不符")
    measured = batches[WARM // BATCH:]
    stages = {}
    for key in ("computeUs", "commitUs", "extraUs", "deliveryUs"):
        values = [int(row[key]) for row in measured]
        stages[key] = dict(sum=sum(values), p99=p99(values))
    return dict(batches=len(measured), stages=stages,
                limitingStage=max(stages, key=lambda k: stages[k]["sum"]) if measured and "postsA" not in end else None)


def profile(supply, stages, start, end):
    """按首条计量偏移配对。取数完成可早于回调，不能把两者之差截为零后当作消费延迟。"""
    samples = {}
    total = start["rate"] * start["seconds"]
    burst = min(50, start["rate"] // 100)
    last_saved = count = 0

    def add(name, value):
        require(value >= 0, "负耗时 " + name)
        samples.setdefault(name, array("Q")).append(value)

    for source in supply:
        i, planned, sent, tail, callback = (int(source[k]) for k in
            ("first", "plannedNs", "firstSendNs", "lastSendNs", "lastCallbackNs"))
        require(i == count and i < total and planned == i * 10**9 // start["rate"]
                and planned <= sent <= tail <= callback, "供给时标或偏移异常")
        add("firstLagNs", sent - planned)
        add("lastLagNs", tail - (i + BATCH - burst) * 10**9 // start["rate"])
        add("lastBrokerNs", callback - tail)
        count += BATCH
        if i >= end["committed"]:
            continue

        row = next(stages, None)
        require(row is not None and int(row["first"]) == i, "缺少计算批或批次错位")
        values = {k: int(v) for k, v in row.items() if k != "first"}
        fetched, saved = values.pop("fetchedNs"), values.pop("savedNs")
        require(tail <= fetched <= saved and last_saved <= saved
                and values["drainNs"] <= values["rotationNs"]
                and values["kafkaNs"] + values["recheckNs"] <= values["writeNs"], "计算时标异常")
        last_saved = saved
        # 首条等待含凑齐一批，末条等待扣除组批供给间隔。等待前驱可能与上一批写入重叠。
        add("firstToFetchNs", fetched - sent)
        add("lastToFetchNs", fetched - tail)
        add("firstToCommitNs", saved - sent)
        if "referenceNs" in values:
            add("prepareNs", values["referenceNs"] + values["entryNs"] + values["codecNs"])
        for name, value in values.items():
            add(name, value)

    require(count == total and next(stages, None) is None, "供给或提交数量异常")
    for stage, cost in (("kafkaNs", "computeKafkaNs"), ("recheckNs", "computeRecheckNs")):
        require(sum(samples.get(stage, ())) == end["costs"][cost], "计算日志事务时间不符")
    if "reserveNs" in end["costs"] and end["committed"] == total:
        require(sum(samples["rotationNs"]) == end["costs"].get("rotateNs", 0), "切段时间不符")
    return {name: dict(sum=sum(values), p99=p99(values), max=max(values)) for name, values in samples.items()}


def report(folder):
    start, end, env = (document(folder, name) for name in ("start", "end", "environment"))
    batch = "-Dload.batch=true" in env["flags"]
    require(batch == ("postsA" in end) == ("postsB" in end), "批量模式标记不符")
    if batch:
        for k in "AB":
            per_request = 1 if start["scenario"] == "hot" else 50
            require(end["posts" + k] * per_request == end[k]["confirmed"], "批量请求笔数不符")
        segments = (folder / "segments.csv").read_text(encoding="utf8").splitlines()
        offsets = [int(line.split(",")[0]) for line in segments]
        require(offsets == [0] + [WARM + i * 100000 for i in range(1, len(offsets))]
                and 0 <= end["committed"] - (len(offsets) - 1) * 100000 <= 100000,
                "日志切段不连续")
    require(start["scenario"] in ("steady", "hot", "diagnosis", "trial")
            and (start["rate"] in range(100, 5001, 100) if batch else start["rate"] == 5000)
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
    targets = (batch_reconcile if batch else reconcile)(rows(folder, "receipts"), start, end, total)
    timing = timings(list(rows(folder, "batches")), start, end)
    if "-Dload.stages=true" in env["flags"]:
        timing["profile"] = profile(rows(folder, "supply"), rows(folder, "stages"), start, end)
    if "-Dload.recover=true" in env["flags"]:
        recovery = document(folder, "recovery")
        require(batch and total <= 100000 and all(t["confirmed"] == total for t in targets.values())
                and recovery["ownerEpoch"] == 2 and recovery["verifiedPerTarget"] == total + 100
                and recovery["nextPosition"] == total + WARM and recovery["batches"] == (total + WARM) // BATCH
                and min(recovery["openUs"], recovery["proofCheckUs"]) > 0, "单段恢复不符")
        timing["recovery"] = recovery
    host = list(rows(folder, "host"))
    require(len(host) >= 2 and int(host[-1]["unixMs"]) - int(host[0]["unixMs"]) >= start["seconds"] * 1000,
            "主机采样不足")
    overlap = sum(int(r["otherRuns"]) > 0 for r in host)
    eligible = (not env["smoke"] and env["excludedWorkspace"] and not overlap and start["scenario"] == "steady"
                and start["seconds"] == 3600 and start["rate"] == 5000)
    passed = bool(eligible and end["lastSendUs"] <= 3600_000_000 and
                  all(t["deadlineAck"] == total for t in targets.values()))
    return dict(scenario=start["scenario"], seconds=start["seconds"], planned=total, received=total,
                sentBytes=end["bytes"], lastSendUs=end["lastSendUs"], brokerP99FloorMs=tail,
                committed=end["committed"], uncommitted=total - end["committed"], targets=targets,
                cpuMeanPct=round(mean(float(r["cpuPct"]) for r in host), 2),
                peakProbeMiB=max(int(r["probeRssMiB"]) for r in host),
                peakBrokerMiB=max(int(r["brokerRssMiB"]) for r in host),
                overlapSamples=overlap, hourEligible=bool(eligible), capacityPassed=passed,
                **curve, **timing, **(batch_progress(targets, start, end, total) if batch else {}))


def archive(folder, dest, sample=False):
    result = report(folder)
    dest.mkdir(parents=True, exist_ok=False)
    for name in ["start.json", "end.json", "environment.json", "host.csv", "broker.csv", "curve.csv", "batches.csv"]:
        if sample and name == "batches.csv" and (folder / name).stat().st_size > 1024**2:
            with (folder / name).open("rb") as source, gzip.GzipFile(
                    dest / "batches.csv.gz", "wb", mtime=0) as target:
                shutil.copyfileobj(source, target)
            require(timings(list(rows(dest, "batches")), document(dest, "start"), document(dest, "end"))
                    ["stages"] == result["stages"], "每批耗时归档回读不符")
        else:
            shutil.copyfile(folder / name, dest / name)
    if (folder / "segments.csv").is_file():
        shutil.copyfile(folder / "segments.csv", dest / "segments.csv")
    if "profile" in result:
        for name in ("stages", "supply"):
            with (folder / (name + ".csv")).open("rb") as source, gzip.GzipFile(
                    dest / (name + ".csv.gz"), "wb", mtime=0) as target:
                shutil.copyfileobj(source, target)
        require(profile(rows(dest, "supply"), rows(dest, "stages"), document(dest, "start"),
                        document(dest, "end")) == result["profile"], "阶段归档回读不符")
    if "recovery" in result:
        shutil.copyfile(folder / "recovery.json", dest / "recovery.json")
    if (folder / "broker.json").is_file():
        shutil.copyfile(folder / "broker.json", dest / "broker.json")
    raw = folder / "receipts.csv"
    if sample:
        # 大轮只归档首尾样本和原文件指纹。上面的 report 已逐笔复算，样本本身不可作为全量复核输入。
        digest = hashlib.sha256()
        tail = deque(maxlen=200)
        with raw.open("rb") as source, (dest / "sample.csv").open("xb") as target:
            for i, row in enumerate(source):
                digest.update(row)
                if i <= 200:
                    target.write(row)
                else:
                    tail.append(row)
            target.writelines(tail)
        result.update(receiptsBytes=raw.stat().st_size, receiptsSha256=digest.hexdigest())
    else:
        with raw.open("rb") as source, gzip.GzipFile(dest / "receipts.csv.gz", "wb", mtime=0) as target:
            shutil.copyfileobj(source, target)
        require(report(dest) == result, "压缩归档回读不符")
    (dest / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf8")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    outputs = parser.add_mutually_exclusive_group()
    outputs.add_argument("--archive", type=Path)
    outputs.add_argument("--sample-archive", type=Path, help="全量核验后仅保留收据首尾样本和 SHA-256")
    args = parser.parse_args()
    dest = args.archive or args.sample_archive
    summary = archive(args.folder, dest, bool(args.sample_archive)) if dest else report(args.folder)
    print(json.dumps(summary, indent=2))
