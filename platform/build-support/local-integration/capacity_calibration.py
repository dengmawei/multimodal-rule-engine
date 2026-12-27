"""分轮校准供给与接收。独立进程只监听回环临时端口，结果不能代替真实服务容量。"""
import argparse
import csv
import gzip
import hashlib
import json
import multiprocessing
import os
import platform
import socket
import subprocess
import threading
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from itertools import zip_longest
from pathlib import Path
from time import perf_counter_ns as clock

import psutil

from capacity_baseline import RATE, SECOND, digest, require

ROUNDS = {"source-single": 10, "source-mixed": 62, "target-single": 10, "target-mixed": 62}
COLUMNS = "phase branch first count dueNs sendNs sentNs receiveNs bookedNs ackNs sha256".split()
STAGES = ["dueNs", "sendNs", "sentNs", "receiveNs", "bookedNs", "ackNs"]
LOOPBACK = "127.0.0.1"


def schedule(mode, seconds):
    """每 10 ms 一个即时批次。整分另有 101 批同时到期，不挪动到期时刻。"""
    for sec in range(-4, seconds):
        phase = "cold" if sec < -2 else "warm" if sec < 0 else "measure"
        if mode == "target-mixed" and sec > 0 and sec % 5 == 0:
            yield phase, "snapshot", sec // 5 * 100, 100, sec * SECOND
            if sec % 60 == 0:
                for start in range(0, 10000, 100):
                    yield phase, "energy", sec // 60 * 10000 + start, 100, sec * SECOND
        branch = "input" if mode.startswith("source") else (
            "temperature" if mode.endswith("single") else "pressure")
        for offset in range(0, RATE, 50):
            yield phase, branch, (sec + 4) * RATE + offset, 50, sec * SECOND + offset * SECOND // RATE


def payload(mode, branch, index):
    if branch == "input":
        device = index % 100 * 100 + index // 100 % 100
        points = {"de": 20 + index % 37}
        if mode == "source-mixed":
            points.update(inlet=0.5, outlet=1.2, power=60)
        body = dict(deviceId=f"D{device}", timestamp=1767225600000 + index // 5,
                    sequence=index, properties=points)
        size = 1000
    else:
        # 只模拟效果的身份和体积，不调用平台计算，也不拿固定值做业务验算。
        body = dict(target="local", branch=branch, sequence=index, revision=1, value=1)
        size = 256
    encoded = json.dumps(body, separators=(",", ":")).encode("utf8")
    require(len(encoded) <= size, "报文过长")
    return encoded.ljust(size)


def peer(listener, mode, seconds):
    """每批完整读到后标记接收，逐项核对并记入本轮内存账本，再返回整批摘要。"""
    seen = set()
    with listener:
        connection, _ = listener.accept()
    with connection, connection.makefile("rb") as data:
        connection.settimeout(10)
        connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        for _, branch, first, count, _ in schedule(mode, seconds):
            width = 1000 if branch == "input" else 256
            batch = data.read(width * count)
            received = clock()
            require(len(batch) == width * count, "来源或目标断流")
            for n in range(count):
                body = json.loads(batch[n * width:(n + 1) * width])
                key = (body.get("branch", "input"), body["sequence"])
                require(key == (branch, first + n) and key not in seen, "效果重复或身份错误")
                seen.add(key)
            booked = clock()
            fingerprint = hashlib.sha256(batch).hexdigest()
            connection.sendall(f"{received},{booked},{fingerprint}\n".encode())


def collect(connection):
    rows = []
    with connection.makefile("rb") as data:
        for line in data:
            ack = clock()
            received, booked, fingerprint = line.decode().strip().split(",")
            rows.append((int(received), int(booked), ack, fingerprint))
    return rows


