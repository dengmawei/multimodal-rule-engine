"""四点首报前的挂接与查证。签发、实时订阅和有效前沿均由宿主持有，入口没有默认放行实现。"""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from copy import deepcopy
from threading import Event, Lock

import same_source
import wire_live
from ledger import index, instant, require, valid_digest
from wire_capture import REALTIME, check_proxy, clock_step

# 在固定锚前再独立核对一次已登记的原件。只查原授权，不允许在此阶段修改图或延长许可。
RECHECK_MS = 5000
GRAPH = {"graphId", "graphRevision", "version", "planFingerprint", "runId", "endpoint", "bindingRevision"}
SUBSCRIPTION = {"producerRunId", "subscriberRunId", "pointId", "bindingRevision"}
RECEIPT = {"sourceKey", "proofSha256", "issuedMs", "expiresMs"}
FROZEN = ("sourceKey", "empty", "before", "originClock", "frozen", "mapping", "registered", "ref")


def check_pins(pins):
    graphs, sub = pins["graphs"], pins["subscription"]
    require(graphs.keys() == same_source.BRANCHES.keys(), "incomplete graph set")
    for key in ("graphId", "runId", "endpoint"):
        index(graphs.values(), (key,), key)
    for item in [*graphs.values(), sub]:
        require(all(isinstance(v, str) and v.strip() for v in item.values()), "missing pin")
    require(
        all(
            g.keys() == GRAPH and valid_digest(g["planFingerprint"].removeprefix("sha256:"))
            for g in graphs.values()
        ),
        "graph pin",
    )
    require(
        sub.keys() == SUBSCRIPTION
        and sub["producerRunId"] == graphs["PRESSURE"]["runId"]
        and sub["subscriberRunId"] not in {g["runId"] for g in graphs.values()},
        "subscriber pin",
    )


def check_view(scope, observation):
    """验证各方取证关联。离线只能核对已脱敏的凭据引用，不代替签发服务验签。"""
    graphs, sub = scope["graphs"], scope["subscription"]
    views, start, finish = observation["views"], observation["start"], observation["finish"]
    grants, subscription, frontiers = views["grants"], views["subscription"], views["frontiers"]
    require(grants.keys() == frontiers.keys() == graphs.keys(), "missing readiness")
    receipts = [*grants.values(), subscription, *frontiers.values()]
    index(receipts, ("proofSha256",), "original receipt")
    for receipt in receipts:
        require(
            receipt["sourceKey"] == scope["sourceKey"]
            and valid_digest(receipt["proofSha256"])
            and instant(receipt["issuedMs"])
            and scope["frozenMs"] <= receipt["issuedMs"] <= start[0]
            and instant(receipt["expiresMs"])
            and receipt["expiresMs"] > scope["anchorMs"] + 135000,
            "wrong or expired receipt",
        )
    for branch, pin in graphs.items():
        grant, head = grants[branch], frontiers[branch]
        require(
            grant.keys() == RECEIPT | {"graph", "instance", "phase", "endOffsetExclusive"}
            and grant["graph"] == pin
            and grant["instance"] == "RUNNING"
            and grant["phase"] == "CONFIRMED"
            and grant["endOffsetExclusive"] == 50,
            "unconfirmed graph",
        )
        require(
            head.keys() == RECEIPT | {"runId", "partition", "nextOffset", "epoch", "headSha256", "state"}
            and head["runId"] == pin["runId"]
            and instant(head["partition"])
            and instant(head["nextOffset"])
            and head["partition"] == 0
            and head["nextOffset"] == 0
            and instant(head["epoch"])
            and head["epoch"] > 0
            and valid_digest(head["headSha256"])
            and head["state"] == "ACTIVE"
            and head["issuedMs"] >= grant["issuedMs"],
            "invalid independent frontier",
        )
    # 有效时间来自独立的运行时观察。不能将入口的零位点、事件时间或本机墙钟当作当前有效前沿。
    clock = views["validity"]
    require(
        clock.keys() == {"clockId", "runId", "sourceKey", "throughMs", "validMillis", "proofSha256"}
        and isinstance(clock["clockId"], str)
        and clock["clockId"].strip()
        and clock["runId"] == graphs["REALTIME"]["runId"]
        and clock["sourceKey"] == scope["sourceKey"]
        and valid_digest(clock["proofSha256"])
        and clock["validMillis"] == 15000
        and instant(clock["throughMs"])
        and start[0] - 15000 < clock["throughMs"] <= finish[0],
        "invalid independent validity clock",
    )
    require(
        subscription.keys() == RECEIPT | {"route", "state", "startAfter", "confirmed", "head"}
        and subscription["route"] == sub
        and subscription["state"] == "ATTACHED"
        and subscription["issuedMs"] >= grants["PRESSURE"]["issuedMs"]
        and all(
            instant(subscription[k]) and subscription[k] == 0 for k in ("startAfter", "confirmed", "head")
        ),
        "unattached or advanced subscriber",
    )
    # 受信宿主逐次从原件查回当前授权并校验订阅读权。不能拿 RUNNING、空主题或调用方布尔值代替。
    seal = observation["verification"]
    digest = same_source.sha(same_source.canonical({"scope": scope, "views": views}).encode())
    require(
        isinstance(seal, dict)
        and seal.keys() == {"checkedMs", "evidenceSha256", "verificationSha256"}
        and seal["evidenceSha256"] == digest
        and valid_digest(seal["verificationSha256"])
        and instant(seal["checkedMs"])
        and max(start[0], clock["throughMs"]) <= seal["checkedMs"] <= finish[0],
        "missing authoritative readback",
    )


