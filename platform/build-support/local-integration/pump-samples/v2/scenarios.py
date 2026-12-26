"""只依赖 Python 标准库。以秒为时间单位，计算中保留十进制精度。"""
from collections import defaultdict
from decimal import Decimal
from functools import partial
from itertools import pairwise
from statistics import mean

from energy import half_hour, integrate, shifts


def pressure(actions, params, assets, emit, targets=False):
    """一次接管先更新同泵全部点，再触发一次。重读只留检查记录。"""
    points = defaultdict(dict)
    latest = {}
    for a in actions:
        at = a["at"]
        if a["action"] == "period":
            if at % params["period"]:
                raise ValueError("周期时钟未对齐")
            for obj, (sample, value, cause) in latest.items():
                emit(at, obj, "pressure", sample, value, "MPa", cause, target="period")
            continue

        obj, sample = a["object"], a["id"]
        if a["action"] == "replay":
            emit(at, obj, "input", sample, None, "MPa", "same-position", "REPLAY")
            continue
        pair = points[obj]
        for field in ("inlet", "outlet"):
            if field in a["fields"]:
                pair[field] = (Decimal(a["fields"][field]), a["sample"], sample)
        if len(pair) < 2 or any(at - ts >= params["ttl"] for _, ts, _ in pair.values()):
            emit(at, obj, "pressure", sample, None, "MPa", "need-pair", "WAIT")
            continue

        outlet, inlet = pair["outlet"], pair["inlet"]
        value = outlet[0] - inlet[0]
        cause = f"{outlet[2]}-{inlet[2]}"
        if targets and at <= params["warmupThrough"]:
            continue
        previous = latest.get(obj)
        latest[obj] = sample, value, cause
        emit(at, obj, "pressure", sample, value, "MPa", cause,
             target="each" if targets else "business")
        if targets and (previous is None or previous[1] != value):
            emit(at, obj, "pressure", sample, value, "MPa", cause, target="change")


def current(a, latest, params, assets, emit):
    obj, at, ts = a["object"], a["at"], a["sample"]
    if obj in latest and ts < latest[obj]["sample"]:
        kept = latest[obj]
        emit(at, obj, "current", kept["id"], kept["fields"]["temperature"], "℃",
             "older-" + a["id"], "UNCHANGED")
        return None

    latest[obj] = a
    members = assets["members"]
    if any(m not in latest or at - latest[m]["sample"] >= params["ttl"] for m in members):
        emit(at, assets["unit"], "realtime", a["id"], None, "℃", "need-members", "WAIT")
        return None
    value = mean(Decimal(latest[m]["fields"]["temperature"]) for m in members)
    emit(at, assets["unit"], "realtime", a["id"], value, "℃",
         "+".join(latest[m]["id"] for m in members))
    return value


def window(samples, params, assets, emit, at, branch, end, by_sample=True):
    """按采样时间在每泵内切段，左闭右开。先校验各自的覆盖，再对泵等权。"""
    start = end - params["width"]
    span = (start, end)
    result = f"{branch}-{end}"
    weighted, arithmetic = [], []
    for obj in assets["members"]:
        readings = sorted((a for a in samples if a["object"] == obj and a["sample"] < end),
                          key=lambda a: a["sample"])
        integral = Decimal(0)
        covered = 0
        parts = []
        values = []
        for a, following in pairwise(readings + [{"sample": end}]):
            left = max(a["sample"], start)
            right = min(following["sample"], a["sample"] + params["ttl"])
            if right <= left:
                continue
            value = Decimal(a["fields"]["temperature"])
            integral += value * (right - left)
            covered += right - left
            parts.append(f"{a['id']}@{left}-{right}")
            if a["sample"] >= start:
                values.append(value)

        if covered != end - start:
            raise ValueError(f"{obj} {span} 覆盖不足 {covered}")
        weighted.append(integral / covered)
        emit(at, obj, "held", result, weighted[-1], "℃", "+".join(parts), span=span)
        if by_sample:
            arithmetic.append(mean(values))
            emit(at, obj, "samples", result, arithmetic[-1], "℃", f"n={len(values)}", span=span)

    if by_sample:
        emit(at, assets["unit"], "samples", result, mean(arithmetic), "℃", "equal", span=span)
    value = mean(weighted)
    emit(at, assets["unit"], "held", result, value, "℃", "equal", span=span)
    return value


def temperature(actions, params, assets, emit):
    if params["coveragePercent"] != 100:
        raise ValueError("仅核验全覆盖窗口")
    samples, latest, attempts = [], {}, {}
    end, unit = params["width"], assets["unit"]
    span = (0, end)
    timely = complete = None
    for a in actions:
        at, kind = a["at"], a["action"]
        if kind == "sample":
            samples.append(a)
            current(a, latest, params, assets, emit)
            if timely is not None and a["sample"] < end:
                emit(at, unit, "cutoff", f"timely-{end}", timely, "℃", "closed-" + a["id"],
                     "UNCHANGED", span)
        elif kind == "deadline":
            if a["end"] != at or at != end or a["branch"] != "timely" or timely is not None:
                raise ValueError("及时截止不符")
            timely = window(samples, params, assets, emit, at, "timely", end)
        elif kind == "progress":
            if a["branch"] != "complete" or complete is not None:
                raise ValueError("可信进度分支不符")
            if a["through"] >= end:
                complete = window(samples, params, assets, emit, at, "complete", end)
        elif kind in ("send", "lookup"):
            # 查证只改变原尝试的证据状态。未知回执不抹去已提交的业务值。
            key = a["target"], a["attempt"]
            if complete is None or (kind == "send") == (key in attempts):
                raise ValueError("无定稿、重复发送或查无原尝试")
            attempts[key] = a["receipt"]
            emit(at, unit, "receipt", f"complete-{end}", complete, "℃",
                 f"{kind}-{a['attempt']}", a["receipt"], span, a["target"])
        else:
            raise ValueError(kind)

        if timely is not None and complete is None:
            emit(at, unit, "held", f"complete-{end}", None, "℃", "need-progress", "WAIT",
                 span, revision=0)


