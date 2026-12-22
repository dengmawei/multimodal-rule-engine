"""实时均温定速与阶梯负载。仅在本轮新建的环境取样，不复用服务或库。"""
import argparse
from datetime import datetime, timezone
import gzip
import json
from pathlib import Path
import subprocess
import tempfile
import time

from confluent_kafka import Producer
import psutil

from fixture import Environment, HOST, PLATFORM, check, digest, write
from point_accounts import journal_connection, read_entries, reconcile_entries
from point_load import artifacts, message
from point_workbench import browser, setup
from run import inventory

BASE = "f8b88ca4d24b6422a7df4e4a982179e6a0da4b84"
PLAN = (("warmup", 5, 20), ("steady", 5, 600), ("step10", 10, 30),
        ("step20", 20, 30), ("step40", 40, 30), ("step80", 80, 30))
SHORT_PLAN = (("warmup", 5, 20), ("steady", 5, 30), ("step10", 10, 30), ("fault", 5, 10))
LOST_WRITE = 552  # 前三段 550 帧，首帧缺员，故障段第三笔落盘后断开。
SECOND = 1_000_000
EXPORT = "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED"


class MeteredEnvironment(Environment):
    def start(self, name, command, *args, **kwargs):
        if name == "control-service":
            classes = self.root / "probe"
            classes.mkdir()
            source = Path(__file__).with_name("PointIntakeProbe.java")
            subprocess.run(["javac", EXPORT, "-encoding", "UTF-8", "-d", classes, source], check=True)
            manifest = write(self.root / "probe.mf", "Premain-Class: PointIntakeProbe\n")
            jar = self.root / "probe.jar"
            subprocess.run(["jar", "cfm", jar, manifest, "-C", classes, "."], check=True)
            command = [command[0], EXPORT, f"-javaagent:{jar}={self.root / 'intake.log'}", *command[1:]]
        if name == "nacos" and self.tools.loopback:
            command = [command[0], EXPORT, f"-javaagent:{self.tools.loopback}", *command[1:]]
        child = super().start(name, command, *args, **kwargs)
        if name == "nacos":
            self.registry = psutil.Process(child.pid)
            self.check_bind()
        return child

    def check_bind(self):
        ports = [s.laddr for s in self.registry.net_connections("tcp") if s.status == "LISTEN"]
        check(ports and all(p.ip == HOST for p in ports), "nonlocal registry listener")
        self.facts.setdefault("registryLoopback", []).append(len(ports))


def frozen(tools):
    # 驱动可复制到基线目录。拒绝将其它提交或改过的生产源码标成同一对照。
    version = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=PLATFORM, text=True).strip()
    expected = tools.short_commit or BASE
    check(version == expected, "build and run in the frozen checkout")
    subprocess.run(["git", "diff", "--quiet", expected, "--", ".", ":(exclude)build-support",
                    ":(exclude)docs", ":(exclude)evidence"], cwd=PLATFORM, check=True)
    data = inventory(tools)
    return dict(commit=version, tools=data, artifacts=artifacts(), memory=psutil.virtual_memory().total,
                cores=psutil.cpu_count(logical=False), threads=psutil.cpu_count(),
                loopback=digest(tools.loopback.read_bytes()) if tools.loopback else None,
                probe=digest(Path(__file__).with_name("PointIntakeProbe.java").read_bytes()),
                driver=digest(Path(__file__).read_bytes()))


def overload(samples, period):
    # 截止仍欠超过一秒的输入量，且最后二十秒净增超过一秒，过滤有界批次波动。
    end = period["start"] + period["seconds"] * SECOND
    def pending(before):
        _, received, _, committed, _, ack = next(row for row in reversed(samples) if row[0] < before)
        return received - committed + max(0, committed - 1) - ack
    return pending(end) - pending(end - 20 * SECOND) > period["rate"]


