"""多批离线核账。预期由独立参照给出，不从实收行反推分母。字段仅属测试夹具。"""

import json
import re
import sys
from collections import defaultdict
from graphlib import CycleError, TopologicalSorter
from itertools import pairwise
from pathlib import Path


def require(value, reason):
    if not value:
        raise ValueError(reason)


def index(rows, fields, name):
    result = {}
    for row in rows:
        identity = tuple(row[field] for field in fields)
        require(all(v is not None and v != "" for v in identity), name + " empty identity")
        require(identity not in result, name + " duplicate")
        result[identity] = row
    return result


def instant(value):
    return type(value) is int and value >= 0


def valid_digest(value):
    return isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value)


def segment_offsets(start, end, positions, limit, drain):
    """接管游标连续，Kafka 原报可以跳号。空读不得越过不可见的尾部。"""
    require(instant(start) and instant(end) and end >= start, "segment cursor")
    require(type(drain) is bool and instant(limit) and 1 <= limit <= 32, "segment approval")
    require(isinstance(positions, list) and len(positions) <= limit, "segment size")
    require(
        all(instant(p) and start <= p < end for p in positions)
        and all(a < b for a, b in pairwise(positions)),
        "segment offsets",
    )
    require(end == (positions[-1] + 1 if positions else start), "segment prefix")
    require(not drain or end == start, "drain advanced")


def batch_owners(scope, batches):
    # 旧夹具的稠密位点由独立计划声明。分段夹具必须显式列出每段可见位点，不能据差值补数据。
    explicit = "endOffsetExclusive" in scope
    owner, next_offset = {}, {}
    unresolved = 0
    if explicit:
        require(batches, "missing segments")
        part = scope["sourcePartition"]
        first, end = scope["startOffset"], scope["endOffsetExclusive"]
        require(instant(part) and instant(first) and instant(end) and first < end, "segment authorization")
        next_offset[part] = first
    for number, b in enumerate(batches, 1):
        part, start, stop = b["partition"], b["first"], b["next"]
        require(
            all(instant(v) for v in (part, start, stop)) and start == next_offset.get(part, start),
            "batch gap or overlap",
        )
        if explicit:
            require(
                part == scope["sourcePartition"]
                and stop <= end
                and (start < end or unresolved > 0)
                and instant(b["number"])
                and b["number"] == number
                and b["drain"] is (unresolved > 0),
                "segment order",
            )
            positions = b["offsets"]
            segment_offsets(start, stop, positions, scope["maxRecords"], b["drain"])
            unresolved = b["unresolved"]
            require(instant(unresolved), "segment backlog")
        else:
            require(start < stop and "offsets" not in b and "drain" not in b, "batch gap or overlap")
            positions = range(start, stop)
        next_offset[part] = stop
        for pos in positions:
            owner[(part, pos)] = b["batch"]
    if explicit:
        require(stop == end and unresolved == 0, "incomplete segments")
    return owner


