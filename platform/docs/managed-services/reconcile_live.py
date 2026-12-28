"""复算脱敏联验摘录。保留失败轮，不以结清、诊断或命中计数替代运行中页面取证。"""
import json
from pathlib import Path


def eligible(row, probe):
    channel = row["channel"]
    target = row["environment"]["mode"] == "target"
    sent, read, received = (probe[k] for k in ("sent", "observedAtMillis", "received"))
    if target:
        hold = channel["hold"]
        if not hold["start"] <= sent <= received <= hold["end"]:
            return False
    return (
        channel["sent"] <= channel["started"] <= sent <= read <= received
        < min(channel["sent"] + 15000, channel["observed"], channel["received"])
        and probe["startMillis"] == channel["started"]
        and probe["run"] == row["plan"]["operationId"]
        and probe["node"] == ("out0" if target else "stats")
        and probe["status"] == 200 and probe.get("displayed") is True
        and ("DELIVERY_LAG" if target else "COMPUTE_LAG") in probe["signals"]
        and probe["lag"]["items"] > 0 and probe["lag"]["oldestMillis"] > 0
        and any((p["stage"], p["partition"], p["epoch"]) ==
                (probe["stage"], probe["partition"], probe["owner"]) for p in row["origins"])
    )


def check(row):
    browser = row["browser"]
    qualified = [p["index"] for p in row["positive"] if eligible(row, p)]
    target = row["environment"]["mode"] == "target"
    verified = row["verified"]
    assert verified["values"] == ([0.7, 0.8] if target else [25, 30, 35])
    assert verified["httpPuts"] == len(verified["values"]) and verified["originalGets"] == 1
    assert verified["subscribed"] == (2 if target else None)
    assert len(row["confirmed"]) == (2 if target else 1)
    assert all(p["receipt"] == "CONFIRMED" and p["sendCount"] == 1 for p in row["confirmed"])
    assert [(r["command"], r["status"], r["upstream"]) for r in row["writes"]] == [
        ("prepare", 200, 200), ("channel", 200, 200), ("revoke", 200, 200), ("channel", 409, 409)]
    assert [p["status"] for p in browser["originalReads"]] == [200, 200, 403, 200]
    assert len({(p["event"], p["at"]) for p in browser["originalReads"]}) == 1
    assert browser["runReturn"] and browser["nodeReturn"] and browser["expiryMillis"] >= 15000
    assert len({p["actor"] for p in row["permissions"]}) == 1
    assert [(p["runView"], p["runStart"], p["sampleRead"]) for p in row["permissions"]] == [
        (200, 200, 200), (200, 200, 403), (200, 200, 200)]
    limited = browser["sampleRevocation"]
    assert limited["reason"] == "REVOKED" and limited["sameWindow"] and not limited["hasSample"]
    assert limited["runVisible"] and browser["freshCaptureBeforeManagedRevoke"]
    changes = [(p["reason"], p["hasSample"]) for p in row["captureChanges"]]
    assert changes[:2] == [("ACTIVE", True), ("ACTIVE", False)]
    # 首窗的 UI 定时停止和服务端过期检查可能先后到达。第三窗必须另证在期限内已清空。
    assert changes[2] in (("STOPPED", False), ("EXPIRED", False))
    assert changes[3:-1] == [("ACTIVE", True), ("REVOKED", False), ("ACTIVE", True)]
    assert changes[-1] in (("CHANGED", False), ("EXPIRED", False))
    targets = [t for p in row["settled"] for t in p["targets"]]
    assert len(targets) == len(row["confirmed"])
    assert all(p["unresolved"] is None and p["queue"] is None for p in row["settled"])
    for t in targets:
        assert t["backlog"]["items"] == t["inFlight"] == t["unknown"] == 0
        assert t["confirmed"] == len(verified["values"])
    if row["exit"] == 1:
        assert row["firstFailure"] and not qualified and browser["gaps"]
        return
    assert row["diagnosis"]["qualified"] == qualified
    assert row["exit"] == (0 if qualified else 2)
    assert bool(browser["gaps"]) == (not qualified)
    window = browser["managedWindow"]
    assert browser["managedCleared"] and browser["finished"]
    assert window["beforeClick"] <= window["started"] <= window["sent"] <= window["received"] <= window["cleared"]
    assert window["cleared"] - window["beforeClick"] < 15000 and window["result"] == "INTERRUPTED"
    assert row["interruption"]["original"] == "START" and row["after"]["cause"] == "MANAGED_INTERRUPTED"
    if "equivalence" in row:
        eq = row["equivalence"]
        assert eq["coldProcessesByPhase"] == ([9, 15] if target else [9, 12])
        assert len(eq["matched"]) == eq["authorityChecks"] == (16 if target else 14)
        assert not eq["startsAfterPost"] and all(p["cold"] == "ISOLATED" and p["post"] == "REUSED"
                                                 for p in eq["matched"])
        assert all(p["discovery"] == p["postDiscovery"] and p["content"] == p["postContent"]
                   for p in eq["matched"])
        assert set(eq["planFingerprints"]) == {row["plan"]["planFingerprint"]}


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("请启用 Python 断言")
    data = json.loads(Path(__file__).with_name("samples").joinpath("stage-live.json").read_bytes())
    runs = data["runs"]
    for row in runs:
        check(row)
        print(row["name"], row["environment"]["head"][:8], row["exit"], row["browser"]["gaps"])
    a, b = [r["environment"] for r in runs[-2:]]
    assert (a["mode"], b["mode"]) == ("target", "compute")
    assert all(a[key] == b[key] for key in ("head", "jars", "index", "nginx", "exercise"))
    assert all(r["exit"] == 0 for r in runs[-2:])
