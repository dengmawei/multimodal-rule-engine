"""只对本轮独占目标 A 核账。目标收到请求、原子移动和准备回复是不同的观察点。"""

import re
from pathlib import Path

from ledger import instant, require

EVENTS = "receipt-events.tsv"
FIELDS = (
    "method",
    "outcome",
    "target",
    "effect",
    "attempt",
    "payloadDigest",
    "receivedMs",
    "beforeMoveMs",
    "afterMoveMs",
    "decidedMs",
)


def enable(root, command):
    # 只增补该临时目录的目标夹具配置，不能把令牌带到报告目录。
    path = root / "A.properties"
    require(
        path.is_file()
        and Path(command[-1]) == path
        and command[-2] == "io.gewu.platform.verification.ReceiptTargetProcess",
        "unexpected receiver",
    )
    with path.open("a", encoding="utf8") as config:
        config.write("\nrecord-effect-evidence=true\n")


def read_events(folder):
    raw = (folder / EVENTS).read_bytes()
    require(raw.endswith(b"\n"), "empty or partial target evidence")
    events = []
    for line in raw.decode("ascii").splitlines():
        row = dict(zip(FIELDS, line.split("\t"), strict=True))
        for name in FIELDS[6:]:
            value = row[name]
            require(value == "-" or value.isdecimal(), "malformed observation clock")
            row[name] = None if value == "-" else int(value)
        validate(row)
        events.append(row)
    return events


def validate(row):
    require(
        row.keys() == set(FIELDS)
        and re.fullmatch(r"[A-Za-z0-9._-]{1,128}", row["target"])
        and re.fullmatch(r"effect-[0-9a-f]{64}", row["effect"])
        and re.fullmatch(r"[a-z0-9-]{1,128}", row["attempt"])
        and re.fullmatch(r"-|sha256:[0-9a-f]{64}", row["payloadDigest"]),
        "malformed target identity",
    )
    received, before, after, decided = (row[k] for k in FIELDS[6:])
    require(instant(received) and instant(decided) and 0 < received <= decided, "target clock")
    pair = row["method"], row["outcome"]
    if pair == ("PUT", "MOVE"):
        require(
            instant(before) and instant(after) and received <= before <= after <= decided,
            "missing or invalid move interval",
        )
    else:
        require(
            pair
            in {
                ("PUT", "REPEAT"),
                ("PUT", "CONFLICT"),
                ("GET", "FOUND"),
                ("GET", "ABSENT"),
                ("GET", "BLOCKED"),
                ("GET", "UNSUPPORTED"),
            }
            and before is None
            and after is None,
            "spurious move",
        )


def verify_events(history, receiver):
    """分段预演有意丢第一笔响应。HTTP 原尝试与每次查询逐项对照，不能用最终效果补缺失记录。"""
    events = receiver.get("events")
    require(isinstance(events, list) and events, "missing target observations")
    operations = [
        (s["receipt"], op) for s in history for op in s["receipt"]["effects"] if op["target"] == "A"
    ]
    previous = 0
    applied, blocked = [], []
    for row, (receipt, op) in zip(events, operations, strict=True):
        validate(row)
        require(
            all(row[k] == op[k] for k in ("target", "effect", "attempt", "payloadDigest"))
            and row["attempt"] != "-"
            and row["payloadDigest"] != "-",
            "target request mismatch",
        )
        require(
            max(previous, receipt["started"]) <= row["receivedMs"]
            and row["decidedMs"] <= receipt["observed"],
            "target outside segment",
        )
        previous = row["decidedMs"]
        if op["operation"] == "SEND":
            require(row["outcome"] == "MOVE" and row["effect"] not in applied, "missing or repeated move")
            applied.append(row["effect"])
        else:
            expected = "FOUND" if op["confirmed"] else "BLOCKED"
            require(
                op["operation"] == "LOOKUP" and row["outcome"] == expected and row["effect"] in applied,
                "target lookup mismatch",
            )
            if expected == "BLOCKED":
                blocked.append(row["effect"])
    require(applied == receiver["applied"] and blocked == receiver["blocked"], "target journal mismatch")


def at_cutoff(events, cutoff):
    """只分类已经逐笔核对的 A 端生效区间。截止点含该毫秒，跨界保留不确定。"""
    require(instant(cutoff), "invalid cutoff")
    groups = {"byCutoff": [], "uncertain": [], "afterCutoff": []}
    moved = set()
    for row in events:
        validate(row)
        require(row["target"] == "A", "foreign target")
        if row["outcome"] == "MOVE":
            require(row["effect"] not in moved, "duplicate atomic move")
            moved.add(row["effect"])
            if row["afterMoveMs"] <= cutoff:
                key = "byCutoff"
            elif row["beforeMoveMs"] > cutoff:
                key = "afterCutoff"
            else:
                key = "uncertain"
            groups[key].append(row["effect"])
    require(moved, "missing atomic move")
    return {"target": "A", "cutoffMs": cutoff, **groups}
