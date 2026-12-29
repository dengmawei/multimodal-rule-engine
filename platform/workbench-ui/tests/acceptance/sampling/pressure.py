"""隔离压差或计量联验。只有上游脚本发命令，浏览器按原身份只读查证。"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from types import SimpleNamespace

ui = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ui.parent / "build-support/local-integration"))
import sampling_services as sampling
from fixture import Environment, HOST, check, digest, port, write


def binary(name):
    return Path(os.environ[name]).resolve(strict=True)


def save(name, data):
    write(out / name, json.dumps(data, indent=2) + "\n")


class Review(Environment):
    def __init__(self, root, tools):
        super().__init__(root, tools)
        self.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        self.ports = {}
        self.calls = []
        self.receipts = {}
        self.bearer = None

    def start(self, name, command, listen=None, extra=None, cwd=None):
        child = super().start(name, command, listen, extra, cwd)
        if name == "control-service":
            self.control = child
        if listen:
            if name in self.ports:
                check(self.ports[name] == listen, "service address changed")
            self.ports[name] = listen
            print(name, "listening", flush=True)
        return child

    def gateway(self):
        folder = self.root / "gateway"
        (folder / "logs").mkdir(parents=True)
        (folder / "temp").mkdir()
        number = port()
        config = write(folder / "nginx.conf", f"""daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
  types {{ text/html html; text/css css; application/javascript js; image/svg+xml svg; }}
  log_format audit '$request_method $uri $status $upstream_status';
  access_log logs/proxy.log audit;
  server {{
    listen {HOST}:{number};
    root "{(ui / 'dist').as_posix()}";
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
""")
        args = [self.tools.nginx, "-p", folder.as_posix() + "/", "-c", config.name]
        self.start("nginx-test", args + ["-t"], cwd=folder)
        self.proxy = self.start("nginx", args, number, cwd=folder)
        artifacts = {name: digest((ui.parent / name / "target" / (name + "-0.1.0-SNAPSHOT.jar")).read_bytes())
                     for name in self.ports if name.endswith("-service")}
        self.record("gateway", ports=self.ports.copy(), config=digest(config.read_bytes()), artifacts=artifacts,
                    nginx=digest(self.tools.nginx.read_bytes()), index=digest((ui / "dist/index.html").read_bytes()))

    def record(self, name, **facts):
        super().record(name, **facts)
        # 计量的 verified 在撤权后才产生。取得同号四阶段原件时先查运行中页面。
        if meter:
            if name == "progress":
                check(not (out / "approved.json").exists(), "duplicate running snapshot")
                self.browser("approved")
            return
        # 目标和订阅核账完成后同步查证，避免后续撤权覆盖运行中的授权视图。
        if name == "verified" and self.tools.channel:
            check(not (out / "approved.json").exists(), "duplicate running snapshot")
            self.before_stop = (self.root / "A/put-requests.log").read_bytes()
            save("services.json", dict(self.facts, script=self.calls, receipts=self.receipts))
            self.browser("approved")

    def browser(self, phase):
        # 同一轮的临时身份只经管道传给浏览器，结果与凭据分开。
        evidence = dict(phase=phase, space=self.space, graph=self.graph, revision=self.revision,
                        plan=self.facts.get("runtimePlan"), signed=self.facts.get("signed"), meter=meter,
                        receipts={k: v for k, v in self.receipts.items() if not meter or k != "channel"},
                        progress=self.facts.get("progress"), channel=self.tools.channel,
                        attempts=self.facts.get("attempts"))
        subprocess.run(["node", "tests/acceptance/sampling/pressure.mjs", str(out), str(self.ports["nginx"])],
                       cwd=ui, input=json.dumps(dict(evidence, bearer=self.bearer)).encode(), check=True, timeout=360)

    def routed(self, number, token, path, data=None, status=200):
        plan = path.endswith("/scenario-publication")
        managed = "/managed-runs/" in path
        attempt = "/attempts/" in path and "/targets/" in path
        if not plan and "/point-rules/" not in path and not managed and not attempt:
            return original(number, token, path, data, status)
        check(number == self.ports["workbench-service" if plan else "control-service"], "wrong service")
        if not self.bearer:
            check(plan and status == 403, "missing initial denial")
            self.bearer = token
            self.space, self.graph, self.revision = path.split("/")[4:9:2]
            self.gateway()
        check(token == self.bearer, "reviewer changed")
        if attempt:
            # 仅转发原脚本依据末帧回执发出的 GET。已确认的记录没有前端查证操作许可。
            allowed = {("/api/control/spaces/{spaceId}/runs/{runId}/targets/{targetId}/bindings/"
                        "{bindingRevision}/effects/{effectId}/attempts/{attemptId}").format(**row["original"])
                       for item in self.facts["progress"]["items"] for row in item["progress"]["window"]["attempts"]}
            check(self.tools.channel and data is None and path in allowed, "wrong original attempt")
        if managed:
            # 只允许宿主用本轮已确认的父运行号和编译指纹签发。页面只能 GET 原请求和现状。
            runtime = self.facts["runtimePlan"]
            rule = "managed-meter-reports-v1" if meter else "stage-planner-v1"
            base = f'/api/control/spaces/{self.space}/rules/{rule}/managed-runs/{runtime["operationId"]}'
            if self.tools.channel and path == base + "/channel":
                check(data is None or data == b"", "unexpected channel payload")
                if status == 409:
                    check(data == b"" and self.receipts["revoke"]["result"] == "INTERRUPTED", "not revoked")
            elif self.tools.channel and path == base + "/commands/revoke":
                evidence = "progress" if meter else "verified"
                check(evidence in self.facts and (out / "approved.json").is_file(), "missing active observation")
                if data is not None:
                    check(data == dict(operation="REVOKE", revision="1", confirmed=True, version=None,
                                       fingerprint=None), "wrong revoke command")
            else:
                check(self.tools.managed and path in (base, base + "/commands/prepare"), "wrong parent")
            if data is not None and path not in (base + "/channel", base + "/commands/revoke"):
                check(path.endswith("/commands/prepare") and data["operation"] == "START"
                      and data["fingerprint"] == runtime["compiledFingerprint"]
                      and data["version"] == runtime["version"], "wrong prepared command")
        if data is not None:
            key = path.rsplit("/", 1)[1] if managed else data["requestId"]
            if managed and key == "channel" and status == 409:
                key = "blocked"
            check(key not in self.receipts, "duplicate write")
        result = original(self.ports["nginx"], token, path, data, status)
        self.calls.append(["GET" if data is None else "POST", path, status])
        if plan and status == 403:
            self.browser("denied")
        if data is not None:
            self.receipts[key] = result
        return result


# 与 sampling_services.py 的 PRESSURE 入口保持一致，使用原 exercise、授权重启和命令断言。
sampling.SCENARIO, sampling.REALTIME = "PRESSURE", False
sampling.MEMBERS, sampling.ROLES = ["101"], ["inlet", "outlet"]
sampling.SPEC = dict(type="FLOAT64", unit="MPa")
sampling.OUTPUT, sampling.FIELD = "calc", "dp"
parser = argparse.ArgumentParser()
mode = parser.add_mutually_exclusive_group()
mode.add_argument("--managed", action="store_true", default=False)
mode.add_argument("--channel", action="store_true")
mode.add_argument("--meter", choices=("history", "timely"), help="四阶段计量，历史三班或独立全天班")
args = parser.parse_args()
meter = args.meter
if meter:
    sampling.SCENARIO = "METER"
prefix = "sampling-parent-" if args.channel else "sampling-signed-" if args.managed else "sampling-live-"
if meter:
    prefix = f"sampling-meter-{meter}-"
out = ui / "node_modules" / (prefix + os.urandom(5).hex())
out.mkdir()
print(out.name, flush=True)
tools = SimpleNamespace(mysql=binary("MYSQLD"), nacos=binary("NACOS_JAR"), minio=binary("MINIO_EXE"),
                        kafka=binary("GEWU_JOURNAL_KAFKA_LIBS"), nginx=binary("NGINX"), case="commission",
                        run_materials=True, managed=args.managed or args.channel or bool(meter),
                        channel=args.channel or bool(meter), parent_summary=args.channel or bool(meter),
                        timely_meter=meter == "timely",
                        report=out / "services.json")
tools.graph_minio = tools.minio
with tempfile.TemporaryDirectory(dir=Path(os.environ["LOCALAPPDATA"]) / "Temp") as directory:
    env = Review(Path(directory), tools)
    original = sampling.call
    try:
        sampling.call = env.routed
        sampling.exercise(env)
        expected = ["publish", "start", "prepare"] if tools.managed else ["publish", "start"]
        if meter:
            expected.extend(["channel", "revoke"])
        elif tools.channel:
            expected.extend(["channel", "revoke", "blocked"])
        check(list(env.receipts) == expected, "missing original")
        if meter:
            # 通道收据属于服务侧审计，不从父摘要或每分区提交头推算结算量。
            settlement = meter == "timely"
            check(env.facts["verified"] == dict(deltaKwh=110 if settlement else 260,
                  timelySettlement=settlement, mode="DISCARD_AUDITED", deliveryVerified=False, revoked=True),
                  "meter verification")
            check(env.facts["revoked"] == dict(result="INTERRUPTED", original="START",
                                               originalRequestId="prepare"), "meter revoked state")
            check(env.facts["parent"]["actions"] == ["STOP"], "unexpected parent action")
            check({q["stage"]: q["entries"] for q in env.facts["channel"]["pending"]}
                  == dict.fromkeys(("shift", "day"), 0 if settlement else 10), "meter pending")
            save("services.json", dict(env.facts, script=env.calls, decision=env.receipts["revoke"]))
            subprocess.run([sys.executable, "-B", "-X", "utf8", ui.parent / "docs/managed-services/reconcile.py",
                            out / "services.json"], check=True)
            env.browser("revoked")
        elif tools.channel:
            check("verified" in env.facts and (out / "approved.json").is_file(), "missing running snapshot")
            check(env.facts["revoked"] == dict(result="INTERRUPTED", original="START",
                                              blocked=env.receipts["blocked"]["code"]), "revoked state")
            env.browser("revoked")
            # 同一隔离数据库和授权配置，重启本轮控制服务。不得重新签发或重建分段观测。
            previous = env.control
            sampling.stop(previous)
            env.start("control-service", previous.args, env.ports["control-service"],
                      cwd=env.root / "control-service")
            check(previous.poll() is not None and env.control is not previous, "restart failed")
            env.browser("restarted")
            puts = (env.root / "A/put-requests.log").read_bytes()
            check(puts == env.before_stop and len(puts.splitlines()) == 2, "new PUT after revoke")
            save("stopped.json", dict(revoked=env.facts["revoked"], decision=env.receipts["revoke"],
                                      parent=env.facts["parent"],
                                      script=env.calls, unchangedPuts=len(puts.splitlines()), controlRestarted=True))
        else:
            save("services.json", dict(env.facts, script=env.calls, receipts=env.receipts))
            env.browser("approved")
    except Exception:
        # 保留失败时已经取得的同轮证据与请求顺序，不重发原命令或推断未到达的状态。
        save("incomplete.json", dict(env.facts, script=env.calls, writes=list(env.receipts)))
        for log in env.root.glob("*.log"):
            errors = re.findall(r"\b[\w.]+(?:Exception|Error)\b|\b[A-Z]+(?:_[A-Z]+){2,}\b",
                                log.read_text(encoding="utf-8", errors="ignore"))
            if errors:
                print(log.stem, list(dict.fromkeys(errors))[-8:], flush=True)
        raise
    finally:
        sampling.call = original
        env.close()
        log = env.root / "gateway/logs/proxy.log"
        if log.is_file():
            write(out / "proxy.txt", log.read_text(encoding="utf8"))
    audit = (out / "proxy.txt").read_text(encoding="utf8")
    check(" 502 " not in audit, "gateway failure")
    writes = [line for line in audit.splitlines() if line.startswith("POST ")]
    check(len(writes) == len(expected) and all(line.endswith("/commands 200 200") for line in writes[:2]),
          "unexpected point command")
    if tools.managed:
        check(writes[2].endswith("/commands/prepare 200 200") and "/managed-runs/" in writes[2], "signing")
        if tools.channel:
            check(writes[3].endswith("/channel 200 200") and "/managed-runs/" in writes[3], "channel")
            if meter:
                check(writes[4].endswith("/commands/revoke 200 200")
                      and all("/rules/managed-meter-reports-v1/" in line for line in writes[2:]), "meter command")
                check("/attempts/" not in audit and "PUT " not in audit, "unexpected delivery")
            else:
                check(writes[4].endswith("/commands/revoke 200 200")
                      and writes[5] == writes[3].removesuffix("200 200") + "409 409", "missing refusal")
                check(len([call for call in env.calls if "/attempts/" in call[1]]) == 2, "original receipts")
    else:
        check("managed-runs" not in audit, "unexpected managed route")
