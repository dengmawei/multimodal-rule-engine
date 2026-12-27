"""复核四轮可比性和原始计时归档。提供原目录时再按旧核账器重算全部回执。"""
import argparse
import hashlib
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "build-support/local-integration"))
from temperature_report import check_curve, document, profile, report, require, rows, timings


def check(raw_root):
    common = None
    runs = set()
    for name in ("before", "reuse", "rollback", "repeat"):
        path = HERE / name
        env, start, end, summary = (document(path, key) for key in ("environment", "start", "end", "summary"))
        reuse = name in ("reuse", "repeat")
        flags = env["flags"]
        switch = "-Dload.reuseCanonical=true"
        require(flags.count(switch) == int(reuse), "开关与轮次不符")
        if reuse:
            flags.remove(switch)
        require(not env["smoke"] and env["excludedWorkspace"] == "all-builds"
                and "-Dload.stages=true" in flags and "-Dload.batch=true" in flags, "测量模式不符")
        spec = (env, document(path, "broker"), start["plan"], start["inputCompression"])
        if common is None:
            common = spec
        require(spec == common and start["run"] not in runs, "构建、环境、计划发生变化或重用运行身份")
        runs.add(start["run"])
        require(start["rate"] == 5000 and start["seconds"] == 60 and start["cooldown"] == 30
                and start["scenario"] == "steady" and end["bytes"] == 23366700, "输入协议不符")

        host = list(rows(path, "host"))
        require(len(host) >= 2 and int(host[-1]["unixMs"]) - int(host[0]["unixMs"]) >= 90000
                and all(int(r["otherRuns"]) == 0 for r in host), "缺少主机采样或发现并跑")
        require(profile(rows(path, "supply"), rows(path, "stages"), start, end) == summary["profile"],
                "阶段原表与摘要不符")
        for metrics in (check_curve(list(rows(path, "curve")), start, end, 300000),
                        timings(list(rows(path, "batches")), start, end)):
            require(all(summary[k] == v for k, v in metrics.items()), "曲线或批次与摘要不符")
        require(end["committed"] == 300000 and all(
            end[k] == dict(effects=300000, confirmed=300000, pending=0, held=0, unknown=0, gap=0)
            for k in "AB"), "双端末读不完整")
        require(summary["deadlineBoth"] == min(summary["targets"][k]["deadlineAck"] for k in "AB")
                and summary["deadlineGap"] == 300000 - summary["deadlineBoth"], "截止不符")

        if raw_root:
            raw = raw_root / name
            with (raw / "receipts.csv").open("rb") as stream:
                require(hashlib.file_digest(stream, "sha256").hexdigest() == summary["receiptsSha256"],
                        "逐笔文件摘要不符")
            require(all(summary[k] == v for k, v in report(raw).items()), "完整逐笔核账不符")
        print(name, "批准备 P99(ns)", summary["profile"]["prepareNs"]["p99"],
              "共同截止(条)", summary["deadlineBoth"], "逐笔复验" if raw_root else "仅归档复核")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw", type=Path, help="含四轮未压缩完整回执和环境文件的父目录")
    check(parser.parse_args().raw)
