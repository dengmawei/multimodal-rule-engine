"""多批离线核账。预期由独立参照给出，不从实收行反推分母。字段仅属测试夹具。"""

import json
import re
import sys
from collections import defaultdict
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
    owner, next_offset = {}, {}
    for b in batches:
        part, start, end = b["partition"], b["first"], b["next"]
        require(
            all(instant(v) for v in (part, start, end))
            and start < end
            and start == next_offset.get(part, start),
            "batch gap or overlap",
        )
        next_offset[part] = end
        for pos in range(start, end):
            owner[(part, pos)] = b["batch"]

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
    for (stage, part, seq), row in stages.items():
        at = row["committed"]
        require(instant(seq) and instant(part) and instant(at) and at <= drain, "stage clock")
        clocks[(stage, part)].append((seq, at))
        require(
            row["inputs"] and len({tuple(i) for i in row["inputs"]}) == len(row["inputs"]), "stage lineage"
        )
        for ref in row["inputs"]:
            origin = inputs.get(tuple(ref))
            require(origin and origin["batch"] == row["batch"] and origin["received"] <= at, "stage source")
            covered.add(tuple(ref))
        for ref in row["parents"]:
            parent = stages.get(tuple(ref))
            require(
                parent and parent["batch"] == row["batch"] and parent["committed"] <= at, "stage dependency"
            )
        for output in row["outputs"]:
            require(output and output not in outputs, "duplicate output")
            outputs[output] = row
    require(covered == inputs.keys(), "input not consumed")
    for values in clocks.values():
        values.sort()
        require(
            all(b == a + 1 and end >= start for (a, start), (b, end) in pairwise(values)),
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
                {"stage": s, "partition": p, "commits": sum(at <= watermark for _, at in items)}
                for (s, p), items in sorted(clocks.items())
            ],
            "targets": groups,
        }

    return {"scope": scope, "cutoff": snapshot(cutoff), "drained": snapshot(drain)}


if __name__ == "__main__":
    plan, observed = (json.loads(Path(f).read_bytes()) for f in sys.argv[1:])
    print(json.dumps(reconcile(plan, observed), ensure_ascii=False, indent=2))