def send(connection, mode, seconds, start):
    """绝对时间调度。迟到照原计划补发。回执由独立线程读取，发送阻塞单列。"""
    sends = []
    for phase, branch, first, count, due in schedule(mode, seconds):
        delay = start + due - clock()
        if delay > 0:
            time.sleep(delay / SECOND)
        batch = b"".join(payload(mode, branch, n) for n in range(first, first + count))
        before = clock()
        connection.sendall(batch)
        sent = clock()
        sends.append((phase, branch, first, count, due, before - start, sent - start,
                      hashlib.sha256(batch).hexdigest()))
    connection.shutdown(socket.SHUT_WR)
    return sends


def conflicts(ignore=()):
    """只保留可能并发的构建/压测数量，不写入其他进程路径和参数。"""
    count = 0
    for proc in psutil.process_iter(["pid", "name"]):
        if proc.pid == os.getpid() or proc.pid in ignore:
            continue
        name = (proc.info["name"] or "").lower().split(".")[0]
        if name in ("java", "javac", "mvn", "gradle"):
            count += 1
        elif name in ("node", "python", "python3"):
            try:
                command = " ".join(proc.cmdline()).lower()
                if any(x in command for x in ("vite", "playwright", "vitest", "npm-cli", "tsc",
                                               "capacity.py", "_load.py", "capacity_calibration.py")):
                    count += 1
            except psutil.NoSuchProcess:
                continue
            except psutil.AccessDenied:
                count += 1
    return count


def sample(stop, path, start, pid):
    psutil.cpu_percent()
    with path.open("w", newline="", encoding="utf8") as file:
        writer = csv.writer(file)
        writer.writerow(["ns", "cpuPct", "freeBytes", "senderRSS", "peerRSS", "otherBuilds"])
        while not stop.is_set():
            try:
                rss = psutil.Process(pid).memory_info().rss
            except psutil.NoSuchProcess:
                rss = 0
            writer.writerow([clock() - start, psutil.cpu_percent(), psutil.virtual_memory().available,
                             psutil.Process().memory_info().rss, rss, conflicts()])
            file.flush()
            stop.wait(0.5)


def run(folder, mode, seconds):
    folder.mkdir()
    require(not conflicts(), "有并发构建或压测，另选独占时段")
    with socket.socket() as listener:
        listener.bind((LOOPBACK, 0))
        listener.listen(1)
        listener.settimeout(15)
        address = listener.getsockname()
        process = multiprocessing.get_context("spawn").Process(target=peer, args=(listener, mode, seconds))
        process.start()
        stop = threading.Event()
        try:
            with socket.create_connection(address, timeout=10) as connection, ThreadPoolExecutor(2) as pool:
                connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                start = clock() + 5 * SECOND
                metadata = dict(mode=mode, seconds=seconds, port=address[1], startCounterNs=start,
                                startUtcNs=time.time_ns() + start - clock())
                save(folder / "run.json", metadata)
                monitor = pool.submit(sample, stop, folder / "host.csv", start, process.pid)
                receipts = pool.submit(collect, connection)
                try:
                    sends = send(connection, mode, seconds, start)
                    replies = receipts.result(timeout=15)
                finally:
                    stop.set()
                monitor.result()
            process.join(10)
            require(process.exitcode == 0, "接收进程失败")
        finally:
            stop.set()
            if process.is_alive():
                process.terminate()
                process.join(5)

    with gzip.open(folder / "frames.csv.gz", "wt", encoding="utf8", newline="") as data:
        writer = csv.writer(data)
        writer.writerow(COLUMNS)
        for entry, reply in zip_longest(sends, replies):
            require(entry and reply and entry[-1] == reply[-1], "漏回执或摘要不符")
            writer.writerow([*entry[:-1], *(t - start for t in reply[:3]), reply[-1]])


