"""从逐笔回执、提交批和主机曲线复算组合负载。核账平衡不等于吞吐达标。"""
import argparse
import json
from pathlib import Path

from temperature_report import document as read, identity, p99, require, rows


def proof_ids(source, offset, pump, name):
    # 独立重算保留的业务身份。来源位置和尝试序号是 int64，规范编码为字符串。
    trigger = identity("trigger", "sampling-trigger-v1", source, 0, str(offset), f"reading-{offset}", f"P{pump:03}")
    output = identity("output", "business-output-v1", "plant-a", "U", "dp", trigger, "out", 0)
    effect = identity("effect", "delivery-effect-v1", output, name, "1")
    return effect, identity("attempt", "delivery-attempt-v1", effect, "1")


def windows(start):
    seconds = start["seconds"]
    require(seconds > 0 and seconds % 3 == 0 and start["rate"] == 5000, "invalid schedule")
    phases = ("normal", "slow", "recovery") if start["profile"] == "MIXED" else ("normal",)
    return dict.fromkeys(phases, seconds // len(phases)) | {"cooldown": start["cooldown"]}


def phase(start, time_us):
    for stage, duration in windows(start).items():
        time_us -= 1000000 * duration
        if time_us < 0:
            return stage
    return "cooldown"


def target(start, end, name, ledger, batches):
    hot = start["profile"] in ("HOT", "MIXED")
    stats = {k: dict(puts=0, confirmed=0, unknown=0, queries=0, service=[], latency=[]) for k in windows(start)}
    offsets, effects, attempts, receipts, unresolved = set(), set(), set(), set(), {}
    previous = 0
    for r in ledger:
        i = int(r["offset"])
        sent, saved, begin, done = (int(r[k]) for k in ("sendUs", "commitUs", "beginUs", "endUs"))
        require(0 <= i < end["committed"] and batches[i // 20] == saved, "offset outside commit")
        require(0 <= sent <= saved <= begin <= done and previous <= begin, "time regression")
        previous = done
        require(int(r["pump"]) == (1 if i % (10 if hot else 2) else 2) and int(r["dp"]) == 50 + i % 71,
                "wrong pump or value")
        slow = name == "B" and phase(start, begin) == "slow"
        require(int(r["delayMs"]) == (200 if slow else 0) and (not slow or done - begin >= 200000), "wrong fault")
        proof = (r["effect"], r["attempt"], r["receipt"])
        effect, attempt, receipt = proof
        require((effect, attempt) == proof_ids(start["source"], i, int(r["pump"]), name), "identity mismatch")
        bucket = stats[phase(start, done)]
        if r["method"] == "PUT":
            require(i not in offsets and effect not in effects and attempt not in attempts and receipt not in receipts,
                    "duplicate PUT or receipt")
            require(receipt == f"saved-{name}-{len(offsets) + 1}", "wrong target or missing receipt")
            offsets.add(i)
            effects.add(effect)
            attempts.add(attempt)
            receipts.add(receipt)
            bucket["puts"] += 1
            if r["state"] == "UNKNOWN":
                require(slow, "unexpected lost receipt")
                unresolved[i] = proof
                bucket["unknown"] += 1
                continue
        else:
            require(r["method"] == "GET" and unresolved.pop(i, None) == proof, "lookup changed original attempt")
            bucket["queries"] += 1
        require(r["state"] == "ACKNOWLEDGED", "unconfirmed response")
        bucket["confirmed"] += 1
        bucket["service"].append(done - begin)
        bucket["latency"].append(done - sent)

    expected_loss = int(name == "B" and start["profile"] == "MIXED")
    queries = sum(v["queries"] for v in stats.values())
    require(not unresolved and queries == expected_loss, "lost receipt not reconciled")
    n = len(offsets)
    require(n > 0 and end[name] == dict(effects=n, confirmed=n, unknown=0, queries=queries,
                                       pending=end["committed"] - n, gap=end["accepted"] - n), "target balance")
    for stage, duration in windows(start).items():
        entry = stats[stage]
        entry["serviceP99Us"] = p99(entry.pop("service"))
        entry["inputP99Us"] = p99(entry.pop("latency"))
        if stage != "cooldown":
            require(entry["confirmed"] > 0, "missing delivery stage")
            entry["confirmedPerSecond"] = round(entry["confirmed"] / duration, 3)
    return stats


def report(folder):
    start, end = read(folder, "start"), read(folder, "end")
    seconds, profile = start["seconds"], start["profile"]
    total = seconds * 5000
    require(end["accepted"] == total and 0 < end["committed"] <= total, "input balance")
    require(end["secondary"] == (0 if profile == "SINGLE" else end["committed"]), "secondary mismatch")
    require(end["subscribed"] == (0 if profile in ("SINGLE", "MULTI") else end["committed"]), "cursor mismatch")
    transfer = read(folder, "transfer")
    require(transfer["pending"] == 40 and transfer["before"]["nextPosition"] == transfer["after"]["nextPosition"] == 20
            and transfer["before"]["frameDigest"] == transfer["after"]["frameDigest"], "transfer mismatch")
    if profile in ("BACKUP", "HOT", "MIXED"):
        raw = read(folder, "archive")
        require(0 < end["raw"] <= raw["rows"] <= total and 0 <= raw["unconfirmed"] == raw["rows"] - end["raw"] <= 64,
                "archive mismatch")
        if (folder / "backup-status.json").exists():
            status = read(folder, "backup-status")
            require(status["state"] == "ENABLED" and status["query"]["sourceInstanceId"] == start["source"]
                    and 0 < status["committedAt"] <= status["observedAt"], "backup observation")
    else:
        require(end["raw"] == 0, "unexpected backup")

    batches = []
    for r in rows(folder, "batches"):
        require(int(r["next"]) == (len(batches) + 1) * 20, "commit gap")
        batches.append(int(r["commitUs"]))
    require(len(batches) * 20 == end["committed"], "commit count")
    targets = {name: target(start, end, name, rows(folder, name), batches) for name in "AB"}
    curve = list(rows(folder, "curve"))
    require(len(curve) == seconds + start["cooldown"] + 1, "curve incomplete")
    peak = {name: 0 for name in "AB"}
    previous = {}
    max_lag = 0
    for sec, r in enumerate(curve):
        current = {key: int(value) for key, value in r.items() if key != "phase"}
        require(all(value >= previous.get(key, 0) for key, value in current.items()), "curve regression")
        require(current["timeUs"] >= sec * 1000000 and r["phase"] == phase(start, current["timeUs"]), "phase")
        require(current["committed"] <= current["accepted"] <= current["issued"] <= total, "source curve")
        max_lag = max(max_lag, min(total, current["timeUs"] // 200) - current["issued"])
        for name in "AB":
            require(current["confirmed" + name] <= current["effects" + name] <= current["committed"], "target curve")
            peak[name] = max(peak[name], current["committed"] - current["confirmed" + name])
        previous = current
    host = list(rows(folder, "host"))
    require(host, "no host samples")
    overlap = sum(int(r["otherRuns"]) > 0 for r in host)
    result = dict(profile=profile, seconds=seconds, total=total, uncomputed=total-end["committed"],
                  end=end, peakOutstanding=peak, otherRunSamples=overlap, stages=targets, maxSampleLagRows=max_lag,
                  minAvailableMiB=min(int(r["availableMiB"]) for r in host),
                  cpuP99=p99([float(r["cpuPct"]) for r in host]))
    if profile == "MIXED":
        a = targets["A"]
        result["slowImpactPct"] = round(100 * (a["slow"]["confirmed"] / a["normal"]["confirmed"] - 1), 2)
    result["hourInput"] = (profile == "MIXED" and seconds == 3600 and not overlap
                           and 3599000000 <= end["lastSendUs"] <= 3600000000
                           and int(curve[seconds]["accepted"]) == total)
    result["sustainedDelivery"] = result["hourInput"] and all(
        int(curve[seconds]["confirmed" + name]) == total for name in "AB")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    print(json.dumps(report(parser.parse_args().folder), indent=2))
