"""旧流水短测和独立分区试验。测量仅用工作区内的临时卷与回环端口，复核不需 JVM。"""
import argparse
import gzip
import json
import os
from pathlib import Path
from statistics import mean
import shutil
import subprocess
import tempfile

from capacity_baseline import digest, history
from temperature_report import archive, document, expected, identity, p99, report, require, rows

PROFILES = {
    **{f"balanced-{n}": (n, "steady", 50) for n in (1, 2, 4, 8)},
    "one-key-1": (1, "hot", 50),
    "one-key-8": (8, "hot", 50),
    "single": (1, "steady", 1),
    "batch-10": (1, "steady", 10),
    "slow": (1, "slow", 50),
    "lost": (1, "lost", 50),
}
LEGACY = {"pipeline": ("steady", 15, 10), "pipeline-hot": ("hot", 10, 5)}
SECOND = 1_000_000_000


def legacy(folder):
    # 保留原核账器对事务数、连续前缀、效果、回执、原始阶段曲线的约束。
    result = report(folder)
    require(result == document(folder, "summary") and not result["hourEligible"]
            and not result["capacityPassed"], "短测摘要或签收状态异常")
    start = document(folder, "start")
    require((start["scenario"], start["seconds"], start["cooldown"]) == LEGACY[folder.name]
            and start["rate"] == 5000 and start["inputCompression"] == "lz4"
            and "profile" in result, "旧协议档位异常")
    source, saved = result["deadlineReceived"], result["deadlineCommitted"]
    both = result["deadlineBoth"]
    # 来源回调和计算分属不同线程，头部差额按实记录，不把负数截成零。
    points = [r for r in rows(folder, "curve") if r["phase"] == "load"]
    peak = max(points, key=lambda r: int(r["broker"]) - min(int(r[k]) for k in "AB"))
    return dict(beforeSource=result["planned"] - source, beforeCommit=source - saved,
                afterCommit=saved - both, deadlineBoth=both, deadlineGap=result["deadlineGap"],
                peak=peak, finalGap=result["finalGap"], overlapSamples=result["overlapSamples"])


