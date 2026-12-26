"""仅用于独占回环环境。按单规则、多规则、订阅、备份、热点、组合故障逐项增加负载。"""
import argparse
import base64
import csv
import hashlib
import http.client
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

import psutil

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
WORKER = ROOT / "worker-service"
DDL = WORKER / "src/main/resources/db/clickhouse/raw_kafka_message.sql"
PROFILES = ("single", "multi", "subscribe", "backup", "hot", "mixed")


def compile_probe(tmp):
    target = WORKER / "target"
    xml, = (target / "surefire-reports").glob("TEST-*.HttpDeliveryTest.xml")
    suite = ET.parse(xml).getroot()
    if not int(suite.get("tests")) or any(int(suite.get(k)) for k in ("failures", "errors", "skipped")):
        raise RuntimeError("HttpDeliveryTest required")
    cp = suite.find(".//property[@name='java.class.path']").get("value")
    paths = [tmp, target / "test-classes", target / "classes", *cp.split(os.pathsep)]
    args = tmp / "classes.args"
    args.write_text('-cp "' + os.pathsep.join(map(str, paths)).replace("\\", "/") + '"', encoding="utf8")
    subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "@" + str(args),
                    "-d", tmp, HERE / "MixedCapacity.java"], cwd=ROOT, check=True)
    return "@" + str(args)


def sql(port, statement, database="default"):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=120)
    try:
        conn.request("POST", "/?database=" + database, statement.encode(), {
            "X-ClickHouse-User": os.environ["RAW_TEST_USER"], "X-ClickHouse-Key": os.environ["RAW_TEST_PASSWORD"]})
        result = conn.getresponse()
        if result.status != 200 or result.getheader("X-ClickHouse-Exception-Code"):
            raise RuntimeError("ClickHouse query failed " + str(result.status))
        return result.read().decode()
    finally:
        conn.close()


def verify_archive(port, database, output, hot):
    source = json.loads((output / "start.json").read_text())["source"]
    end = json.loads((output / "end.json").read_text())
    data = sql(port, "SELECT space_id,source_instance_id,kafka_partition,kafka_offset,payload_base64 "
                     "FROM raw_kafka_message ORDER BY kafka_offset FORMAT TabSeparated", database)
    digest = hashlib.sha256()
    rows = 0
    for line in data.splitlines():
        space, origin, part, offset, payload = line.split("\t")
        i = rows
        pump = 2 if i % (10 if hot else 2) == 0 else 1
        inlet = 180 + i % 17
        expected = json.dumps(dict(pump=pump, inlet=inlet, outlet=inlet + 50 + i % 71), separators=(",", ":"))
        if (space, origin, part, int(offset), base64.b64decode(payload, validate=True)) != (
                "plant-a", source, "0", i, expected.encode()):
            raise ValueError("raw archive mismatch " + str(i))
        digest.update(line.encode() + b"\n")
        rows += 1
    # 停止会打断最后一次保存与组提交，最多允许多出一批，单独列账。
    if not 0 < end["raw"] <= rows <= min(end["accepted"], end["raw"] + 64):
        raise ValueError(f"archive rows={rows} group={end['raw']}")
    return dict(rows=rows, unconfirmed=rows - end["raw"], sha256=digest.hexdigest())


def concurrent(exclude):
    count = 0
    for proc in psutil.process_iter(["name", "cmdline", "cwd"]):
        if (proc.info["name"] or "").lower().removesuffix(".exe") in {"java", "python", "node", "nginx"}:
            paths = [proc.info["cwd"] or "", *(proc.info["cmdline"] or [])]
            if any("/" + key.lower() + "/" in p.lower().replace("\\", "/") + "/" for key in exclude for p in paths):
                count += 1
    return count


def record(proc, output, exclude):
    probe = psutil.Process(proc.pid)
    with (output / "host.csv").open("x", newline="") as file:
        writer = csv.writer(file, lineterminator="\n")
        writer.writerow(["unixMs", "cpuPct", "availableMiB", "probeMiB", "brokerMiB", "otherRuns"])
        psutil.cpu_percent()
        while proc.poll() is None:
            try:
                rss = probe.memory_info().rss
                broker = sum(p.memory_info().rss for p in probe.children())
            except psutil.NoSuchProcess:
                continue
            writer.writerow([time.time_ns() // 1000000, psutil.cpu_percent(),
                             psutil.virtual_memory().available >> 20, rss >> 20, broker >> 20, concurrent(exclude)])
            file.flush()
            time.sleep(1)


