"""每条链使用新部署，先从工作台登记文件或受控分页目录，再执行既有联验和独立回读。"""
import argparse
from datetime import datetime, timezone
from http.client import HTTPException
import json
import os
from pathlib import Path
import subprocess
import tempfile
from unittest.mock import patch
from urllib.parse import urlencode

import psutil

from directory import LocalEnvironment, catalog_host, proxy, here, ui, fixture
from fixture import PLATFORM, UnexpectedStatus, check, digest, request, write
from rehearsal.proxy_evidence import Trace, instrument
import point_dependencies
import point_transfer
import pressure_batch
import run_diagnosis


class Diagnosis(LocalEnvironment, run_diagnosis.DiagnosisEnvironment):
    """保留回环限制和诊断探针各自的启动逻辑。"""


def save(file, data):
    write(file, json.dumps(data, ensure_ascii=False, indent=2) + "\n")


def register(env, gateway, space, tokens, topic, stream, mappings):
    mode, output = env.tools.mode, env.tools.output
    base = f"/api/control/spaces/{space}/acquisition/"
    headers = {"Authorization": "Bearer " + tokens["reader"]}
    origin = json.loads(request(gateway, base + "source?topic=" + topic, headers=headers))
    source = dict(spaceId=space, sourceInstanceId=origin["sourceInstanceId"])
    stream["ref"].update(source)
    fields = {f["pointCode"]: f for f in stream["fields"]}
    items = [dict(deviceId=device, deviceName=device, pointName=code, field=fields[code])
             for device, code, _ in mappings]
    size, remainder = divmod(len(items), 3)
    check(not remainder and 0 < size <= 100, "expected three equal pages")
    pages = [dict(formatVersion=1, source=source, snapshotVersion="7", pageNumber=i+1,
                  pageSize=size, totalPoints=len(items), items=items[i*size:(i+1)*size]) for i in range(3)]
    write(output / "catalog.jsonl", "".join(json.dumps(page) + "\n" for page in pages))
    query = {key: stream["ref"][key] for key in ("streamId", "streamRevision", "parserRevision")}
    sessions = []
    with catalog_host(gateway, source, pages, tokens) as peer:
        number = proxy(env, gateway, peer if mode == "hybrid" else None)
        for role in ("reader", "writer"):
            payload = dict(port=number, role=role, stream=stream, mode=mode, output=str(output),
                           token=tokens[role], mappings=mappings, record=True,
                           pages=pages if mode == "local" else None)
            raw = subprocess.check_output(["node", here / "directory.mjs"], cwd=ui, timeout=240,
                                          input=json.dumps(payload).encode())
            sessions.append(json.loads(raw))
            if role == "reader":
                denied = request(gateway, base + "catalog?" + urlencode(query), headers=headers, expected=404)
                check(json.loads(denied)["code"] == "STREAM_NOT_FOUND", "denied write changed directory")

    # 另开只读请求逐设备翻页，物理实例、字段和点号缺一不可。
    actual = []
    codes = {f["fieldPath"]: c for c, f in fields.items()}
    while True:
        response = json.loads(request(gateway, base + "catalog?" + urlencode(query), headers=headers))
        check(response["stream"] == stream, "stream changed")
        actual.extend([p["deviceId"], codes[p["fieldPath"]], p["acquisitionPointId"]] for p in response["points"])
        if response["nextAfter"] is None:
            break
        check(len(actual) < len(mappings) and response["nextAfter"] != query.get("after"), "catalog cursor")
        query["after"] = response["nextAfter"]
    check(sorted(actual) == sorted(mappings), "catalog mismatch")
    audit = (env.root / "review/logs/review.log").read_text().splitlines()
    rows = [line.split() for line in audit if "/api/" in line or "/v1/" in line]
    check(all(status == upstream for _, _, status, upstream in rows), "proxy status mismatch")
    check([int(status) for _, path, status, _ in rows if path.startswith("/v1/")] ==
          [s for session in sessions for _, s in session["external"]], "page audit")
    save(output / "directory.json", dict(mode=mode, origin=origin, sessions=sessions, stream=stream,
         points=actual, proxy=number, gateway=gateway, audit=rows))
    return stream


def temperature(env, gateway, space, tokens, topic):
    stream = json.loads((PLATFORM / "build-verification/src/test/resources/point-contracts/v1/stream.json").read_bytes())
    mappings = [[f"D{i}", c, f"cp{i}{c}"] for i in range(1, 4) for c in ("de", "nde")]
    return register(env, gateway, space, tokens, topic, stream, mappings)


def dependencies(env, gateway, space, tokens, topic):
    stream = fixture(env.tools.mode + "/stream.json")
    mappings = [[device, c, prefix+"."+c] for device, prefix in
                (("device", "raw"), ("D102", "D102"), ("D103", "D103")) for c in ("inlet", "outlet")]
    return register(env, gateway, space, tokens, topic, stream, mappings)


def pressure(env, gateway, space, writer, reader, rows):
    stream = fixture(env.tools.mode + "/stream.json")
    devices = ["D" + row["pump"][1:] for row in rows if not row["direct"]]
    mappings = [[d, c, d+"."+c] for d in devices for c in ("inlet", "outlet")]
    return register(env, gateway, space, dict(writer=writer, reader=reader), "temperature-"+env.id, stream, mappings)