class Alarm:
    """缺测取消未满时长的候选。已开启告警保留身份，直至连续恢复达标。"""

    def __init__(self, params, assets, emit):
        self.params, self.unit, self.emit = params, assets["unit"], emit
        self.open = False
        self.since = None
        self.events = []

    def observe(self, at, value):
        phase = "recover" if self.open else "trigger"
        matches = value is not None and (
            value <= self.params["lowInclusive"] if self.open else value > self.params["highExclusive"])
        if matches and self.since is None:
            self.since = at
            self.emit(at, self.unit, "candidate", f"{phase}-{at}", value, "℃", phase, "START")
        elif not matches and self.since is not None:
            self.emit(at, self.unit, "candidate", f"{phase}-{self.since}", value, "℃",
                      "missing" if value is None else "threshold", "CANCEL", (self.since, at))
            self.since = None

    def timer(self, at):
        phase = "recover" if self.open else "trigger"
        if self.since is None or at != self.since + self.params[phase + "After"]:
            raise ValueError(f"{at} 无到期候选")
        self.events.append(phase)
        self.emit(at, self.unit, "alarm", f"E{len(self.events)}", phase, "event", "A1",
                  span=(self.since, at))
        self.open = not self.open
        self.since = None


def interruption(actions, params, assets, emit):
    alarm = Alarm(params, assets, emit)
    for a in actions:
        if a["action"] == "timer":
            alarm.timer(a["at"])
        elif a["object"] == assets["unit"]:
            alarm.observe(a["at"], a["fields"]["temperature"])
        else:
            raise ValueError("告警对象不符")


def events(actions, params, assets, emit):
    """先按业务事件去重，再分别统计小时和两小时。期末状态取自逐次开关记录。"""
    opened = dict(params["initial"])
    seen, inputs = {}, []
    initial = len(opened)
    width = params["width"]
    for a in actions:
        at = a["at"]
        if a["action"] == "deadline":
            end = a["end"]
            start = end - width
            ranges = [(start, initial)]
            if start:
                ranges.append((0, len(params["initial"])))
            for left, before in ranges:
                period = [x for x in seen.values() if left <= x["sample"] < end]
                triggers = [x for x in period if x["fields"]["change"] == "trigger"]
                counts = dict(inputs=sum(left <= x["sample"] < end for x in inputs),
                              unique=len(period), triggers=len(triggers), recoveries=len(period) - len(triggers),
                              pumps=len({x["object"] for x in triggers}), opening=before, closing=len(opened))
                for metric, count in counts.items():
                    emit(at, assets["unit"], metric, f"{left}-{end}", count, "count", "period",
                         span=(left, end))
            initial = len(opened)
            continue

        inputs.append(a)
        obj, fields = a["object"], a["fields"]
        event, alarm, change = fields["event"], fields["alarm"], fields["change"]
        if event in seen:
            if any(seen[event][key] != a[key] for key in ("object", "fields", "sample")):
                raise ValueError(f"事件重发冲突 {event}")
            emit(at, obj, "input", a["id"], None, "event", event, "REPLAY")
            continue
        seen[event] = a
        if change == "trigger" and alarm not in opened:
            opened[alarm] = obj
        elif change == "recover" and opened.get(alarm) == obj:
            del opened[alarm]
        else:
            raise ValueError(f"告警状态冲突 {event}")
        start = a["sample"] // width * width
        emit(at, obj, "event", event, change, "event", alarm, span=(start, start + width))


def joint(actions, params, assets, emit):
    """同报同时驱动多个场景。分钟时钟分别提供采样进度和计量依据。"""
    alarm = Alarm(params, assets, emit)
    samples, latest = [], {}
    unit, end = assets["unit"], params["end"]
    for a in actions:
        at, kind = a["at"], a["action"]
        if kind == "sample":
            samples.append(a)
            if a["sample"] >= end:
                emit(at, a["object"], "boundary", a["id"], None, "sample", "next-period", "EXCLUDED")
                continue
            pressure([a], params, assets, emit)
            alarm.observe(at, current(a, latest, params, assets, emit))
        elif kind == "timer":
            alarm.timer(at)
        elif kind == "progress":
            window(samples, params, assets, emit, at, "complete", a["through"], by_sample=False)
            if a["through"] == end:
                for phase in ("trigger", "recover"):
                    emit(at, unit, phase, "total", alarm.events.count(phase), "count", "events",
                         span=(0, end))
                emit(at, unit, "closing", "total", int(alarm.open), "count", "state", span=(0, end))
        elif kind == "coverage":
            stop = a["end"]
            start = stop - params["width"]
            for obj in assets["members"]:
                member = [x for x in samples if x["object"] == obj]
                value, covered = integrate(member, start, stop, params["ttl"])
                if covered != stop - start:
                    raise ValueError(f"{obj} 电量缺段")
                emit(at, obj, "energy", f"minute-{stop}", value, "kWh", "power", span=(start, stop))
        elif kind == "expire":
            if at != max(x["sample"] for x in samples) + params["ttl"]:
                raise ValueError("失效时刻不符")
            emit(at, unit, "expiry", "last", None, "℃", "expired", "UNKNOWN")
        else:
            raise ValueError(kind)


CALCULATE = {
    "pressure": pressure,
    "targets": partial(pressure, targets=True),
    "window": temperature,
    "alarm": interruption,
    "events": events,
    "energy": half_hour,
    "shifts": shifts,
    "joint": joint,
}