def check_gate(read, capture, plan):
    """在线放行前和离线复算采用同一份时序与来源约束。"""
    schedule, gate = read("schedule"), read("readiness")
    anchor = plan["anchorMs"]
    origin = schedule["requested"]
    scope = gate["scope"]
    require(
        schedule["anchorMs"] == anchor
        and read("freeze") == {k: capture[k] for k in FROZEN}
        and instant(anchor)
        and anchor % 60000 == 0
        and scope["sourceKey"] == plan["sourceKey"]
        and scope["anchorMs"] == anchor
        and scope["frozenMs"] == capture["frozen"][0],
        "changed schedule",
    )
    check_pins(scope)
    first, final = gate["first"], gate["final"]
    last = origin
    for point in (
        origin,
        capture["originClock"],
        capture["frozen"],
        first["start"],
        first["finish"],
        gate["inspect"],
        final["start"],
        final["finish"],
        capture["armed"],
    ):
        clock_step(origin, last, point)
        last = point
    require(
        first["finish"][0] < anchor - RECHECK_MS <= gate["inspect"][0]
        and last[0] < anchor
        and last[1] - origin[1] < (anchor - origin[0]) * 1_000_000,
        "readiness deadline",
    )
    require(
        gate["directory"] == capture["before"] and gate["broker"] == capture["empty"],
        "source changed before feed",
    )
    check_view(scope, first)
    check_view(scope, final)
    require(
        all(first["views"][k] == final["views"][k] for k in ("grants", "subscription", "frontiers")),
        "original authorization or frontier changed",
    )
    before, after = first["views"]["validity"], final["views"]["validity"]
    require(
        before["clockId"] == after["clockId"]
        and after["throughMs"] == capture["validityThroughMs"]
        and before["throughMs"] <= after["throughMs"]
        and after["throughMs"] > anchor - 15000
        and before["proofSha256"] != after["proofSha256"]
        and first["verification"]["verificationSha256"] != final["verification"]["verificationSha256"],
        "stale or reused clock evidence",
    )


def read_originals(authority, scope):
    """四个只读来源和一次权威复核。只接受经宿主校验的规范化字段，不接受文件或就绪开关。"""
    start = wire_live.stamp()
    views = {
        "grants": deepcopy(authority.read_grants(deepcopy(scope))),
        "subscription": deepcopy(authority.read_subscription(deepcopy(scope))),
        "frontiers": deepcopy(authority.read_frontiers(deepcopy(scope))),
        "validity": deepcopy(authority.read_validity(deepcopy(scope))),
    }
    verification = authority.verify_originals(deepcopy(scope), deepcopy(views))
    observation = {
        "start": start,
        "views": views,
        "verification": deepcopy(verification),
        "finish": wire_live.stamp(),
    }
    check_view(scope, observation)
    return observation