def reconcile(expected, actual):
    scope = expected["scope"]
    require(
        scope == actual["scope"]
        and all(scope[k] for k in ("run", "graph", "revision", "fingerprint", "source", "topic", "clock")),
        "scope mismatch",
    )
    cutoff, drain = expected["cutoff"], actual["drain"]
    require(instant(cutoff) and instant(drain) and cutoff <= drain, "wrong watermark")
    batches = expected["batches"]
    require(len(batches) >= 2 and actual["batches"] == batches, "batch mismatch")
    index(batches, ("batch",), "batch")
    owner = batch_owners(scope, batches)
    order = {b["batch"]: n for n, b in enumerate(batches)}
    segmented = "endOffsetExclusive" in scope

    for name in ("input", "stages", "effects", "operations", "receiver"):
        require(all(r["run"] == scope["run"] for r in actual[name]), name + " foreign run")

    def match(name, keys, payload):
        planned = index(expected[name], keys, name)
        rows = index(actual[name], keys, name)
        require(planned and planned.keys() == rows.keys(), name + " missing or extra")
        for identity, row in rows.items():
            require(all(row[k] == planned[identity][k] for k in payload), name + " mismatch")
            require(valid_digest(row["digest"]), name + " missing digest")
        return rows

    inputs = match("input", ("partition", "offset"), ("batch", "digest"))
    require(inputs.keys() == owner.keys(), "incorrect input denominator")
    for position, row in inputs.items():
        require(row["batch"] == owner[position], "wrong input owner")
        require(instant(row["received"]) and row["received"] <= drain, "input clock")

    # 每条提交用阶段、分区、序号定位。一个帧可覆盖多笔输入，保留无输出的状态帧。
    stages = match(
        "stages", ("stage", "partition", "sequence"), ("batch", "inputs", "parents", "outputs", "digest")
    )
    clocks, outputs, covered = defaultdict(list), {}, set()
    lineage = TopologicalSorter()
    for (stage, part, seq), row in stages.items():
        at = row["committed"]
        require(instant(seq) and instant(part) and instant(at) and at <= drain, "stage clock")
        require(row["batch"] in order, "stage batch")
        batch = order[row["batch"]]
        require(not batches[batch].get("drain"), "compute during drain")
        clocks[(stage, part)].append((seq, at, batch))
        require(
            (row["inputs"] or (segmented and row["parents"]))
            and len({tuple(i) for i in row["inputs"]}) == len(row["inputs"])
            and len({tuple(i) for i in row["parents"]}) == len(row["parents"]),
            "stage lineage",
        )
        for ref in row["inputs"]:
            origin = inputs.get(tuple(ref))
            require(origin and origin["batch"] == row["batch"] and origin["received"] <= at, "stage source")
            covered.add(tuple(ref))
        lineage.add((stage, part, seq), *map(tuple, row["parents"]))
        for ref in row["parents"]:
            parent = stages.get(tuple(ref))
            require(
                parent
                and parent["committed"] <= at
                and (parent["batch"] == row["batch"] or segmented and order[parent["batch"]] < batch)
                and (tuple(ref[:2]) != (stage, part) or ref[2] < seq),
                "stage dependency",
            )
        for output in row["outputs"]:
            require(output and output not in outputs, "duplicate output")
            outputs[output] = row
    require(covered == inputs.keys(), "input not consumed")
    try:
        lineage.prepare()
    except CycleError as error:
        raise ValueError("cyclic stage dependency") from error
    for values in clocks.values():
        values.sort()
        require(
            all(b == a + 1 and end >= start and j >= i for (a, start, i), (b, end, j) in pairwise(values)),
            "stage gap or clock",
        )

    # 业务输出与目标绑定构成一笔责任。效果、原尝试和接收端实效分别核对。
    obligations = match("effects", ("output", "target", "binding"), ("batch", "digest"))
    require({out for out, _, _ in obligations} == outputs.keys(), "unmatched output")
    index(actual["effects"], ("attempt",), "original attempt")
    effects = index(actual["effects"], ("effect",), "effect")
    receivers = index(actual["receiver"], ("effect",), "receiver")
    require(effects.keys() == receivers.keys(), "receiver missing or extra")
    index(actual["receiver"], ("target", "binding", "receipt"), "receipt")
    operations = defaultdict(list)
    for op in actual["operations"]:
        operations[(op["effect"],)].append(op)
    require(effects.keys() == operations.keys(), "operation missing or extra")
    target_times = defaultdict(list)
    for identity, e in effects.items():
        row = outputs.get(e["output"])
        require(row and e["batch"] == row["batch"], "wrong output owner")
        receiver = receivers[identity]
        for item in [receiver, *operations[identity]]:
            require(
                all(item[k] == e[k] for k in ("output", "target", "binding", "attempt", "digest")),
                "target or attempt mismatch",
            )
        # 逐笔验证所有查证均指向首次 SEND。未知只可查证，一次确认后禁止再次操作。
        ops = sorted(operations[identity], key=lambda op: op["seq"])
        previous = row["committed"]
        for n, op in enumerate(ops):
            require(op["seq"] == n and op["kind"] == ("SEND" if not n else "LOOKUP"), "resend or lookup gap")
            require(
                instant(op["at"])
                and instant(op["observed"])
                and previous <= op["at"] <= op["observed"] <= drain,
                "operation clock",
            )
            previous = op["observed"]
            if n < len(ops) - 1:
                require(op["result"] == "UNKNOWN" and op.get("receipt") is None, "premature confirmation")
            else:
                require(
                    op["result"] == "CONFIRMED" and op["receipt"] == receiver["receipt"],
                    "unconfirmed receipt",
                )
        sent, applied = ops[0]["at"], receiver["applied"]
        require(instant(applied) and sent <= applied <= previous, "effect clock")
        unknown_since = ops[0]["observed"] if len(ops) > 1 else None
        target_times[(e["target"], e["binding"])].append(
            (row["committed"], sent, applied, previous, unknown_since)
        )

    def snapshot(watermark):
        groups = []
        for (target, binding), values in sorted(target_times.items()):
            committed, sent, applied, confirmed = (sum(v[i] <= watermark for v in values) for i in range(4))
            unknown = sum(start is not None and start <= watermark < end for _, _, _, end, start in values)
            groups.append(
                {
                    "target": target,
                    "binding": binding,
                    "expected": len(values),
                    "committed": committed,
                    "sent": sent,
                    "applied": applied,
                    "confirmed": confirmed,
                    "notCommitted": len(values) - committed,
                    "backlog": committed - confirmed,
                    "unknown": unknown,
                    "inFlight": sent - confirmed - unknown,
                }
            )
        return {
            "at": watermark,
            "received": sum(r["received"] <= watermark for r in inputs.values()),
            "stages": [
                {"stage": s, "partition": p, "commits": sum(at <= watermark for _, at, _ in items)}
                for (s, p), items in sorted(clocks.items())
            ],
            "targets": groups,
        }

    return {"scope": scope, "cutoff": snapshot(cutoff), "drained": snapshot(drain)}


if __name__ == "__main__":
    plan, observed = (json.loads(Path(f).read_bytes()) for f in sys.argv[1:])
    print(json.dumps(reconcile(plan, observed), ensure_ascii=False, indent=2))