def p99(values):
    return sorted(values)[(len(values) * 99 + 99) // 100 - 1]


def review(folder, mode, seconds):
    """按应发计划核对每一批的身份区间及正文摘要。统计实时时窗，禁止把晚到补入截止。"""
    metadata = json.loads((folder / "run.json").read_text(encoding="utf8"))
    require(metadata["mode"] == mode and metadata["seconds"] == seconds, "轮次不匹配")
    raw = folder / "frames.csv.gz"
    curve = defaultdict(Counter)
    phases = defaultdict(Counter)
    times = defaultdict(list)
    lateness = defaultdict(list)
    last = {}
    with gzip.open(raw, "rt", encoding="utf8", newline="") as data:
        for plan, row in zip_longest(schedule(mode, seconds), csv.DictReader(data)):
            require(plan and row, "漏回执或多余记录")
            phase, branch, first, count, due = plan
            require([row[c] for c in COLUMNS[:5]] == list(map(str, plan)), "阶段、到期或身份区间错误")
            body = b"".join(payload(mode, branch, n) for n in range(first, first + count))
            require(row["sha256"] == hashlib.sha256(body).hexdigest(), "回执与计划正文不符")
            stamps = [int(row[k]) for k in STAGES]
            _, before, sent, received, booked, ack = stamps
            require(due <= before <= sent and before <= received <= booked <= ack, "时钟倒退")
            key = phase + "/" + branch
            counters = phases[key]
            counters["planned"] += count
            cutoff = {"cold": -2, "warm": 0, "measure": seconds}[phase] * SECOND
            for k, t in zip(STAGES, stamps):
                require(k not in last or t >= last[k], "阶段时间倒退")
                last[k] = t
                curve[t // SECOND][k] += count
                if t < cutoff:
                    counters[k] += count
            counters["finalAck"] += count
            counters["maxSendBlockNs"] = max(counters["maxSendBlockNs"], sent - before)
            counters["lastAckNs"] = ack
            times[key].extend([ack - before] * count)
            lateness[key].extend([before - due] * count)
    for key, stats in phases.items():
        duration = seconds if key.startswith("measure/") else 2
        stats.update(sendP99LagNs=p99(lateness[key]), roundTripP99Ns=p99(times[key]),
                     peakLagNs=max(lateness[key]), sentRate=round(stats["sentNs"] / duration, 2),
                     plannedRate=round(stats["planned"] / duration, 2),
                     unconfirmedAtCutoff=stats["planned"] - stats["ackNs"])

    with (folder / "host.csv").open(encoding="utf8") as data:
        samples = list(csv.DictReader(data))
    require(int(samples[0]["ns"]) < -4 * SECOND and int(samples[-1]["ns"]) > (seconds - 2) * SECOND,
            "主机采样不足")
    cpu = [float(s["cpuPct"]) for s in samples[1:]]
    return dict(rawSha256=digest(raw), hostSha256=digest(folder / "host.csv"),
                runSha256=digest(folder / "run.json"), columns=["second", *STAGES],
                overlapSamples=sum(int(s["otherBuilds"]) > 0 for s in samples),
                cpuMeanPct=round(sum(cpu) / len(cpu), 2), cpuPeakPct=max(cpu), phases=phases,
                perSecond=[[i, *(curve[i][k] for k in STAGES)] for i in range(-4, max(curve) + 1)])


def save(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf8")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("--verify", action="store_true", help="只读复查已归档四轮")
    args = parser.parse_args()
    root = args.folder
    if not args.verify:
        root.mkdir(parents=True)
        save(root / "environment.json", dict(
            utc=datetime.now(timezone.utc).isoformat(), os=platform.platform(), cpu=platform.processor(),
            cores=psutil.cpu_count(logical=False), logical=os.cpu_count(), memory=psutil.virtual_memory().total,
            python=platform.python_version(), psutil=psutil.__version__, clock=vars(time.get_clock_info("perf_counter")),
            code=subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
            toolSha256=digest(Path(__file__))))
    for mode, seconds in ROUNDS.items():
        folder = root / mode
        if not args.verify:
            run(folder, mode, seconds)
        report = review(folder, mode, seconds)
        path = folder / "summary.json"
        if args.verify:
            require(json.loads(path.read_text(encoding="utf8")) == report, "复算与摘要不同")
        else:
            save(path, report)
        print(mode, report["phases"], flush=True)
        require(not report["overlapSamples"], "有并发构建或压测，保留此轮并错峰重跑")


if __name__ == "__main__":
    main()