def reconcile(spec, records):
    """两端分别按原偏移核对，跨键可乱序。按身份求截止交集，逐键检查实际入账和结算顺序。"""
    n = spec["planned"]
    parts, mode, limit = spec["partitions"], spec["mode"], spec["limit"]
    require(n in (200, 5000) and (parts, mode, limit) in PROFILES.values(), "档位错误")
    reference = list(expected(spec["run"], mode == "hot", n))
    inputs = {}
    receipts = set()
    confirmed = {"A": {}, "B": {}}
    queries = dict(A=0, B=0)
    for r in records:
        target, i = r["target"], int(r["index"])
        require(target in confirmed and 0 <= i < n and i not in confirmed[target], "重复或多余效果")
        group, value, output = reference[i]
        require(r["group"] == group and float(r["mean"]) == value
                and int(r["lane"]) == int(group[1:]) % parts, "归属或均值错误")
        effect = identity("effect", "delivery-effect-v1", output, target, "1")
        require(effect == r["effect"] and r["attempt"] == identity("attempt", "delivery-attempt-v1", effect, "1"),
                "效果或尝试身份不符")
        serial = int(r["receipt"].split("-")[-1])
        require(r["receipt"] == f"saved-{target}-{serial}" and 100 < serial <= n + 100
                and r["receipt"] not in receipts, "回执重复或串端")
        receipts.add(r["receipt"])
        require(r["operation"] in ("PUT", "GET"), "未知操作")
        queries[target] += r["operation"] == "GET"
        sent, saved, ack = (int(r[k]) for k in ("sendNs", "appendNs", "ackNs"))
        require(0 <= sent <= saved <= ack and inputs.setdefault(i, (sent, saved)) == (sent, saved),
                "时序错误或双端输入不一致")
        confirmed[target][i] = (ack, serial)

    require(len(receipts) == 2 * n and queries["A"] == 0 and (queries["B"] > 0) == (mode == "lost"),
            "漏项或查证未命中")
    require((spec["releaseNs"] > 0) == (mode == "slow"), "慢端未命中")
    sent, saved = zip(*(inputs[i] for i in range(n)))
    require(all(x <= y for x, y in zip(sent, sent[1:])), "供给时标倒退")
    result = dict(issued=sum(t <= SECOND for t in sent), appended=sum(t <= SECOND for t in saved),
                  sendToAppendP99Ns=p99([b - a for a, b in inputs.values()]))
    both = set(range(n))
    for target, stamps in confirmed.items():
        status = spec[target]
        require(status["queries"] == status["unknown"] == queries[target]
                and (n + limit - 1) // limit <= status["writes"] <= n, "查证或写请求数错误")
        last = {}
        latencies, delivery = [], []
        for i, (group, _, _) in enumerate(reference):
            ack, serial = stamps[i]
            previous = last.get(group, (-1, -1, -1))
            require(saved[i] >= previous[0] and ack >= previous[1] and serial > previous[2], "同键越序")
            last[group] = (saved[i], ack, serial)
            latencies.append(ack - sent[i])
            delivery.append(ack - saved[i])
        on_time = {i for i, (ack, _) in stamps.items() if ack <= SECOND}
        both &= on_time
        result[target] = dict(deadline=len(on_time), confirmed=len(stamps),
                              sendToAckP99Ns=p99(latencies), appendToAckP99Ns=p99(delivery),
                              beforeRelease=sum(ack < spec["releaseNs"] for ack, _ in stamps.values()))
    if mode == "slow":
        require(result["A"]["beforeRelease"] > 0 and result["B"]["beforeRelease"] == 0,
                "慢端期间健康端没有独立推进或阻塞未命中")
    return dict(**result, deadlineBoth=len(both), deadlineGap=n - len(both),
                drainAfterLastSendNs=max(max(v.values())[0] for v in confirmed.values()) - sent[-1])


def partition(folder):
    spec = document(folder, "result")
    require(PROFILES[folder.name] == (spec["partitions"], spec["mode"], spec["limit"])
            and spec["planned"] == 5000 and len(spec["lanes"]) == spec["partitions"], "档位混用")
    result = reconcile(spec, rows(folder, "records"))
    host = list(rows(folder, "host"))
    require(len(host) >= 2, "资源采样不足")
    return dict(**result, overlapSamples=sum(int(r["otherRuns"]) > 0 for r in host),
                cpuMeanPct=round(mean(float(r["cpuPct"]) for r in host), 2),
                peakProbeMiB=max(int(r["probeRssMiB"]) for r in host))


def audit(root):
    previous = history()
    require([previous["exact"][key] for key in ("beforeSource", "beforeCommit", "afterCommit")]
            == [54, 6446, 100] and previous["peak"]["gap"] == 56850, "历史基线不符")
    results = {name: legacy(root / name) for name in LEGACY}
    env = document(root, "environment")
    require(env["check"] is False, "功能样本不能参加计时对照")
    plan = document(root / "pipeline", "start")["plan"]
    for name in LEGACY:
        other = document(root / name, "environment")
        require(all(env[k] == other[k] for k in ("classes", "commit")) and other["excludedWorkspace"] == "all-builds"
                and document(root / name, "start")["plan"] == plan and not other["smoke"],
                "版本或错峰检查不同")
    runs = set()
    for repeat in ("first", "second"):
        for name in PROFILES:
            spec = document(root / repeat / name, "result")
            require(spec["run"] not in runs and spec["plan"] == plan, "重复运行或计划变化")
            runs.add(spec["run"])
            results[repeat + "/" + name] = partition(root / repeat / name)
    return dict(history=previous, results=results, hourEligible=False,
                interference=any(s["overlapSamples"] for s in results.values()))


def run(root, kafka, check):
    import temperature_capacity as probe
    root.mkdir(parents=True, exist_ok=False)
    if not check:
        for name, (scenario, seconds, cooldown) in LEGACY.items():
            if probe.concurrent("all-builds"):
                raise RuntimeError("有并发任务，请保留本轮并重新协调")
            args = argparse.Namespace(kafka=kafka, output=root / name, scenario=scenario, seconds=seconds,
                                      cooldown=cooldown, rate=5000, batch=True, stages=True, smoke=False,
                                      reuse_canonical=False, recover=False, small_segment=False, exclude="all-builds")
            probe.run(args)
            archive(args.output, root / (name + "-archive"))

    source = probe.SUPPORT / "TemperaturePartitions.java"
    flags = ["-Xmx2048m", "-XX:ActiveProcessorCount=4", "-Dfile.encoding=UTF-8", "-XX:TieredStopAtLevel=1"]
    env = {k: v for k, v in os.environ.items()
           if k.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"}}
    metadata = dict(commit=subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
                    classes={name: probe.class_digest(name) for name in
                             ("contracts", "contract-json", "execution-plan", "worker-service")},
                    inputs={p.name: digest(p) for p in [Path(__file__), source, *probe.SOURCES, probe.SNAPSHOT]},
                    flags=flags, check=check)
    (root / "environment.json").write_text(json.dumps(metadata, indent=2), encoding="utf8")
    with tempfile.TemporaryDirectory(dir=probe.ROOT / "target") as work:
        tmp = Path(work)
        cp = probe.compile_probe(tmp, [source, probe.SUPPORT / "TemperatureTargetCheck.java"])
        if check:
            subprocess.run(["java", *flags, "-ea", "-Dload.snapshot=" + str(probe.SNAPSHOT), cp,
                            "io.gewu.platform.worker.commit.TemperatureTargetCheck", root / "target-check.json"],
                           cwd=probe.ROOT / "worker-service", env=env, check=True)
        for repeat in (("functional",) if check else ("first", "second")):
            for name, (parts, mode, limit) in PROFILES.items():
                if not check and probe.concurrent("all-builds"):
                    raise RuntimeError("检测到并发，请保留本轮并重新协调")
                folder = root / repeat / name
                folder.mkdir(parents=True)
                print(folder, flush=True)
                cmd = ["java", *flags, "-ea", "-Dload.snapshot=" + str(probe.SNAPSHOT), cp,
                       "io.gewu.platform.worker.commit.TemperaturePartitions", folder,
                       str(parts), mode, str(limit), str(check).lower()]
                with (folder / "probe.log").open("xb") as log, subprocess.Popen(
                        cmd, cwd=tmp, env=env, stdout=log, stderr=subprocess.STDOUT) as process:
                    probe.record(process, folder, "all-builds", tmp)
                    if process.wait():
                        raise RuntimeError("执行失败 " + str(folder))
                reconcile(document(folder, "result"), rows(folder, "records"))


def package(raw, dest):
    dest.mkdir(parents=True, exist_ok=False)
    shutil.copyfile(raw / "environment.json", dest / "environment.json")
    for name in LEGACY:
        shutil.copytree(raw / (name + "-archive"), dest / name)
    for repeat in ("first", "second"):
        for name in PROFILES:
            folder = dest / repeat / name
            folder.mkdir(parents=True)
            source = raw / repeat / name
            for file in ("result.json", "host.csv"):
                shutil.copyfile(source / file, folder / file)
            with (source / "records.csv").open("rb") as data, gzip.GzipFile(
                    folder / "records.csv.gz", "wb", mtime=0) as output:
                shutil.copyfileobj(data, output)
            require(partition(folder) == partition(source), "压缩前后结果不同")
    result = audit(dest)
    (dest / "comparison.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--run", type=Path, metavar="KAFKA_LIBS")
    action.add_argument("--check", action="store_true")
    action.add_argument("--archive", type=Path)
    args = parser.parse_args()
    if args.run or args.check:
        run(args.folder.resolve(), args.run.resolve() if args.run else None, args.check)
    elif args.archive:
        package(args.folder, args.archive)
    else:
        require(audit(args.folder) == document(args.folder, "comparison"), "归档摘要不符")
        print("归档复算一致，短测不判小时达标")
