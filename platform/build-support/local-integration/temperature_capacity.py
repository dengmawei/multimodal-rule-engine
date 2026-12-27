"""仅运行独立回环容量环境，保留失败现场和每秒采样。必须先在 platform 完成 Maven verify。"""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

import psutil

SUPPORT = Path(__file__).resolve().parent
ROOT = SUPPORT.parents[1]
SOURCES = [SUPPORT / name for name in ("TemperatureLoad.java", "TemperatureCapacity.java")]
SNAPSHOT = ROOT / "build-verification/src/test/resources/point-contracts/v1/snapshot-1.json"


def class_digest(module):
    """本地未提交的实现也要能区分，按相对路径和实际构建字节记录指纹。"""
    root = ROOT / module / "target/classes"
    digest = hashlib.sha256()
    classes = sorted(root.rglob("*.class"))
    if not classes:
        raise RuntimeError("缺少已构建模块 " + module)
    for path in classes:
        digest.update(path.relative_to(root).as_posix().encode() + b"\0")
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def compile_probe(tmp, extra_sources=()):
    worker = ROOT / "worker-service/target"
    report, = (worker / "surefire-reports").glob("TEST-*.HttpDeliveryTest.xml")
    suite = ET.parse(report).getroot()
    if int(suite.get("tests")) < 1 or any(int(suite.get(k)) for k in ("failures", "errors", "skipped")):
        raise RuntimeError("需先通过 HttpDeliveryTest")
    cp = suite.find(".//property[@name='java.class.path']").get("value")
    paths = [tmp, worker / "test-classes", worker / "classes", *cp.split(os.pathsep)]
    args = tmp / "classes.args"
    args.write_text('-cp "' + os.pathsep.join(map(str, paths)).replace("\\", "/") + '"', encoding="utf8")
    subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "@" + str(args),
                    "-d", tmp, *SOURCES, *extra_sources], cwd=ROOT, check=True)
    return "@" + str(args)


def concurrent(exclude, probe=None):
    """只记录本机同项目其他联验的数量，不采集命令原文、账号或外部服务信息。"""
    if exclude == "all-builds":
        from capacity_calibration import conflicts
        try:
            return conflicts({probe.pid, *(p.pid for p in probe.children(recursive=True))} if probe else ())
        except psutil.NoSuchProcess:
            return conflicts()
    if not exclude:
        return 0
    count = 0
    own = {os.getpid(), os.getppid()}
    for proc in psutil.process_iter(["name", "cmdline", "cwd"]):
        if proc.pid not in own and (proc.info["name"] or "").lower() in {
                "java", "java.exe", "python", "python.exe", "node", "node.exe"}:
            args = (s.lower().replace("\\", "/") for s in proc.info["cmdline"] or [])
            cwd = Path(proc.info["cwd"] or ".")
            # Windows venv 启动器会复制 --exclude 参数本身。只按路径段识别另一工作区。
            if exclude.lower() in {p.lower() for p in cwd.parts} or any(
                    "/" + exclude.lower() + "/" in arg + "/" for arg in args):
                count += 1
    return count


def record(process, output, exclude, tmp):
    probe = psutil.Process(process.pid)
    psutil.cpu_percent()
    with (output / "host.csv").open("x", encoding="utf8", newline="") as handle:
        writer = csv.writer(handle, lineterminator="\n")
        writer.writerow(["unixMs", "cpuPct", "availableMiB", "probeRssMiB", "brokerRssMiB", "otherRuns",
                         "transactionBytes", "freeBytes"])
        while process.poll() is None:
            try:
                rss = probe.memory_info().rss
                broker = sum(child.memory_info().rss for child in probe.children())
            except psutil.NoSuchProcess:
                continue
            try:
                transaction_bytes = sum(file.stat().st_size for file in (tmp / "target").glob(
                    "journal-*/data/__transaction_state-*/*.log"))
            except OSError:
                # 清理线程可能在枚举和读取之间替换日志段。缺测不记为零或中断正式消费。
                transaction_bytes = ""
            writer.writerow([time.time_ns() // 1000000, psutil.cpu_percent(),
                             psutil.virtual_memory().available >> 20, rss >> 20, broker >> 20, concurrent(exclude, probe),
                             transaction_bytes, shutil.disk_usage(ROOT).free])
            handle.flush()
            time.sleep(1)


