"""离线复核候选归档。由同一运行的图、事件、提交及实效交叉查证，禁止混用各轮身份。"""
import json
from datetime import datetime
from pathlib import Path
import sys

from fixture import check
from point_accounts import verify_archive


def home_link(proof, page):
    waiting, recovered = proof["observations"][-2:]
    target = page["target"]
    observed = datetime.fromisoformat(target["observedAt"])
    check(datetime.fromisoformat(waiting["observedAt"]) <= observed <= datetime.fromisoformat(recovered["observedAt"]),
          "home observation outside waiting interval")
    check(waiting["cause"] == "MISSING" and waiting["calculation"] == "WAITING"
          and recovered["calculation"] == "NORMAL", "missing recovery transition")
    for name, field in (("graph", "graphId"), ("operation", "operationId"), ("scope", "runScope"),
                        ("group", "groupId"), ("version", "version")):
        check(waiting[field] == target[name] == recovered[field], "changed " + name)
    check(target["space"] == proof["snapshot"]["ref"]["spaceId"] and target["view"] == "run"
          and target["node"] == waiting["nodeId"] and target["event"] == waiting["eventId"]
          and page["recovered"] == recovered["eventId"] != waiting["eventId"]
          and page["logoutBack"] is True, "home link mismatch")


def transfer_commands(folder, switch):
    # 浏览器提交 20 条。页面已拦截的不兼容接续另经控制接口提交，必须有明确拒绝。
    commands = {row["intent"]["requestId"]: row for row in switch["commands"]}
    check(len(commands) == len(switch["commands"]) == 21, "duplicate or missing commands")
    refusal = switch["incompatible"]["refusal"]
    check(refusal["reason"] == "POINT_STATE_INCOMPATIBLE", "unsafe inheritance")
    receipts = [refusal]
    for path in folder.glob("transfer-*.json"):
        for item in json.loads(path.read_bytes())["commands"]:
            check(item["writes"] == 1 and item["replay"] == "identical", "unexpected resubmission")
            receipts.append(item["receipt"])
    for receipt in receipts:
        command = commands.pop(receipt["requestId"])
        expected = command["intent"] | command
        check(receipt["action"] == expected["action"] and receipt["phase"] == expected["phase"]
              and all(expected[key] == value for key, value in receipt.items()), "receipt mismatch")
    check(not commands, "missing terminal receipt")


def review(root):
    def read(path):
        return json.loads((root / path).read_bytes())

    branches = [verify_archive(root / name) for name in ("normal", "replay", "beforeExpiry", "expiryRefill")]
    for key in ("sourceInstance", "topic", "operation", "graph"):
        check(len({proof[key] for proof in branches}) == len(branches), "shared " + key)
    check(read("normal/register.json")["cancelAndMismatchWrites"] == [], "unexpected binding write")
    home_link(branches[-1], read("expiryRefill/monitor-home.json"))

    commit = read("partition-progress.json")
    check(commit["abortedOffsets"] == [6] and commit["committedOffsets"] == [2, 4, 10, 12]
          and commit["beforeCommit"]["beforeTransfer"] == "UNKNOWN"
          and commit["beforeCommit"]["afterTransfer"] == "NOT_COMMITTED"
          and commit["afterCommit"]["lookup"]["outcome"] == "COMMITTED"
          and commit["lostReply"]["initial"] == "UNKNOWN"
          and commit["lostReply"]["recovered"]["outcome"] == "COMMITTED", "commit mismatch")
    takeover = commit["takeover"]
    check(takeover["inherited"]["nextPosition"] == 22 and takeover["oldEpoch"] == 1
          and takeover["newEpoch"] == 2 and takeover["rejections"] == ["PARTITION_FENCED"] * 4,
          "incomplete fencing")
    delivery = commit["httpDelivery"]
    check(delivery["blocked"] == delivery["restartedQuery"] == "UNKNOWN"
          and delivery["recovered"] == "ACKNOWLEDGED"
          and delivery["queries"] == [delivery["effectId"]["value"]] * 3
          and delivery["applied"] == [put.split()[0] for put in delivery["puts"]]
          and delivery["applied"][1] == delivery["effectId"]["value"]
          and [json.loads(body)["meanC"] for body in delivery["appliedBodies"]] == [25, 30, 35],
          "lost receipt mismatch")
    recovery = read("point-recovery.json")
    check(recovery["replayed"] == [2, 3] and recovery["orderedEffects"] == recovery["applied"]
          and recovery["applied"].count(recovery["effectId"]) == 1
          and json.loads(recovery["payload"])["meanC"] == 35, "recovery mismatch")
    gap = recovery["damagedLog"]
    check(gap["redisUnchanged"] and gap["pause"]["reason"] == "PARTITION_REPLAY_GAP"
          and gap["pause"]["fromSeq"] == gap["pause"]["toSeq"] == 2, "unsafe gap recovery")

    switch = read("transfer/results.json")
    transfer_commands(root / "transfer", switch)
    for target, values in (("A", [25, 30, 35]), ("B", [35])):
        actual = switch[target]
        writes = read("transfer/receivers.json")[target]["writes"]
        check(actual["values"] == values and len(set(actual["effects"])) == len(values)
              and [row["payload"]["meanC"] for row in writes] == values
              and [row["effectId"] + " " + row["attemptId"] for row in writes] == actual["puts"]
              and actual["effects"] == [put.split()[0] for put in actual["puts"]], "wrong target " + target)
    check(switch["both"]["version"] == "V4" and switch["both"]["sources"][0]["offset"] == "3"
          and switch["replay"]["outcome"] == "COMMITTED"
          and switch["replay"]["requested"]["frameDigest"]["value"] == switch["both"]["transfer"]["frameDigest"],
          "wrong transfer frame")

    upgrade = read("upgrade.json")
    check(upgrade["reference"] == ["ref", "graph", "material", "ACTIVE", "GRAPH"], "lost reference")
    for service in ("package", "workbench", "control", "asset"):
        check(upgrade[service]["restore"] and upgrade[service]["reapply"], "missing restore: " + service)
    rounds = read("rounds.json")
    first, second = rounds["rounds"]
    check(rounds["status"] == "PASS" and first["kafka"]["cluster"] != second["kafka"]["cluster"],
          "incomplete environment rebuild")
    for item in rounds["rounds"]:
        cleanup = item["cleanup"]
        check(item["stage"] == "PASS" and cleanup["processesExited"] == cleanup["processesStarted"] > 0
              and cleanup["privateDirectoryRemoved"], "incomplete cleanup")
    artifacts = read("artifacts.json")
    for name in ("package-service", "workbench-service", "control-service", "worker-service"):
        check(rounds["tools"]["sha256"][name] == artifacts[f"{name}/target/{name}-0.1.0-SNAPSHOT.jar"],
              "different build: " + name)
    for proof in branches:
        print(proof["branch"], proof["operation"], [json.loads(row["payload"])["meanC"] for row in proof["receiver"]])


if __name__ == "__main__":
    review(Path(sys.argv[1]))
