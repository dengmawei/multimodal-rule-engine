"""单次独占联验。原探针负责控制命令与逐笔核账，浏览器仅使用本轮授权。

在 platform/workbench-ui 下，错峰后逐轮执行，先检查上轮退出码和证据。
    python -B -X utf8 tests/acceptance/stages/live/run.py target
    python -B -X utf8 tests/acceptance/stages/live/run.py compute

预备同候选的四个服务 JAR、field-calculation 与 member-aggregation 的 2.0.0 归档、
result-output.zip、生产 dist 和 Playwright Chrome，以及本机隔离脚本的 Python 依赖。
MYSQLD、NACOS_JAR、MINIO_EXE、GEWU_JOURNAL_KAFKA_LIBS、NGINX 只指向本机工具。
每轮输出到打印的独立临时目录，审阅 channel.json、timing.json、browser.json、proxy.txt、settled.json、
permissions.json、auth.txt 和截图。限权包服务使用本轮同版制品及独立工作目录，不注册到 Nacos。
timing.json 中 diagnosticOnly 仅解释超时，须有 qualified 才能通过在途判定。
managed-revoke.json 记录原决定，managed-clearance.json 记录页面清理，service.json 另核重入和父摘要。
两种场景均需共享探针支持 stage_capture，并提供运行中的真实队列、受限原窗和取样器。
0 表示本入口各项均有证据，2 表示观测缺项（详见 gaps）或参数错误，其他失败保留现场记录。
目标用落盘后挂起的原回执。计算用有限双成员输入，不保证制造积压，不以已提交帧数推算。
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
UI = HERE.parents[3]
sys.path.insert(0, str(UI.parent / "build-support/local-integration"))
import sampling_services as sampling
from acquisition import gateway as start_gateway
from fixture import Environment, HOST, check, digest, write
from sample_access import SampleAccess


def save(path, value):
    write(path, json.dumps(value, ensure_ascii=False, indent=2) + "\n")


class Diagnosis(Environment):
    def __init__(self, root, tools):
        super().__init__(root, tools)
        self.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        self.ports = {}
        self.out = tools.report.parent
        self.browser = None
        self.access = None
        self.original = sampling.call

    def start(self, name, command, listen=None, extra=None, cwd=None):
        if name == "control-service" and self.access is None:
            self.access = SampleAccess(self)
            # 后续原控制进程按同一 args 重启，继续使用该回环入口。字段清单由共享探针提供。
            command = [*command, "--gewu.run-start.packages-service-id=",
                       "--gewu.run-start.runtime-file=" + self.access.runtime.as_posix(),
                       "--gewu.run-start.diagnostic-capture-enabled=true"]
        if name == "A" and self.tools.mode == "target":
            # 使用原目标进程支持的首笔落盘后挂起，解除后返回 502。保留原令牌、存储和效果去重。
            config = Path(command[-1])
            check(config == self.root / "A.properties", "unexpected target")
            lines = config.read_text(encoding="utf8").splitlines()
            lines.remove("lose-on-delivery=1")
            local = write(self.root / "held.properties", "\n".join(lines) + "\n")
            command = [*command[:-1], local]
            (self.root / "A/hold-first-receipt").touch(exist_ok=False)
        child = super().start(name, command, listen, extra, cwd)
        if listen:
            check(self.ports.setdefault(name, listen) == listen, "changed endpoint")
        return child

    def gateway(self):
        start_gateway(self, self.ports["control-service"], self.ports["workbench-service"])
        config = self.root / "gateway/nginx.conf"
        artifacts = {s: digest((UI.parent / s / "target" / (s + "-0.1.0-SNAPSHOT.jar")).read_bytes())
                     for s in self.ports if s.endswith("-service")}
        save(self.out / "environment.json", dict(
            mode=self.tools.mode, round=self.id, ports=self.ports, jars=artifacts,
            head=subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=UI, text=True).strip(),
            nginx=digest(self.tools.nginx.read_bytes()), config=digest(config.read_bytes()),
            index=digest((UI / "dist/index.html").read_bytes()),
            fields=self.access.fields, stageCapture=self.tools.stage_capture,
            exercise=digest(Path(sampling.__file__).read_bytes())))

    def wait_browser(self, marker):
        deadline = time.monotonic() + 100
        while not (self.out / marker).exists():
            check(self.browser.poll() is None, "browser stopped before " + marker)
            check(time.monotonic() < deadline, "browser timeout at " + marker)
            if marker == "can-revoke":
                current = self.access.history[-1]["phase"]
                if current == "initial" and (self.out / "restrict").exists():
                    self.set_access("limited")
                if current == "limited" and (self.out / "restore").exists():
                    self.set_access("restored")
            time.sleep(.05)

    def set_access(self, phase):
        switched = self.access.check_access(phase, self.reviewer, self.space)
        if phase != "initial":
            live = self.original(self.ports["nginx"], self.reviewer, self.managed)
            check(not live["interrupted"] and live["revision"] == "1"
                  and live["activeVersion"] == self.facts["runtimePlan"]["version"]
                  and live["origins"] == self.facts["signed"]["atDecision"]["origins"],
                  "managed writing authority changed")
            save(self.out / (phase + ".json"), dict(switched=switched, revision=live["revision"]))
            (self.out / phase).touch()

    def connect(self, token, space):
        self.gateway()
        self.reviewer, self.space = token, space
        self.set_access("initial")
        self.browser = subprocess.Popen(["node", HERE / "observe.mjs", self.out], cwd=UI,
                                        stdin=subprocess.PIPE, creationflags=subprocess.CREATE_NO_WINDOW)
        self.children.append(self.browser)
        message = dict(port=self.ports["nginx"], space=space, bearer=token, mode=self.tools.mode,
                       plan=self.facts["runtimePlan"])
        self.browser.stdin.write(json.dumps(message).encode())
        self.browser.stdin.close()
        self.wait_browser("ready")

    def observe_delivery(self):
        folder = self.root / "A"
        hold = folder / "hold-first-receipt"
        try:
            deadline = time.monotonic() + 45
            while not (folder / "first-receipt-held").exists():
                check(time.monotonic() < deadline, "no actual delivery")
                time.sleep(.02)
            start = time.monotonic()
            held_at = time.time_ns() // 1_000_000
            effect, attempt = (folder / "put-requests.log").read_text().splitlines()[0].split()
            check((folder / (effect + ".effect")).is_file(), "missing durable effect")
            (self.out / "observe").touch(exist_ok=False)
            time.sleep(1.5)
            check((folder / "first-receipt-held").exists(), "receipt released early")
            save(self.out / "held.json", dict(effect=effect, attempt=attempt, start=held_at,
                                              end=time.time_ns() // 1_000_000,
                                              heldMillis=int((time.monotonic() - start) * 1000)))
        finally:
            hold.unlink(missing_ok=True)

    def dispatch(self, proxy, token, path):
        # 只发送一次原空体 POST。发完才通知查询端，收到响应头就封闭查询区间。
        client = http.client.HTTPConnection(HOST, proxy, timeout=240)
        try:
            client.request("POST", path, b"", {"Authorization": "Bearer " + token,
                                               "Content-Type": "application/json"})
            sent = time.time_ns() // 1_000_000
            run = self.facts["runtimePlan"]["operationId"]
            save(self.out / "dispatch.json", dict(run=run, sent=sent))
            (self.out / "dispatched").touch(exist_ok=False)
            reply = client.getresponse()
            received = time.time_ns() // 1_000_000
            (self.out / "channel-ended").touch()
            result = json.loads(reply.read())
            if reply.status != 200:
                raise sampling.ApiFailure(path, reply.status, str(result.get("code", "")))
            check(sent <= result["started"] <= result["observed"] <= received, "channel time mismatch")
            save(self.out / "channel.json", dict(run=run, sent=sent, received=received,
                                                 origins=self.facts["signed"]["atDecision"]["origins"],
                                                 started=result["started"], observed=result["observed"]))
            return result
        finally:
            client.close()

    def routed(self, number, token, path, data=None, status=200):
        # 只在当前进程转送同一套探针的控制请求，授权和预期状态码全部沿用。
        if number != self.ports.get("control-service") or not path.startswith("/api/control/spaces/"):
            return self.original(number, token, path, data, status)
        if path.endswith("/commands/prepare") and data is not None:
            check(self.browser is None, "duplicate preparation")
            self.managed = path.removesuffix("/commands/prepare")
            check(self.managed.endswith("/managed-runs/" + self.facts["runtimePlan"]["operationId"]),
                  "unexpected managed run")
            self.connect(token, path.split("/")[4])
        if self.browser is None:
            return self.original(number, token, path, data, status)
        proxy = self.ports["nginx"]
        if path == self.managed + "/commands/revoke" and data is not None:
            check(token == self.reviewer and status == 200 and data["operation"] == "REVOKE"
                  and data["confirmed"] is True and data["revision"] == "1"
                  and data["version"] is None and data["fingerprint"] is None
                  and not (self.out / "revoke-confirmed").exists(), "unexpected managed revoke")
            sent = time.time_ns() // 1_000_000
            result = self.original(proxy, token, path, data, status)
            received = time.time_ns() // 1_000_000
            check(result["requestId"] == "revoke" and result["operation"] == data["operation"]
                  and result["requestedRevision"] == data["revision"] and result.get("requestedVersion") is None
                  and result["result"] == "INTERRUPTED" and result["atDecision"]["interrupted"] is True
                  and result["atDecision"]["revision"] == "2", "unconfirmed managed interruption")
            # 回执落盘后立即通知页面。共享探针仍须同号回查、核对 409、外发记录及父摘要。
            save(self.out / "managed-revoke.json", dict(
                run=self.facts["runtimePlan"]["operationId"], sent=sent, received=received,
                result=result["result"], receipt=result))
            (self.out / "revoke-confirmed").touch(exist_ok=False)
            return result
        if path.endswith("/channel") and data == b"" and status == 200:
            check(path == self.managed + "/channel" and token == self.reviewer, "wrong channel")
            if self.tools.mode == "target":
                with ThreadPoolExecutor(max_workers=1) as executor:
                    held = executor.submit(self.observe_delivery)
                    result = self.dispatch(proxy, token, path)
                    held.result()
            else:
                result = self.dispatch(proxy, token, path)
            (self.out / "channel-ready").touch(exist_ok=False)
            return result
        return self.original(proxy, token, path, data, status)

    def record(self, name, **facts):
        self.facts[name] = facts
        print(name, flush=True)
        if name == "verified":
            # 保持同一个页面打开，等待其完成精确读取与有权时的取样，再由共享探针撤权。
            self.puts = (self.root / "A/put-requests.log").read_bytes()
            if self.tools.mode == "target":
                held = json.loads((self.out / "held.json").read_bytes())
                lookup, = [e for e in self.facts["channel"]["effects"] if e["operation"] == "LOOKUP"]
                check(lookup["effect"] == held["effect"] and lookup["attempt"] == held["attempt"],
                      "lookup did not match held attempt")
            save(self.out / "settled.json", {k: self.facts[k] for k in
                 ("runtimePlan", "progress", "attempts", "verified")})
            (self.out / "verified").touch()
            self.wait_browser("can-revoke")
            check(self.access.history[-1]["phase"] != "limited", "sample permission not restored")
        if name == "revoked":
            (self.out / "revoked").touch(exist_ok=False)

    def run(self):
        sampling.call = self.routed
        try:
            sampling.exercise(self)
            check(self.browser.wait(timeout=80) == 0, "browser failed")
            check(self.puts == (self.root / "A/put-requests.log").read_bytes(), "unexpected extra delivery")
            save(self.tools.report, {k: self.facts[k] for k in ("verified", "revoked", "parent")})
        except Exception as error:
            # 仅保留失败位置和类型，不复制可能含凭据的启动命令和配置。
            save(self.out / "failure.json", dict(error=type(error).__name__, completed=list(self.facts)))
            raise
        finally:
            sampling.call = self.original
            self.close()
            if self.access:
                save(self.out / "permissions.json", self.access.history)
                auth = self.access.folder / "logs/auth.log"
                if auth.exists():
                    write(self.out / "auth.txt", auth.read_text(encoding="utf8"))
            log = self.root / "gateway/logs/routes.log"
            if log.is_file():
                write(self.out / "proxy.txt", log.read_text(encoding="utf8"))
        audit = (self.out / "proxy.txt").read_text(encoding="utf8").splitlines()
        check(not any(line.split()[3].startswith("5") for line in audit), "proxy failure")
        check(any(line.endswith(" GET " + self.managed + "/commands/revoke 200 200") for line in audit),
              "missing revoke readback")
        posts = [line.split()[2:] for line in audit if " POST " in line and "/captures " not in line]
        check([(path.rsplit("/", 1)[1], code, upstream) for path, code, upstream in posts] ==
              [(key, code, code) for key, code in
               (("prepare", "200"), ("channel", "200"), ("revoke", "200"), ("channel", "409"))],
              "unexpected control writes")
        browser = json.loads((self.out / "browser.json").read_bytes())
        check(browser["finished"] and browser["managedCleared"] and browser["runReturn"], "incomplete review")
        progress = "/runs/" + browser["id"] + "/progress"
        check(any(line.endswith(progress + " 200 200") for line in audit), "missing proxy progress")
        gaps = browser["gaps"]
        if not {"eventTime", "entityKey"} <= set(self.access.fields):
            gaps.append("missing-capture-fields")
            save(self.out / "browser.json", browser)
        if browser.get("sampleRevocation"):
            check([p["phase"] for p in self.access.history] == ["initial", "limited", "restored"],
                  "missing sample authorization transition")
            auth = (self.out / "auth.txt").read_text(encoding="utf8").splitlines()
            # 一个拒绝来自独立的授权核对，至少还须有控制服务自身的样本授权拒绝。
            denied = [line for line in auth if line.endswith(
                f"/authorizations/sample-results {HOST}:{self.ports['limited-package']} 403 403")]
            check(len(denied) >= 2, "no independent service denial")
        if gaps:
            print("INCOMPLETE", gaps, flush=True)
            return 2
        return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["target", "compute"])
    mode = parser.parse_args().mode
    realtime = mode == "compute"
    sampling.SCENARIO = "REALTIME" if realtime else "PRESSURE"
    sampling.REALTIME = realtime
    sampling.MEMBERS = ["101", "102"] if realtime else ["101"]
    sampling.ROLES = ["temp"] if realtime else ["inlet", "outlet"]
    sampling.SPEC = dict(type="FLOAT64", unit="℃" if realtime else "MPa")
    sampling.OUTPUT, sampling.FIELD = ("stats", "mean") if realtime else ("calc", "dp")

    def binary(name):
        return Path(os.environ[name]).resolve(strict=True)

    check((UI / "dist/index.html").is_file(), "build workbench first")
    base = Path(os.environ["LOCALAPPDATA"]) / "Temp"
    out = Path(tempfile.mkdtemp(prefix="stage-" + mode + "-", dir=base))
    print(out, flush=True)
    tools = SimpleNamespace(mysql=binary("MYSQLD"), nacos=binary("NACOS_JAR"), minio=binary("MINIO_EXE"),
                            kafka=binary("GEWU_JOURNAL_KAFKA_LIBS"), nginx=binary("NGINX"),
                            case="commission", run_materials=True, channel=True, managed=True,
                            stage_capture=True, parent_summary=True, audit_proxy=True,
                            report=out / "service.json", mode=mode)
    tools.graph_minio = tools.minio
    with tempfile.TemporaryDirectory(dir=base) as root:
        return Diagnosis(Path(root), tools).run()


if __name__ == "__main__":
    sys.exit(main())