def run(args):
    if not (args.kafka / "kafka_2.13-4.1.2.jar").is_file():
        raise ValueError("需要本地 Kafka 4.1.2 依赖目录")
    if args.batch and args.seconds >= 1800 and shutil.disk_usage(ROOT).free < 24 * 1024**3:
        raise RuntimeError("批量长测需预留至少 24 GiB 本机空间")
    if shutil.disk_usage(ROOT).free < 8 * 1024**3:
        raise RuntimeError("本机临时卷可用空间不足 8 GiB")
    args.output.mkdir(parents=True, exist_ok=False)
    (ROOT / "target").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="temperature-", dir=ROOT / "target") as base:
        tmp = Path(base)
        (tmp / "target").mkdir()
        cp = compile_probe(tmp)
        flags = ["-Xmx2048m", "-XX:ActiveProcessorCount=4", "-Dfile.encoding=UTF-8"]
        if args.batch:
            flags.extend(["-Dload.batch=true", "-Dload.rate=" + str(args.rate)])
        if args.stages:
            flags.append("-Dload.stages=true")
        if args.reuse_canonical:
            flags.append("-Dload.reuseCanonical=true")
        if args.recover:
            flags.append("-Dload.recover=true")
        if args.small_segment:
            flags.append("-Dload.transactionSegmentBytes=1048576")
        cmd = ["java", *flags, "-ea", "-Dload.snapshot=" + str(SNAPSHOT), cp,
               "io.gewu.platform.worker.commit.TemperatureCapacity", args.output, args.scenario,
               str(args.seconds), str(args.cooldown)]
        env = {k: v for k, v in os.environ.items()
               if k.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"}}
        env["GEWU_JOURNAL_KAFKA_LIBS"] = str(args.kafka)
        metadata = dict(commit=subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
                        classes={name: class_digest(name) for name in
                                 ("contracts", "contract-json", "execution-plan", "worker-service")},
                        inputs={p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                                for p in [*SOURCES, Path(__file__), SNAPSHOT]},
                        cpu=platform.processor(), logical=psutil.cpu_count(), physical=psutil.cpu_count(False),
                        ram=psutil.virtual_memory().total, system=platform.platform(), flags=flags,
                        excludedWorkspace=args.exclude, smoke=args.smoke,
                        java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT,
                                                     env=env, text=True).splitlines()[0])
        (args.output / "environment.json").write_text(json.dumps(metadata, indent=2), encoding="utf8")
        if not args.smoke:
            while concurrent(args.exclude):
                print("等待同机换版演练结束", flush=True)
                time.sleep(15)
        with (args.output / "probe.log").open("xb") as log:
            with subprocess.Popen(cmd, cwd=tmp, env=env, stdout=log, stderr=subprocess.STDOUT) as process:
                record(process, args.output, args.exclude, tmp)
                if process.wait():
                    # 独占卷退出即回收，保留 broker 端失败日志，不能只看到客户端超时。
                    for log_file in (tmp / "target").glob("journal-*/*.log"):
                        shutil.copyfile(log_file, args.output / log_file.name)
                    raise RuntimeError("执行失败，请检查 " + str(args.output / "probe.log"))
        # 驱动完成和容量达标分开表达。原始曲线在失败时也留在本轮独占目录。
        print((args.output / "end.json").read_text(encoding="utf8"), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kafka", type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--output", type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--scenario", choices=["steady", "hot", "diagnosis", "trial"], default="steady")
    parser.add_argument("--seconds", type=int, default=3600)
    parser.add_argument("--cooldown", type=int, default=30)
    parser.add_argument("--batch", action="store_true", help="双目标独立批量交付")
    parser.add_argument("--recover", action="store_true", help="单段排空后换权重放并逐项核对已确认责任")
    parser.add_argument("--rate", type=int, default=5000, help="批量模式每秒输入，须为 100 的倍数")
    parser.add_argument("--smoke", action="store_true", help="仅用于不计入正式结果的短测")
    parser.add_argument("--small-segment", action="store_true", help="仅短测复现事务状态段滚动")
    parser.add_argument("--stages", action="store_true", help="采集分阶段耗时与每批首尾供给时标")
    parser.add_argument("--reuse-canonical", action="store_true", help="复用原批规范 JSON，省略即按旧路径准备")
    parser.add_argument("--exclude", help="同机错峰的工作区目录名，all-builds 按独立校准规则检查其他构建与压测")
    options = parser.parse_args()
    if options.reuse_canonical and not options.batch:
        parser.error("规范原文对照仅用于流水批量协议")
    if options.stages and not options.batch:
        parser.error("分段计时仅用于流水批量协议")
    if options.rate not in range(100, 5001, 100) or (not options.batch and options.rate != 5000):
        parser.error("仅批量模式可改速率，须为 100 至 5000 的整百数")
    if options.batch and options.scenario not in {"steady", "hot"}:
        parser.error("批量模式仅支持均匀和同键")
    if options.recover and (not options.batch or options.scenario != "steady" or options.rate * options.seconds > 100000):
        parser.error("重放仅用于单段均匀批量对照，计量输入最多十万条")
    if options.smoke and options.seconds > 10:
        parser.error("短测最多 10 秒")
    if options.small_segment and not options.smoke:
        parser.error("小段故障复现仅限短测")
    run(options)
