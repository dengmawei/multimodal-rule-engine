"""独占单图常驻代理。复用固定后端驱动和私有原件，不替换签发、计算、供数或目标。"""

import json
import re
from shutil import copyfile
from unittest.mock import patch

from ledger import require
from resident_check import check_ready, managed_path, replay
from target_evidence import EVENTS

# resident_check 已定位同一候选的后端脚本目录。先导入驱动，再挂代理，避免捕获改写后的入口。
import resident


class ResidentGateway:
    """配合 Rehearsal，控制端口仍由原环境拥有，常驻驱动只取得网关端口。"""

    start_broker = resident.ResidentLab.start_broker
    approval = resident.ResidentLab.approval

    @property
    def api(self):
        return self.ports["nginx"]

    def authorize(self, env, **options):
        return self.issue(env, **options)

    def record(self, name, **facts):
        # 与 ResidentLab 一样在审批前冻结两点来源。查目录、快照和解析修订也经当前网关。
        if name == "runtimePlan" and self.tools.validity:
            origin = self.facts["originClock"] = resident.stamp()
            self.facts["anchorMs"] = (origin[0] // 60000 + 2) * 60000
            resident.inspect_scope(self, resident.service, resident.stamp)
        super().record(name, **facts)
        if name == "signed":
            raise resident.Prepared()

    def route(self, number, token, path, data=None, status=200):
        if "/managed-runs/" not in path:
            return super().route(number, token, path, data, status)

        base = managed_path(self.facts["approval"])
        require(path in (base, base + "/commands/prepare", base + "/commands/revoke"), "foreign grant")
        require(token == self.tokens["reviewer"], "grant actor")
        revoke = path.endswith("/revoke") and data is not None
        if revoke:
            # 在原运行尚可见时只读查证发布、启动。页面失败也继续原撤权，不借页面驱动常驻。
            self.observe_browser()
        row = {"method": "GET" if data is None else "POST", "path": path[len(base):], "status": None}
        self.facts.setdefault("managed", []).append(row)
        try:
            reply = super().route(number, token, path, data, status)
        except Exception as error:
            row["status"] = getattr(error, "status", None)
            row["error"] = type(error).__name__
            # prepare 失联由 sampling_services 原驱动查证。撤权也只能查同一运行的原命令。
            if revoke:
                self.route(number, token, path)
            raise
        row.update(status=status, reply=reply)
        return reply


def exercise(env):
    facts = env.facts
    facts["directoryMode"] = env.tools.mode
    facts["validity"] = env.tools.validity
    feed = resident.feed

    def authorized_feed(host, ready):
        # 运行号、全阶段原头和目标切点必须在第一次 produce 以前核准。
        check_ready(host.facts, ready)
        return feed(host, ready)

    with (
        patch.object(resident.service, "call", env.route),
        patch.object(resident, "call", env.route),
        patch.object(resident, "feed", authorized_feed),
    ):
        resident.exercise(env, "fault" if env.tools.fault else "normal")
        path = managed_path(facts["approval"])
        token = env.tokens["reviewer"]
        require(env.route(env.api, token, path)["interrupted"], "not interrupted")
        require(env.route(env.api, token, path + "/commands/prepare") == facts["signed"], "changed grant")
    if hasattr(env, "browser_failure"):
        raise env.browser_failure


def collect(env, report):
    # 日志和承接载荷只在独占 target 目录存放，保留失败轮原名。不能在 close 后重新连接 Kafka。
    facts = env.facts
    for name, file in (("puts", "put-requests.log"), ("gets", "lookup-requests.log"), ("applied", "applied.log")):
        path = env.root / "A" / file
        if path.is_file():
            facts[name] = path.read_text().splitlines()
    if "signed" in facts:
        resident.capture(
            env.root, env.endpoint, env.id, report.with_suffix(".private.json"),
            include_handoffs=env.tools.validity,
        )


def collect_timings(env):
    # 服务会重启，文件枚举顺序不代表事件顺序。只复用后端允许输出的规划字段。
    facts = env.facts
    planning = facts["planningTimings"] = []
    for log in env.root.glob("*.log"):
        text = log.read_text(encoding="utf8", errors="ignore")
        planning.extend(resident.planning_costs(text))
        for name, pattern in (
            ("revisionTimings", r"resident-validity-check [^\r\n]+"),
            ("timing", r"(?:RESIDENT_FAILED|resident-(?:cut|ready|ingress|stage|delivery|http|point|validity|validity-unknown|cost)) [^\r\n]+"),
        ):
            facts.setdefault(name, []).extend(re.findall(pattern, text))
    planning.sort(key=lambda row: row["at"])


def save(env, report):
    collect_timings(env)
    for original in (env.root / "A" / EVENTS, env.root / "gateway/logs/routes.log"):
        if original.is_file():
            copyfile(original, report.parent / original.name)
    trace = env.trace.finish(env.root, env.id)
    require(trace["aligned"] and trace["settled"], "publication exchange mismatch")
    env.audit()


def service_digests():
    return {
        name: resident.digest((resident.PLATFORM / (name + "-service") / "target" /
                               (name + "-service-0.1.0-SNAPSHOT.jar")).read_bytes())
        for name in ("control", "worker", "workbench", "package")
    }


def run_resident(env):
    report = env.tools.output / "resident.json"
    facts = env.facts
    failures = []
    try:
        facts["services"] = service_digests()
        exercise(env)
    except Exception as error:
        failures.append(error)
        facts["failure"] = type(error).__name__
        if isinstance(error, resident.service.ApiFailure):
            facts["http"] = [error.status, error.code]
    finally:
        # 现场失败仍要先采原件、再停进程。后续取证异常不能覆盖首个失败，也不能阻止离线算差额。
        for name, action in (
            ("captureFailure", lambda: collect(env, report)),
            ("cleanupFailure", env.close),
            ("gatewayFailure", lambda: save(env, report)),
        ):
            try:
                action()
            except Exception as error:
                facts[name] = type(error).__name__
                failures.append(error)
        with report.open("x", encoding="utf8") as output:
            json.dump(facts, output, ensure_ascii=False, indent=2)

    try:
        result = replay(report.parent, save_ledger=True)
    except Exception as error:
        if failures:
            raise failures[0] from error
        raise
    if failures:
        raise failures[0]
    print(result)