def sample(proof, resources, intake, db, plan=PLAN, target=None):
    topic, operation = proof["topic"], proof["operation"]
    producer = Producer({"bootstrap.servers": resources["endpoint"], "acks": "all", "linger.ms": 0})
    producer.list_topics(topic, timeout=10)
    records, entries, samples = proof["records"], proof["entries"], proof["samples"]
    taken = committed = reserved = ack = 0
    tail = b""
    zero = time.perf_counter_ns()

    def now():
        return (time.perf_counter_ns() - zero) // 1000

    def send(offset):
        raw = message(offset)
        received = []
        sent = now()
        producer.produce(topic, raw.encode(), partition=0, on_delivery=lambda err, msg:
                         received.append(None if err else (msg.topic(), msg.partition(), msg.offset())))
        check(producer.flush(10) == 0 and received == [(topic, 0, offset)], "broker mismatch")
        proof["producer"].append([sent, now()])
        records.append(dict(alias=offset, partition=0, offset=offset, raw=raw))

    for name, rate, seconds in plan:
        first = len(records)
        end = first + rate * seconds
        start = now()
        cutoff = start + seconds * SECOND
        period = dict(name=name, first=first, rate=rate, seconds=seconds, start=start)
        proof["periods"].append(period)
        report = start + 10 * SECOND
        last_change = start
        print(name, start, flush=True)
        while True:
            if len(records) < end and now() >= start + (len(records)-first) * SECOND // rate:
                send(len(records))

            # 先读已提交的单表增量，再取探针完整行。先行的取数可见后才可能提交。
            changes = read_entries(db, operation, len(entries))
            entries.extend(changes)
            for entry in changes:
                if entry["candidate"]:
                    committed += 1
                elif entry["delivery"]:
                    if entry["delivery"]["reply"] is None:
                        reserved += 1
                    else:
                        ack += 1
            *lines, tail = (tail + intake.read()).split(b"\n")
            stamp = now()
            for line in lines:
                origin, source, *offsets = line.decode().split()
                check((origin, source) == (topic, proof["sourceInstance"]), "foreign reader")
                check(0 < len(offsets) <= proof["batch"] and
                      offsets == [f"0/{taken+i}" for i in range(len(offsets))], "intake gap or duplicate")
                proof["batches"].append([stamp, taken, len(offsets)])
                taken += len(offsets)
            row = [stamp, len(records), taken, committed, reserved, ack]
            samples.append(row)
            check(0 <= ack <= reserved <= max(0, committed - 1) and committed <= taken <= len(records),
                  "inconsistent intake or journal progress")
            if changes or lines:
                last_change = stamp
            if stamp >= report:
                print(name, (report-start)//SECOND, row, flush=True)
                report += 10 * SECOND

            if name == "fault":
                fault = proof.setdefault("fault", {})
                if not fault and (target / "lost-receipt").exists():
                    fault.update(lost=now(), effect=(target / "lost-receipt").read_text())
                # 最后一帧也要在阻塞期间提交。必须实际观察到多次查证，不能只等固定时间。
                if fault and "resume" not in fault and committed == end and (target / "blocked.log").exists():
                    if len((target / "blocked.log").read_text().splitlines()) >= 2:
                        check(ack == LOST_WRITE-1 and reserved == LOST_WRITE, "overtook unknown receipt")
                        fault["held"] = row
                        write(target / "lookup-resumed", "ready")
                        fault["resume"] = now()
            if stamp >= cutoff and committed == end and ack == end-1:
                check(not tail, "partial intake record")
                period["drained"] = stamp
                print("end", name, row, flush=True)
                break
            check(stamp - last_change < 60 * SECOND and stamp < cutoff + 600 * SECOND, "progress timeout")
            due = start + (len(records)-first) * SECOND // rate if len(records) < end else cutoff
            time.sleep(min(40_000, max(0, due-now()) if stamp < cutoff else 40_000) / SECOND)
        if plan == PLAN and name.startswith("step") and overload(samples, period):
            break


def run(env, batch, folder, plan=PLAN):
    resources = {}
    lost = LOST_WRITE if plan == SHORT_PLAN else 0
    _, data = setup(env, lifecycle=resources, load=dict(batch=batch, lost=lost))
    graph = browser(data, folder, "create")["graph"]
    operation = browser(data, folder, "publish", graph=graph)["run"]
    snapshot = data["snapshot"]
    proof = dict(profile="staircase", batch=batch, operation=operation, graph=graph, snapshot=snapshot,
                 sourceInstance=snapshot["stream"]["ref"]["sourceInstanceId"], topic=resources["topic"],
                 records=[], entries=[], samples=[], periods=[], batches=[], producer=[], environment=env.facts)
    try:
        with journal_connection(resources) as db, (env.root / "intake.log").open("rb") as intake:
            sample(proof, resources, intake, db, plan, env.root / "A")
            check(not read_entries(db, operation, len(proof["entries"])), "extra entries")
        env.check_bind()
        reconcile_entries(proof, env.root / "A")
        if lost:
            for name, file in (("lookups", "lookup-requests.log"), ("denied", "blocked.log")):
                proof["fault"][name] = (env.root / "A" / file).read_text().splitlines()
    except Exception:
        save(folder / "incomplete.json.gz", proof)
        raise
    return proof


def save(file, proof):
    with gzip.open(file, "xt", encoding="utf-8", compresslevel=5) as stream:
        json.dump(proof, stream, separators=(",", ":"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--short-commit", help="按完整提交号复跑调度短测，仅批量 2")
    parser.add_argument("--repeat-2", action="store_true", help="仅补测批量 2，输出到新目录")
    for key in ("mysql", "kafka", "redis", "nacos", "nginx", "minio", "output", "loopback"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=key != "loopback")
    args = parser.parse_args()
    args.graph_minio = args.minio
    check(not args.output.is_relative_to(PLATFORM.parent), "private output required")
    args.output.mkdir(parents=True, exist_ok=False)
    baseline = frozen(args)
    write(args.output / "environment.json", json.dumps(baseline, indent=2))
    plan = SHORT_PLAN if args.short_commit else PLAN
    for batch in ((2,) if args.repeat_2 or args.short_commit else (2, 16)):
        folder = args.output / f"batch-{batch}"
        folder.mkdir()
        with tempfile.TemporaryDirectory(prefix="point-", dir="\\\\?\\" + str(args.output.parent)) as root:
            env = MeteredEnvironment(Path(root[4:]), args)
            env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
            env.facts["startedUtc"] = datetime.now(timezone.utc).isoformat()
            try:
                proof = run(env, batch, folder, plan)
            finally:
                env.close()
        check(not env.root.exists() and frozen(args) == baseline, "cleanup or artifact drift")
        env.facts.update(finishedUtc=datetime.now(timezone.utc).isoformat(), childrenExited=len(env.children),
                         privateDirectoryRemoved=True)
        save(folder / "run.json.gz", proof)
        print("verified", batch, len(proof["records"]), flush=True)


if __name__ == "__main__":
    main()
