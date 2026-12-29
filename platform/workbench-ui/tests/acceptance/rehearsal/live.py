"""每次进程只跑一格。保留上游签发、目标逐笔核账和撤权断言，增加目录与代理取证。"""

import argparse
import http.client
import json
import os
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor, wait
from pathlib import Path
from shutil import copyfile
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
UI = HERE.parents[2]
sys.path[:0] = [
    str(HERE.parent / "proxy-review"),
    str(UI.parent / "docs/managed-services"),
    str(UI.parent / "build-support/local-integration"),
]
import event_boundaries
import point_workbench
import sampling_services as service
from confluent_kafka import Producer
from directory import LocalEnvironment, catalog_host, proxy
from fixture import HOST, check, digest, port, request, write
from proxy_evidence import Trace, instrument
from reconcile import verify
from target_evidence import EVENTS, enable, read_events

SCENARIOS = ("PRESSURE", "REALTIME", "WINDOW", "ALARM", "METER")
call = service.call
identities = service.identities


def node(script, **payload):
    raw = subprocess.check_output(
        ["node", HERE / script], cwd=UI, input=json.dumps(payload).encode(), timeout=270
    )
    return json.loads(raw)


class Rehearsal(LocalEnvironment):
    def __init__(self, root, tools):
        super().__init__(root, tools)
        self.ports = {}
        self.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        self.times = []
        self.trace = Trace(tools.output)
        self.begin = time.monotonic_ns()

    def mark(self, operation):
        self.times.append([operation, (time.monotonic_ns() - self.begin) // 1000000])

    def start(self, name, command, listen=None, extra=None, cwd=None):
        if name == "A" and (getattr(self.tools, "segments", False) or getattr(self.tools, "resident", False)):
            enable(self.root, command)
        child = super().start(name, command, listen, extra, cwd)
        if listen:
            check(self.ports.setdefault(name, listen) == listen, "endpoint changed")
        return child

    def issue(self, env, **options):
        path, self.tokens = identities(env, **options)
        return path, self.tokens

    def gateway(self):
        # 沿用采样查证入口的 240 秒传输预算，关闭代理重试。业务命令和 Worker 自身期限不变。
        root = self.root / "gateway"
        (root / "logs").mkdir(parents=True)
        (root / "temp").mkdir()
        number = port()
        write(
            root / "nginx.conf",
            f"""daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
  types {{ text/html html; text/css css; application/javascript js; image/svg+xml svg; }}
  log_format audit '$msec $request_method $uri $status $upstream_status';
  access_log logs/routes.log audit;
  server {{
    listen {HOST}:{number};
    root "{(UI / "dist").as_posix()}";
    location = /workbench-runtime.json {{ default_type application/json; return 200 '{{"pluginOrigin":"http://localhost:{port()}"}}'; }}
    proxy_next_upstream off;
    proxy_read_timeout 240s;
    proxy_set_header X-Gewu-Service-Authorization "";
    proxy_set_header Cookie "";
    location /api/t05/ {{ proxy_pass http://{HOST}:{self.ports["package-service"]}; }}
    location /api/workbench/ {{ proxy_pass http://{HOST}:{self.ports["workbench-service"]}; }}
    location /api/control/ {{ proxy_pass http://{HOST}:{self.ports["control-service"]}; }}
    location /internal/ {{ return 404; }}
  }}
}}
""",
        )
        instrument(root / "nginx.conf")
        command = [self.tools.nginx, "-p", root.as_posix() + "/", "-c", "nginx.conf"]
        self.start("nginx-test", command + ["-t"], cwd=root)
        self.start("nginx", command, number, cwd=root)

    def register(self, number, token, body):
        check(
            number == self.ports["control-service"] and token == self.tokens["writer"],
            "registration identity",
        )
        stream, devices = body["stream"], body["devices"]
        source = {key: stream["ref"][key] for key in ("spaceId", "sourceInstanceId")}
        self.space = source["spaceId"]
        items = [
            {"deviceId": d["deviceId"], "deviceName": d["deviceId"], "pointName": f["pointCode"], "field": f}
            for d in devices
            for f in stream["fields"]
        ]
        size = (len(items) + 2) // 3
        pages = [
            {
                "formatVersion": 1,
                "source": source,
                "snapshotVersion": "7",
                "pageNumber": i // size + 1,
                "pageSize": size,
                "totalPoints": len(items),
                "items": items[i : i + size],
            }
            for i in range(0, len(items), size)
        ]
        check(2 <= len(pages) <= 3, "directory must span pages")
        data = {"stream": stream, "devices": devices}
        if self.tools.mode == "hybrid":
            with catalog_host(number, source, pages, self.tokens) as peer:
                port = proxy(self, number, peer)
                catalog = node("catalog.mjs", **data, port=port, token=token)
        else:
            file = write(self.root / "local.jsonl", "".join(json.dumps(p) + "\n" for p in pages))
            port = proxy(self, number, None)
            catalog = node("catalog.mjs", **data, file=str(file))
        check(catalog["devices"] == devices, "wrong point mapping")
        self.record("catalog", mode=self.tools.mode, **catalog)
        return port, body | {"devices": catalog["devices"]}

    def producer(self, config):
        # 保留原生产者和回调，以 broker 追加时间定位来源。时间不可得时不推算。
        rows = self.facts.setdefault("input", [])

        class RecordedProducer(Producer):
            def produce(self, topic, payload, *, on_delivery, **kwargs):
                def receipt(error, record):
                    if not error:
                        kind, stamp = record.timestamp()
                        rows.append(
                            {
                                "offset": record.offset(),
                                "append": stamp if kind == 2 else None,
                                "callback": time.time_ns() // 1000000,
                                "sha256": digest(payload),
                            }
                        )
                    on_delivery(error, record)

                super().produce(topic, payload, on_delivery=receipt, **kwargs)

        return RecordedProducer(config)

    def measure(self, number, token, path):
        # 原命令只提交一次。独立读取实际进度，404 留空，通道返回后的读数不补进截止点。
        run = self.facts["runtimePlan"]["operationId"]
        progress = f"/api/control/spaces/{self.space}/runs/{run}/progress"
        samples = self.facts["curve"] = []
        with ThreadPoolExecutor(max_workers=1) as pool:
            future = pool.submit(call, number, token, path, b"")
            while not wait([future], timeout=0.5).done:
                try:
                    page = call(number, token, progress)
                except service.ApiFailure as error:
                    if error.status != 404 or error.code != "POINT_OBSERVATION_NOT_FOUND":
                        raise
                    samples.append({"at": time.time_ns() // 1000000, "status": 404})
                    continue
                rows = [r["progress"] for r in page["items"]]
                check(
                    not page["truncated"]
                    and not page["hasMore"]
                    and all(r["compute"]["runId"] == run for r in rows),
                    "progress mismatch",
                )
                samples.append(
                    {
                        "at": time.time_ns() // 1000000,
                        "status": 200,
                        "committed": {
                            r["window"]["context"]["nodeId"]: r["compute"]["committed"] for r in rows
                        },
                        "targets": {
                            t["targetId"]: [
                                t["confirmed"],
                                t["backlog"]["items"],
                                t["backlog"]["oldestMillis"],
                            ]
                            for r in rows
                            for t in r["targets"]
                        },
                    }
                )
            return future.result()

    def window_request(self, number, path, method="GET", body=None, headers=None, expected=200):
        if path.endswith("/registrations"):
            token = self.tokens["writer"]
            check(headers["Authorization"] == "Bearer " + token, "unexpected source actor")
            number, mapped = self.register(number, token, json.loads(body))
            body = json.dumps(mapped).encode()
        return request(number, path, method, body, headers, expected)

    def traced_call(self, number, token, path, data=None, status=200):
        # 与 sampling_services.call 保持相同的回环连接、编码和期限。先记 HTTP 再解释 JSON。
        method = "POST" if data is not None else "GET"
        stage = "plan" if path.endswith("/scenario-publication") else "submit" if data else "original"
        with self.trace.capture(stage, method, path, data) as (extra, record):
            client = http.client.HTTPConnection(HOST, number, timeout=240)
            try:
                headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
                client.request(method, path, service.encode(data).encode() if data else None, headers | extra)
                reply = client.getresponse()
                raw = reply.read()
                record(reply.status, raw)
                value = json.loads(raw)
                if reply.status != status:
                    reason = value.get("code") if isinstance(value, dict) else ""
                    raise service.ApiFailure(path, reply.status, str(reason))
                return value
            finally:
                client.close()

    def original(self, number, token, path, request_id):
        # 查证失败不能覆盖此前的业务或网络失败。永远不在这里创建命令。
        try:
            self.traced_call(number, token, path + "/" + request_id)
        except (OSError, http.client.HTTPException, ValueError, service.ApiFailure):
            self.mark("originalUnavailable")

    def route(self, number, token, path, data=None, status=200):
        if path.endswith("/registrations"):
            number, data = self.register(number, token, data)
        elif path.startswith("/api/workbench/") or "/point-rules/" in path or "/managed-runs/" in path:
            check(token == self.tokens["reviewer"], "reviewer changed")
            if "nginx" not in self.ports:
                self.gateway()
            number = self.ports["nginx"]

        if path.endswith("/channel") and data is not None and status == 200:
            self.mark("channelRequest")
            result = (
                self.measure(number, token, path)
                if service.SCENARIO in ("PRESSURE", "REALTIME")
                else call(number, token, path, data, status)
            )
            self.mark("channelResponse")
        else:
            try:
                tracked = path.endswith("/scenario-publication") or (
                    "/point-rules/" in path and "/commands" in path
                )
                result = (self.traced_call if tracked else call)(number, token, path, data, status)
            except Exception:
                if path.endswith("/commands") and data:
                    # 响应缺失时只读原号。保留本次请求失败，不发第二次命令。
                    self.original(number, token, path, data["requestId"])
                raise
        return result

    def record(self, name, **facts):
        self.facts[name] = facts
        self.mark(name)
        print(name, flush=True)
        event = service.SCENARIO in ("WINDOW", "ALARM", "METER")
        if name == ("progress" if event else "verified"):
            self.observe_browser()

    def observe_browser(self):
        try:
            self.facts["browser"] = node(
                "observe.mjs",
                port=self.ports["nginx"],
                space=self.space,
                token=self.tokens["reviewer"],
                plan=self.facts["runtimePlan"],
                traceFolder=str(self.trace.folder),
            )
        except subprocess.SubprocessError as error:
            # 页面失败也须撤权并核账。只存失败原件，不能产出成功收据。
            self.browser_failure = error
            self.mark("browserFailure")
            graph = self.facts["runtimePlan"]["graphId"]
            path = f"/api/control/spaces/{self.space}/point-rules/{graph}/commands"
            for key in ("publish", "start"):
                self.original(self.ports["nginx"], self.tokens["reviewer"], path, key)

    def audit(self):
        # 两个入口均核对上下游状态，日志不含令牌、查询串或正文。
        rows = [s.split() for s in (self.root / "review/logs/review.log").read_text().splitlines()]
        check(
            [int(code) for _, url, code, _ in rows if url.startswith("/v1/")]
            == [code for _, code in self.facts["catalog"]["reads"]],
            "directory proxy",
        )
        routes = (self.root / "gateway/logs/routes.log").read_text().splitlines()
        rows.extend(s.split()[1:] for s in routes if " /api/" in s)
        check(
            all(
                code == upstream and (int(code) < 500 or url.startswith("/v1/") and code == "503")
                for _, url, code, upstream in rows
            ),
            "proxy failure",
        )
        files = [UI / "dist/index.html", self.tools.nginx, Path(service.__file__)]
        for name in self.ports:
            if name.endswith("-service"):
                files.append(UI.parent / name / "target" / (name + "-0.1.0-SNAPSHOT.jar"))
        self.facts["gateway"] = {
            "routes": rows,
            "actor": "reviewer",
            "ports": self.ports,
            "artifacts": {p.name: digest(p.read_bytes()) for p in files},
            "configs": {
                s: digest((self.root / s / "nginx.conf").read_bytes()) for s in ("gateway", "review")
            },
        }


def run():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["local", "hybrid"])
    parser.add_argument("scenario", choices=SCENARIOS)
    parser.add_argument("output", type=Path)
    channel = parser.add_mutually_exclusive_group()
    channel.add_argument("--segments", action="store_true", help="仅对分段授权的压差、实时均温使用原段查证")
    channel.add_argument("--resident", action="store_true", help="独占常驻通道，报告限 platform/target")
    parser.add_argument("--fault", action="store_true", help="常驻丢回复、停稳和重开")
    parser.add_argument("--validity", action="store_true", help="常驻均温双读和到期取证")
    args = parser.parse_args()
    if (args.fault or args.validity) and not args.resident:
        parser.error("--fault and --validity require --resident")
    if args.resident and (args.scenario not in ("PRESSURE", "REALTIME")
                          or args.validity and args.scenario != "REALTIME"):
        parser.error("--resident requires PRESSURE or REALTIME, --validity only REALTIME")
    if args.resident and (Path.cwd() != UI.parent or not args.output.resolve().is_relative_to(UI.parent / "target")):
        parser.error("常驻专项请从 platform 运行，使用 target 下的新目录")
    if args.segments and args.scenario not in ("PRESSURE", "REALTIME"):
        parser.error("segments require PRESSURE or REALTIME")
    args.output.mkdir(parents=True, exist_ok=False)
    service.SCENARIO = args.scenario
    realtime = service.REALTIME = args.scenario == "REALTIME"
    service.MEMBERS = ["101", "102"] if realtime else ["101"]
    service.ROLES = ["temp"] if realtime else ["inlet", "outlet"]
    service.SPEC = {"type": "FLOAT64", "unit": "℃" if realtime else "MPa"}
    service.OUTPUT, service.FIELD = ("stats", "mean") if realtime else ("calc", "dp")

    def binary(name):
        return Path(os.environ[name]).resolve(strict=True)

    tools = SimpleNamespace(
        output=args.output,
        mysql=binary("MYSQLD"),
        nacos=binary("NACOS_JAR"),
        minio=binary("MINIO_EXE"),
        kafka=binary("GEWU_JOURNAL_KAFKA_LIBS"),
        nginx=binary("NGINX"),
        loopback=binary("LOOPBACK_JAR"),
        case="commission",
        run_materials=True,
        managed=True,
        channel=True,
        parent_summary=True,
        audit_proxy=True,
        timely_meter=args.scenario == "METER",
        segments=args.segments,
        resident=args.resident,
        validity=args.validity,
        fault=args.fault,
        mode=args.mode,
    )
    tools.graph_minio = tools.minio
    with tempfile.TemporaryDirectory() as folder:
        if args.resident:
            from resident_proxy import ResidentGateway, run_resident

            class Host(ResidentGateway, Rehearsal):
                """只在常驻入口增加受管读写和原件留存。"""

            return run_resident(Host(Path(folder), tools))
        env = Rehearsal(Path(folder), tools)
        try:
            with (
                patch.object(service, "Producer", env.producer),
                patch.object(service, "call", env.route),
                patch.object(service, "identities", env.issue),
                patch.object(event_boundaries, "call", env.route),
                patch.object(point_workbench, "request", env.window_request),
            ):
                if args.segments:
                    import segment_host

                    segment_host.exercise(env, service)
                else:
                    service.exercise(env)
            env.audit()
            if hasattr(env, "browser_failure"):
                raise env.browser_failure
            print(segment_host.verify(env.facts) if args.segments else verify(env.facts))
        finally:
            try:
                env.close()
            finally:
                audit = env.root / "gateway/logs/routes.log"
                if audit.exists():
                    write(args.output / "routes.log", audit.read_text())
                write(args.output / "timeline.json", json.dumps(env.times) + "\n")
                if args.segments:
                    # 即便原段查证失败也保留接收端的脱敏原件。临时卷随后会释放。
                    evidence = env.root / "A" / EVENTS
                    if evidence.is_file():
                        copyfile(evidence, args.output / EVENTS)
                    write(
                        args.output / "segment-exchanges.json",
                        json.dumps(env.facts.get("segmentExchanges", [])) + "\n",
                    )
                    write(
                        args.output / "segment-clocks.json",
                        json.dumps(env.facts.get("segmentClocks", [])) + "\n",
                    )
                # 清理或代理核对失败也不能把未完成的材料当成通过报告。
                partial = args.output / "failed.json"
                write(partial, json.dumps(env.facts, ensure_ascii=False, indent=2) + "\n")
                report = env.trace.finish(env.root, env.id)
        check(report["aligned"] and report["settled"], "sampling exchange mismatch")
        if args.segments:
            check(read_events(args.output) == env.facts["receiver"]["events"], "receiver changed at shutdown")
        name = "segmented.json" if args.segments else "service.json"
        partial.rename(args.output / name)


if __name__ == "__main__":
    run()