def run(args):
    if not (args.kafka / "kafka_2.13-4.1.2.jar").is_file() or not 6 <= args.seconds <= 3600 or args.seconds % 3:
        raise ValueError("need Kafka 4.1.2 and duration divisible by three")
    if shutil.disk_usage(ROOT).free < 8 * 1024**3:
        raise RuntimeError("insufficient local disk")
    while concurrent(args.exclude):
        print("等待同机联验结束", flush=True)
        time.sleep(15)

    out = args.output
    out.mkdir(parents=True, exist_ok=False)
    env = {k: v for k, v in os.environ.items()
           if k.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"}}
    env["GEWU_JOURNAL_KAFKA_LIBS"] = str(args.kafka)
    database = "gewu_mixed_test_" + uuid.uuid4().hex
    backup = args.profile in ("backup", "hot", "mixed")
    # 小时轮同时保留原事件、三个运行的提交前缀和两端效果。禁止清空历史换取表面吞吐。
    heap = 4096 if args.seconds == 3600 else 2048
    flags = [f"-Xmx{heap}m", "-XX:ActiveProcessorCount=4", "-Dfile.encoding=UTF-8", "-ea"]
    meta = dict(commit=subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
                cpu=platform.processor(), logical=psutil.cpu_count(), physical=psutil.cpu_count(False),
                ram=psutil.virtual_memory().total, system=platform.platform(), flags=flags, exclude=args.exclude,
                java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT,
                                             env=env, text=True).splitlines()[0],
                inputs={p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in
                        [Path(__file__), HERE / "MixedCapacity.java", DDL, args.kafka / "kafka_2.13-4.1.2.jar",
                         WORKER / "target/worker-service-0.1.0-SNAPSHOT.jar"]})
    if backup:
        if not args.clickhouse_port:
            raise ValueError("exclusive loopback ClickHouse required")
        meta.update(clickhouse=sql(args.clickhouse_port, "SELECT version()").strip(), database=database)
        sql(args.clickhouse_port, "CREATE DATABASE " + database)
        sql(args.clickhouse_port, DDL.read_text(encoding="utf8"), database)
        env.update(MIXED_PORT=str(args.clickhouse_port), MIXED_DATABASE=database)
    (out / "environment.json").write_text(json.dumps(meta, indent=2), encoding="utf8")
    with tempfile.TemporaryDirectory(dir=ROOT / "target", prefix="mixed-") as base:
        tmp = Path(base)
        (tmp / "target").mkdir()
        cmd = ["java", *flags, compile_probe(tmp), "io.gewu.platform.worker.commit.MixedCapacity",
               out, args.profile.upper(), str(args.seconds), str(args.cooldown)]
        with (out / "probe.log").open("xb") as log:
            with subprocess.Popen(cmd, cwd=tmp, env=env, stdout=log, stderr=subprocess.STDOUT) as proc:
                record(proc, out, args.exclude)
                if proc.wait():
                    for path in (tmp / "target").glob("journal-*/*.log"):
                        shutil.copyfile(path, out / path.name)
                    raise RuntimeError("probe failed, see " + str(out / "probe.log"))
    if backup:
        report = verify_archive(args.clickhouse_port, database, out, args.profile in ("hot", "mixed"))
        (out / "archive.json").write_text(json.dumps(report))
    print((out / "end.json").read_text(), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kafka", type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--output", type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--profile", choices=PROFILES, default="mixed")
    parser.add_argument("--seconds", type=int, default=3600)
    parser.add_argument("--cooldown", type=int, default=30, choices=range(1, 121), metavar="1..120")
    parser.add_argument("--clickhouse-port", type=int)
    parser.add_argument("--exclude", action="append", default=["m2-c56"])
    run(parser.parse_args())
