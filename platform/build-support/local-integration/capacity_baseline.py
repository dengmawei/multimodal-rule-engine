"""只读复核旧版双目标小时轮。新协议按预期效果逐项计时，允许回执有空洞。"""
import argparse
import csv
import hashlib
import json
from dataclasses import dataclass
from pathlib import Path

HOUR = Path(__file__).resolve().parents[2] / "docs/temperature-capacity/pipeline/hour"
RATE = 5000
SECOND = 1_000_000_000


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def budgets():
    inputs = 3600 * RATE
    mixed = dict(pressure=inputs, snapshot=3600 // 5 * 100, energy=3600 // 60 * 10000)
    return dict(inputsPerHour=inputs, temperature=inputs, mixed=mixed, mixedTotal=sum(mixed.values()),
                minutePeak=RATE + 100 + 10000, legacyResponsibilities=inputs * 2)


def history(folder=HOUR, receipts=None):
    summary = folder / "summary.json"
    curve = folder / "curve.csv"
    s = json.loads(summary.read_text(encoding="utf8"))
    with curve.open(encoding="utf8", newline="") as data:
        rows = list(csv.DictReader(data))

    seconds = s["seconds"]
    total = s["planned"]
    require(s["scenario"] == "steady" and seconds == 3600 and total == seconds * RATE, "小时轮规格错误")
    require([r["phase"] for r in rows] == ["load"] * seconds + ["deadline"] + ["cooldown"] * 30
            + ["final"], "计量阶段或点数错误")
    require(rows[seconds] == s["deadline"], "截止采样与原摘要不同")

    # 只对旧报告已检查连续来源前缀的两端取短边。峰值的两段必须来自同一个点。
    points = []
    previous = (-1, 0, 0, 0, 0)
    for i, row in enumerate(rows[:seconds]):
        current = tuple(int(row[k]) for k in ("timeUs", "broker", "committed", "A", "B"))
        us, source, committed, a, b = current
        require(us // 1_000_000 == i and all(x >= y for x, y in zip(current, previous)), "采样时序异常")
        require(max(a, b) <= committed <= source <= total, "采样位置异常")
        previous = current
        points.append(dict(timeUs=us, source=source, committed=committed, A=a, B=b,
                           gap=source - min(a, b), beforeCommit=source - committed,
                           afterCommit=committed - min(a, b)))
    peak = max(points, key=lambda p: p["gap"])

    source, committed = s["deadlineReceived"], s["deadlineCommitted"]
    targets = s["targets"]
    ack = {k: targets[k]["deadlineAck"] for k in "AB"}
    both = min(ack.values())
    require(0 <= both <= max(ack.values()) <= committed <= source <= total, "精确截止位置异常")
    gap = total - both
    rate = round(both / seconds, 2)
    require((both, gap, rate) == (s["deadlineBoth"], s["deadlineGap"], s["deadlinePerSecond"]),
            "截止摘要不符")
    passed = s["hourEligible"] and both == total and s["lastSendUs"] <= seconds * 1_000_000
    require(passed == s["capacityPassed"], "原容量结论不符")

    final = {k: targets[k]["confirmed"] for k in "AB"}
    require(s["received"] == s["committed"] == total and all(
        ack[k] <= final[k] == int(rows[-1][k]) == targets[k]["effects"] == total for k in "AB"
    ) and total - min(final.values()) == s["finalGap"], "排空结果不符")
    drain = max(t["lastAckUs"] for t in targets.values()) - s["lastSendUs"]
    require(drain == s["drainAfterLastSendUs"], "排空时间不符")

    # 摘要相等只说明原文件身份一致，逐笔业务核对仍须运行原核账器。
    if receipts is not None:
        require(receipts.stat().st_size == s["receiptsBytes"] and digest(receipts) == s["receiptsSha256"],
                "回执原件不符")
    return dict(summarySha256=digest(summary), curveSha256=digest(curve), loadPoints=len(points),
                peak=peak, sampledDeadline=rows[seconds],
                exact=dict(planned=total, source=source, committed=committed, ack=ack, both=both,
                           gap=gap, beforeSource=total - source, beforeCommit=source - committed,
                           afterCommit=committed - both, rate=rate, passed=passed),
                final=final, finalGap=total - min(final.values()), drainAfterLastSendUs=drain,
                reportedBSendToAckP99Us=targets["B"]["sendToAckP99Us"],
                receiptsBytes=s["receiptsBytes"], receiptsSha256=s["receiptsSha256"],
                originalMatched=receipts is not None, individuallyRechecked=False)


@dataclass(frozen=True)
class Expected:
    target: str
    branch: str
    identity: str
    # 即时传每个必要输入的首次接收时刻。周期传约定到期和必要外部依据首次可得时刻。
    first_inputs: tuple[int, ...] = ()
    due: int | None = None
    external: int | None = None

    def origin(self):
        if self.branch in ("temperature", "pressure"):
            require(self.first_inputs and self.due is None and self.external is None, "即时起点错误")
            return max(self.first_inputs)
        require(self.branch in ("snapshot", "energy") and not self.first_inputs
                and self.due is not None and self.external is not None, "周期起点错误")
        return max(self.due, self.external)


@dataclass(frozen=True)
class Attempt:
    target: str
    branch: str
    identity: str
    sent: int
    confirmed: int | None
    timed_out: bool = False


def account(expected, attempts, *, error_ns):
    """每次调用对应一个冻结的观察截止。误差界含两端精度。回执缺失仍占应发分母。"""
    require(error_ns is None or error_ns >= 0, "时钟误差异常")
    expected = list(expected)
    ledger = {}
    result = {}
    for event in expected:
        key = event.target, event.branch, event.identity
        require(key not in ledger, "应发身份重复")
        ledger[key] = []
        result.setdefault(key[:2], dict(expected=0, retries=0, timeouts=0, unconfirmed=0,
                                        onTime=0, uncertain=0, latencyNs=[], fromDueNs=[]))
        result[key[:2]]["expected"] += 1
    for item in attempts:
        key = item.target, item.branch, item.identity
        require(key in ledger, "未知目标或效果")
        history_rows = ledger[key]
        require(not history_rows or (history_rows[-1].confirmed is None
                and item.sent >= history_rows[-1].sent), "重复确认或重试倒序")
        history_rows.append(item)

    for event in expected:
        key = event.target, event.branch, event.identity
        stats = result[key[:2]]
        rows = ledger[key]
        origin = event.origin()
        stats["retries"] += max(len(rows) - 1, 0)
        stats["timeouts"] += sum(r.timed_out for r in rows)
        for r in rows:
            require(r.sent >= origin and (r.confirmed is None or r.confirmed >= r.sent), "时钟倒退")
        if not rows or rows[-1].confirmed is None:
            stats["unconfirmed"] += 1
            continue
        ack = rows[-1].confirmed
        elapsed = ack - origin
        limit = (5 if event.branch == "energy" else 1) * SECOND
        if error_ns is None or elapsed - error_ns <= limit < elapsed + error_ns:
            stats["uncertain"] += 1
        elif elapsed <= limit:
            stats["onTime"] += 1
        stats["latencyNs"].append(elapsed)
        if event.due is not None:
            stats["fromDueNs"].append(ack - event.due)

    for stats in result.values():
        times = sorted(stats.pop("latencyNs"))
        rank = (len(times) * 99 + 99) // 100
        stats["confirmedP99Ns"] = times[rank - 1] if times and error_ns is not None else None
        stats["onTimeFraction"] = stats["onTime"] / stats["expected"]
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--hour", type=Path, default=HOUR)
    parser.add_argument("--receipts", type=Path, help="可选，仅核完整原件字节数和 SHA-256")
    args = parser.parse_args()
    print(json.dumps(dict(history=history(args.hour, args.receipts), budgets=budgets()), indent=2))
