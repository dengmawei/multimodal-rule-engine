"""独占空间的正式发布与命令对照。仅从本轮 Kafka 写入，在包服务撤回本运行的一项授权。"""
import base64
import json
import pymysql
from urllib.parse import urlsplit
import time
import uuid
from confluent_kafka import Producer

from fixture import PLATFORM, check, request, write
from point_workbench import browser, setup


def verify_lifecycle(env, output):
    resources = {}
    _, data = setup(env, lifecycle=resources, planning_budget_millis=env.tools.planning_budget_millis)
    graph = browser(data, output, "create")["graph"]
    space = data["snapshot"]["ref"]["spaceId"]
    base = f"/api/control/spaces/{space}"
    headers = {"Authorization": "Bearer " + data["token"]}
    producer = Producer({"bootstrap.servers": resources["endpoint"]})
    samples = (PLATFORM / "build-verification/src/test/resources/group-temperature/v1/readings.jsonl").read_bytes()
    samples = samples.splitlines()[:4]

    def send(index):
        positions = []
        producer.produce(resources["topic"], samples[index], partition=0,
                         on_delivery=lambda err, msg: positions.append(msg.offset() if not err else -1))
        check(producer.flush(10) == 0 and positions == [index], "source position mismatch")

    def read(path):
        return json.loads(request(data["number"], base + path, headers=headers))

    def wait_for(state, expected):
        deadline = time.monotonic() + 75
        while time.monotonic() < deadline:
            row, = read("/runs")["items"]
            frames = row["frames"]
            seq = int(frames[0]["commitSeq"]) if frames else 0
            check(seq <= expected, "unexpected progress")
            if row["instance"] == state and seq == expected:
                return row
            if row["instance"] != state and state == "RUNNING":
                raise AssertionError((row["instance"], row["reason"]))
            time.sleep(.5)
        raise AssertionError((state, expected, row["instance"], row["reason"], seq))

    request(data["number"], base + "/point-rules/" + graph,
            headers={"Authorization": "Bearer " + resources["reader"]}, expected=403)
    publish = browser(data, output, "publish", graph=graph)
    run = publish["run"]
    release = publish["release"]
    evidence = {"graph": graph, "release": release, "operation": run, "readOnlyDenied": True}
    # 只读身份携带真实运行身份和当前修订也不能激活。请求前尚无采样，启动只进入等待。
    waiting = wait_for("RUNNING", 0)
    check(not waiting["deliveries"] and not waiting["frames"], "output before first sample")
    check(waiting["calculation"] == "WAITING" and waiting["cause"] == "MISSING"
          and {m["assetId"]: m["state"] for m in waiting["members"]} == {"P101": "MISSING", "P102": "MISSING"},
          "bound members must wait for first readings")
    identity = ("operationId", "runScope", "version", "controlRevision", "ownerEpoch")
    intent = {key: waiting[key] for key in identity}
    intent.update(action="ACTIVATE", requestId=str(uuid.uuid4()))
    denied = request(data["number"], base + "/runs/" + run + "/commands", "POST",
                     json.dumps(intent).encode(), {"Authorization": "Bearer " + resources["reader"],
                                                    "Content-Type": "application/json"}, expected=403)
    unchanged = wait_for("RUNNING", 0)
    check(all(unchanged[key] == waiting[key] for key in identity), "activation changed the run")
    evidence.update(waiting=waiting, deniedActivation=dict(intent=intent, status=403, code=json.loads(denied)["code"]))
    send(0)
    send(1)
    evidence["started"] = wait_for("RUNNING", 2)
    check(len(evidence["started"]["deliveries"]) == 1, "missing committed output")
    browser(data, output, "pause", graph=graph, run=run)
    before = wait_for("PAUSED", 2)
    send(2)
    time.sleep(4)
    paused = wait_for("PAUSED", 2)
    check(before["frames"] == paused["frames"] and before["sources"] == paused["sources"], "paused progress")
    evidence["paused"] = paused
    browser(data, output, "resume", graph=graph, run=run)
    evidence["resumed"] = wait_for("RUNNING", 3)
    check(evidence["resumed"]["ownerEpoch"] == "2" and
          evidence["resumed"]["deliveries"] == evidence["started"]["deliveries"],
          "new grant or oldest delivery missing")

    auth = {"X-Gewu-Service-Authorization": "Bearer " + resources["control"]}
    path = f"/internal/package-runs/spaces/{space}/references/"
    revoked = json.loads(request(resources["pkg"], path + run + "-0/close", "POST", b"", auth))
    check(revoked["state"] == "RELEASED", "run protection not revoked")
    send(3)
    evidence["revoked"] = wait_for("PAUSED", 3)
    check("RUN_PACKAGE_REFERENCE_INACTIVE" in evidence["revoked"]["reason"], "expected an explicit denial")
    check(evidence["revoked"]["frames"] == evidence["resumed"]["frames"], "revoked progress")
    browser(data, output, "stop", graph=graph, run=run)
    evidence["stopped"] = wait_for("STOPPED", 3)
    check(evidence["stopped"]["actions"] == [], "stopped actions")
    for _ in range(30):
        with resources["asset"]() as connection, connection.cursor() as cursor:
            cursor.execute("SELECT owner_id, released FROM asset_snapshot_reference WHERE space_id=%s", (space,))
            holders = dict(cursor.fetchall())
        if holders == {release: 0, run: 1}:
            break
        time.sleep(.5)
    check(holders == {release: 0, run: 1}, "wrong snapshot release")
    evidence["snapshotReleased"] = holders
    for holder, expected in [(release, "ACTIVE"), (run, "RELEASED")]:
        states = [json.loads(request(resources["pkg"], path + holder + "-" + str(index), headers=auth))["state"]
                  for index in range(4)]
        check(states == [expected] * 4, "wrong package release")
        evidence[expected] = states
    # 监控每个目标只展示最早的未结责任。独立重读本轮控制库逐帧核对两次输出及命令次数。
    settings = resources["database"]
    url = urlsplit(settings["jdbc.url"].removeprefix("jdbc:"))
    with pymysql.connect(host=url.hostname, port=url.port, database=url.path[1:],
                         user=settings["jdbc.username"], password=settings["jdbc.password"]) as connection:
        with connection.cursor() as cursor:
            cursor.execute("SELECT entry_body FROM point_partition_entry WHERE operation_id=%s ORDER BY entry_no", (run,))
            entries = [json.loads(row[0]) for row in cursor.fetchall()]
            cursor.execute("SELECT result_body FROM point_rule_command WHERE space_id=%s", (space,))
            receipts = [json.loads(row[0]) for row in cursor.fetchall()]
    check(len(entries) == 5, "unexpected partition entries")
    frames = [entry["candidate"] for entry in entries if entry.get("candidate")]
    check([item["frame"]["commitSeq"] for item in frames] == [1, 2, 3], "sequence mismatch")
    check([item["frame"]["writer"]["ownerEpoch"] for item in frames] == [1, 1, 2], "owner mismatch")
    values = [json.loads(base64.b64decode(out["payload"]))["meanC"] for item in frames
              for out in item["update"]["outputs"]]
    check(values == [25, 30], "unexpected mean")
    actions = sorted(item["intent"]["action"] for item in receipts if item["phase"] == "CONFIRMED")
    check(all(item["intent"]["requestId"] != intent["requestId"] for item in receipts),
          "unauthorized activation recorded")
    check(actions == ["PAUSE", "PUBLISH", "RESUME", "START", "STOP"], "command count mismatch")
    evidence.update(committedMeans=values, commands=actions, kafkaOffsets=[0, 1, 2, 3])
    write(output / "progress.json", json.dumps(evidence, ensure_ascii=False, indent=2))