class Feed:
    """调用方只取得独占进程的寻址、冻结清单副本和单次启动能力。没有生产者或重设锚点的接口。"""

    def __init__(self, prepared, schedule, authority, pool):
        self._prepared, self._authority, self._pool = prepared, authority, pool
        self._schedule = deepcopy(schedule)
        self._lock, self._cancel = Lock(), Event()
        self._attempted = False
        self._future = None
        self.endpoint, self.control = prepared.endpoint, prepared.control
        self.source = deepcopy(prepared.docs["manifest"]["source"])
        self.empty = deepcopy(prepared.docs["capture"]["empty"])
        self.registration = deepcopy(prepared.docs["registration"])
        self.plan = deepcopy(prepared.docs["plan"])

    def start(self, graphs, subscription):
        with self._lock:
            require(not self._attempted and not self._cancel.is_set(), "feed already settled")
            self._attempted = True
        prepared = self._prepared
        prepared.trace["stage"] = "readiness"
        docs = prepared.docs
        capture = docs["capture"]
        anchor = self._schedule["anchorMs"]
        scope = {
            "sourceKey": capture["sourceKey"],
            "anchorMs": anchor,
            "frozenMs": capture["frozen"][0],
            "graphs": deepcopy(graphs),
            "subscription": deepcopy(subscription),
        }
        check_pins(scope)
        require(wire_live.stamp()[0] < anchor - RECHECK_MS, "late attachment")
        gate = docs["readiness"] = {"scope": scope}
        first = gate["first"] = read_originals(self._authority, scope)
        require(first["finish"][0] < anchor - RECHECK_MS, "late readiness")
        self._future = self._pool.submit(self._run)

    def _run(self):
        prepared = self._prepared
        docs = prepared.docs
        capture, gate = docs["capture"], docs["readiness"]
        prepared.trace["stage"] = "recheck"
        wire_live.wait_until(capture["originClock"], self._schedule["anchorMs"] - RECHECK_MS, self._cancel)
        gate["inspect"] = wire_live.stamp()
        gate["directory"], gate["broker"] = prepared.inspect()
        gate["final"] = read_originals(self._authority, gate["scope"])
        capture["validityThroughMs"] = gate["final"]["views"]["validity"]["throughMs"]
        wire_live.save(prepared.folder, "readiness", gate)
        read = same_source.reader(prepared.folder)
        require(
            read("schedule") == self._schedule
            and all(read(k) == docs[k] for k in ("manifest", "registration", "plan", "readiness")),
            "frozen files changed",
        )
        check_proxy(
            docs["manifest"]["source"],
            capture["mapping"]["reads"],
            [line.split() for line in prepared.audit.read_text().splitlines()],
            1,
        )
        return wire_live.supply(prepared, self._cancel)

    def finish(self):
        require(self._future is not None, "no verified attachment")
        return self._future.result()


@contextmanager
def attached(prepared, schedule, authority):
    require(prepared.docs["manifest"]["source"]["captureProtocol"] == REALTIME, "historical source")
    with ThreadPoolExecutor(max_workers=1) as pool:
        feed = Feed(prepared, schedule, authority, pool)
        try:
            yield feed
            feed.finish()
        finally:
            feed._cancel.set()


@contextmanager
def realtime_source(mode, folder, *, anchor_ms, authority, start_stack=None):
    """未来整分钟在启动独占环境前确定。调用方先挂接，再启动独立供数线程，并发观察业务实绩。"""
    schedule = {"anchorMs": anchor_ms, "requested": wire_live.stamp()}
    require(
        instant(anchor_ms) and anchor_ms % 60000 == 0 and schedule["requested"][0] < anchor_ms - RECHECK_MS,
        "future whole minute required",
    )
    require(
        all(
            callable(getattr(authority, k, None))
            for k in (
                "read_grants",
                "read_subscription",
                "read_frontiers",
                "read_validity",
                "verify_originals",
            )
        ),
        "missing authority",
    )
    with wire_live.isolated_environment(mode, folder, schedule) as args:
        prepared = wire_live.prepare_source(*args, anchor_ms=anchor_ms, start_stack=start_stack)
        prepared.trace["stage"] = "attach"
        capture = prepared.docs["capture"]
        freeze = prepared.docs["freeze"] = {k: deepcopy(capture[k]) for k in FROZEN}
        wire_live.save(prepared.folder, "freeze", freeze)
        clock_step(schedule["requested"], schedule["requested"], capture["frozen"])
        require(wire_live.stamp()[0] < anchor_ms - RECHECK_MS, "insufficient readiness window")
        with attached(prepared, schedule, authority) as feed:
            yield feed