def manifest():
    # public 下的绑定模板随工作台一同发布，根目录静态文件也需要纳入制品核对。
    files = sorted(f for f in (ui / "dist").rglob("*") if f.is_file())
    check(ui / "dist/index.html" in files and ui / "dist/business-bindings.xlsx" in files,
          "missing UI entry or binding template")
    for name in ("control-service", "worker-service", "package-service", "workbench-service"):
        files.append(PLATFORM / name / "target" / f"{name}-0.1.0-SNAPSHOT.jar")
    check(any(f.suffix == ".js" for f in files), "missing UI")
    return {f.relative_to(PLATFORM).as_posix(): digest(f.read_bytes()) for f in files}


def traced_transfer(env, output, trace):
    # 旧驱动仍负责 15 秒超时和 60 秒内的 202 原号查询。只增加关联头，不另发写请求。
    start, browser = env.start, point_transfer.browser

    def launch(name, command, *args, **kwargs):
        if name == "nginx-test" and kwargs.get("cwd") == env.root / "gateway":
            instrument(env.root / "gateway/nginx.conf")
        return start(name, command, *args, **kwargs)

    def exchange(number, path, method="GET", body=None, headers=None, expected=200):
        if "/commands" not in path:
            return request(number, path, method, body, headers, expected)
        intent = json.loads(body) if body else None
        with trace.capture("transfer-submit" if body else "transfer-original",
                           method, path, intent) as (extra, record):
            try:
                data = request(number, path, method, body, (headers or {}) | extra, expected)
            except UnexpectedStatus as error:
                record(error.actual, error.data)
                raise
            record(expected, data)
            if method == "POST":
                json.loads(data)
            return data

    def probe(number, path, method="GET", body=None, headers=None, expected=200):
        try:
            return exchange(number, path, method, body, headers, expected)
        except TimeoutError:
            # refused_command 已有 202 轮询和固定查证期限。
            raise
        except (UnexpectedStatus, OSError, HTTPException, json.JSONDecodeError, UnicodeError):
            if method == "POST" and path.endswith("/commands"):
                try:
                    exchange(number, path + "/" + json.loads(body)["requestId"], headers=headers)
                except (UnexpectedStatus, OSError, HTTPException):
                    pass
            raise

    def visit(data, output, stage, **params):
        return browser(data, output, stage, traceFolder=str(trace.folder), **params)

    with (patch.object(env, "start", launch), patch.object(point_transfer, "request", probe),
          patch.object(point_transfer, "browser", visit)):
        point_transfer.verify_transfer(env, output)


def run(args):
    # 组合压测也会等待本工作区退出。只识别真实负载 JVM，不能把对方的等待进程当成正在发压。
    for proc in psutil.process_iter(["name", "cmdline"]):
        if (proc.info["name"] or "").lower() in {"java", "java.exe"}:
            check("io.gewu.platform.worker.commit.MixedCapacity" not in (proc.info["cmdline"] or []),
                  "mixed capacity test in progress")
    output = args.output
    check(not output.is_relative_to(PLATFORM.parent), "private output required")
    output.mkdir(parents=True)
    args.graph_minio = None if args.chain == "subscriptions" else args.minio
    args.case = "transfer" if args.chain == "transfer" else "commission"
    args.automatic, args.slots = True, [1, 2] if args.mode == "local" else [2, 1]
    args.planning_budget_millis = 60000
    args.audit_proxy = True
    if args.chain == "batch":
        args.import_pressure = pressure
    else:
        args.import_catalog = dependencies if args.chain == "subscriptions" else temperature
    os.environ["PROXY_REVIEW_VIDEO"] = str(output)
    artifacts = manifest()
    save(output / "manifest.json", artifacts)
    started = datetime.now(timezone.utc).isoformat()
    prefix = "\\\\?\\" if os.name == "nt" else ""
    lines = []
    trace = Trace(output) if args.trace_transfer else None
    with tempfile.TemporaryDirectory(dir=prefix+str(output.parent), prefix="joint-") as folder:
        cls = Diagnosis if args.chain == "diagnosis" else LocalEnvironment
        env = cls(Path(folder.removeprefix(prefix)), args)
        env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1",
                         "-Dspring.cloud.nacos.config.timeout=30000"])
        try:
            if args.chain == "subscriptions":
                point_dependencies.verify(env)
            elif args.chain == "diagnosis":
                run_diagnosis.verify(env, output)
            elif args.chain == "batch":
                pressure_batch.verify(env, output, explain=True)
            elif trace:
                traced_transfer(env, output, trace)
            else:
                point_transfer.verify_transfer(env, output)
        finally:
            try:
                env.close()
            finally:
                audit = env.root / "gateway/logs/routes.log"
                if audit.exists():
                    lines = [s for s in audit.read_text().splitlines() if " /api/" in s]
                    write(output / "proxy.log", "\n".join(lines)+"\n")
                if trace:
                    report = trace.finish(env.root, env.id)
    if trace:
        check(report["aligned"] and report["settled"], "transfer exchange mismatch")
    check(lines and all(s.split()[-1] == s.split()[-2] for s in lines), "gateway audit")
    check(artifacts == manifest(), "changed build")
    save(output / "round.json", dict(mode=args.mode, chain=args.chain, started=started,
         finished=datetime.now(timezone.utc).isoformat(), facts=env.facts))
    print("PASS", args.mode, args.chain)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("mysql", "kafka", "redis", "nacos", "nginx", "minio", "loopback", "output"):
        parser.add_argument("--"+key, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--mode", choices=("local", "hybrid"), required=True)
    parser.add_argument("--chain", choices=("batch", "transfer", "subscriptions", "diagnosis"), required=True)
    parser.add_argument("--trace-transfer", action="store_true", help="交接只查原号并逐次关联代理时序")
    args = parser.parse_args()
    if args.trace_transfer and args.chain != "transfer":
        parser.error("--trace-transfer requires transfer")
    run(args)
