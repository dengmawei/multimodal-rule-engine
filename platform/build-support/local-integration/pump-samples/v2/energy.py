"""用表计相邻实测和功率有效区间分别核对电量。跨表号没有差值证据。"""
from decimal import Decimal
from itertools import pairwise


def meter_segments(samples):
    for first, last in pairwise(samples):
        left, right = first["fields"], last["fields"]
        value = None
        if left["meter"] == right["meter"]:
            value = Decimal(right["reading"]) - Decimal(left["reading"])
            if value < 0:
                raise ValueError("表底倒退")
        yield first["sample"], last["sample"], value, last["at"]


def integrate(samples, start, end, ttl):
    """前值保持只能延续到下次采样、失效或区间结束，边界新报不能反填。"""
    total = Decimal(0)
    covered = 0
    readings = [s for s in samples if s["sample"] < end]
    for first, last in pairwise(readings + [{"sample": end}]):
        left = max(first["sample"], start)
        right = min(last["sample"], first["sample"] + ttl)
        duration = max(0, right - left)
        total += Decimal(first["fields"]["power"]) * duration
        covered += duration
    return total / 3600, covered


def half_hour(actions, params, assets, emit):
    samples, cutoff = actions[:-1], actions[-1]
    obj, = {a["object"] for a in samples}
    end, at = cutoff["end"], cutoff["at"]
    span = (0, end)
    amounts = {}
    segments = list(meter_segments(samples))
    for start, stop, amount, received in segments:
        emit(received, obj, "delta", f"{start}-{stop}", amount, "kWh", "meter", span=(start, stop))
    amounts["meter"] = sum(v for _, _, v, _ in segments)
    emit(at, obj, "meter", "half", amounts["meter"], "kWh", "continuous", span=span)

    for metric, ttl in [("power", params["ttl"]), ("short", params["shortTtl"])]:
        total, seconds = integrate(samples, 0, end, ttl)
        reason = f"covered-{seconds}"
        emit(at, obj, metric + "-confirmed", "half", total, "kWh", reason, span=span)
        amounts[metric] = total if seconds == end else None
        emit(at, obj, metric + "-full", "half", amounts[metric], "kWh", reason,
             "FINAL" if seconds == end else "UNKNOWN", span)

    primary = params["primary"]
    if primary not in ("meter", "power") or amounts[primary] is None:
        raise ValueError("主计量路径无完整量")
    emit(at, obj, "ledger", "half", amounts[primary], "kWh", primary, span=span)


def shifts(actions, params, assets, emit):
    """每班只用当时已接管的区间。日末直接看原始区间，另列班次未能入账的原因。"""
    samples, assigned, cutoffs = [], Decimal(0), {}
    bounds = params["bounds"]
    for a in actions:
        if a["action"] == "sample":
            samples.append(a)
            continue

        obj, = {x["object"] for x in samples}
        end, at = a["end"], a["at"]
        index = len(cutoffs)
        left = bounds[index]
        if end != bounds[index + 1] or at != end + params["delay"]:
            raise ValueError("班次截止不符")
        cutoffs[end] = at
        known = [(s, e, v) for s, e, v, _ in meter_segments(samples)
                 if s >= left and e <= end and v is not None]
        amount = sum(v for _, _, v in known)
        assigned += amount
        complete = sum(e - s for s, e, _ in known) == end - left
        result = f"shift-{index+1}"
        emit(at, obj, "shift-confirmed", result, amount, "kWh", "allocated", span=(left, end))
        emit(at, obj, "shift-full", result, amount if complete else None, "kWh",
             "covered" if complete else "gap", "FINAL" if complete else "UNKNOWN", (left, end))

    direct, extras, covered = Decimal(0), Decimal(0), 0
    for start, stop, value, received in meter_segments(samples):
        span = (start, stop)
        key = f"{start}-{stop}"
        if value is None:
            emit(received, obj, "delta", key, None, "kWh", "missing-terminal", "UNKNOWN", span)
            continue
        direct += value
        covered += stop - start
        emit(received, obj, "delta", key, value, "kWh", "meter", span=span)
        boundary = next(b for b in cutoffs if b > start)
        if stop > boundary or received > cutoffs[boundary]:
            reason = "unallocated" if stop > boundary else "after-cutoff"
            emit(received, obj, "difference", key, value, "kWh", reason, span=span)
            extras += value

    span = (bounds[0], bounds[-1])
    complete = covered == span[1] - span[0]
    if assigned + extras != direct:
        raise ValueError("原始区间与分班核对不平")
    emit(at, obj, "assigned", "day", assigned, "kWh", "shifts", span=span)
    emit(at, obj, "day-confirmed", "day", direct, "kWh", "direct", span=span)
    emit(at, obj, "day-full", "day", direct if complete else None, "kWh",
         "covered" if complete else "gap", "FINAL" if complete else "UNKNOWN", span)
