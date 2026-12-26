"""独占 Kafka、控制库和双回执进程的换版联验。所有控制操作经 Nginx。"""
from concurrent.futures import ThreadPoolExecutor
import json
import hashlib
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path
import time
from urllib.parse import urlsplit
import uuid

from confluent_kafka import Producer
import pymysql

from fixture import HOST, PLATFORM, UnexpectedStatus, check, port, properties, request, secret, stop, write
from point_workbench import browser, setup


def receivers(env, bindings=(("A", "7", 2), ("B", "1", 0))):
    source = PLATFORM / "build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java"
    subprocess.run(["javac", "-encoding", "UTF-8", "-d", env.root, source], check=True)
    targets, credentials = [], {}
    for name, revision, lost in bindings:
        folder = env.root / name
        folder.mkdir()
        number, token = port(), secret()
        config = properties(env.root / (name + ".properties"), {
            "store": folder.as_posix(), "target-id": name, "token": token, "port": number, "lose-on-delivery": lost})
        env.start(name, env.java + ["-cp", env.root, "io.gewu.platform.verification.ReceiptTargetProcess", config], number)
        targets.append(f"{name}/{revision}/http://{HOST}:{number}")
        credentials[f"point.target.{name}.{revision}.token"] = token
    return ("gewu.run-start.point-transfer-wait-millis=30000\ngewu.run-start.point-targets="
            + ",".join(targets) + "\n"), credentials


def replay_frame(env, entries, *source):
    """在独立 JVM 恢复提交前缀。传入 broker 和主题时按帧内来源身份重读原文。"""
    report = PLATFORM / "control-service/target/surefire-reports/TEST-io.gewu.platform.control.application.PointRuleTest.xml"
    cp = ET.parse(report).find(".//property[@name='surefire.test.class.path']").attrib["value"]
    args = write(env.root / "replay.args", '-cp "' + cp.replace(chr(92), "/") + ';' + env.root.as_posix() + '"')
    subprocess.run(["javac", "-encoding", "UTF-8", "@" + str(args), "-d", env.root,
                    Path(__file__).with_name("PointReplay.java")], check=True)
    exported = write(env.root / "original.jsonl", "\n".join(entries))
    result = subprocess.check_output(env.java + ["@" + str(args), "io.gewu.platform.control.application.PointReplay",
                                                exported, *source], timeout=60)
    return json.loads(result.splitlines()[-1])


def receiver_proof(root, output, evidence):
    """逐笔核对目标实效和 PUT 尝试，丢回执后必须只查询原效果。"""
    proof = {}
    for name in ("A", "B"):
        folder = root / name
        rows = []
        for line in (folder / "put-requests.log").read_text().splitlines():
            effect, attempt = line.split()
            payload = (folder / (effect + ".effect")).read_bytes()
            rows.append(dict(effectId=effect, attemptId=attempt, payload=json.loads(payload),
                             payloadDigest="sha256:" + hashlib.sha256(payload).hexdigest()))
        check([row["effectId"] for row in rows] == evidence[name]["effects"], "unmatched delivery")
        proof[name] = dict(writes=rows)
        if name == "A":
            lookups = (folder / "lookup-requests.log").read_text().splitlines()
            blocked = (folder / "blocked.log").read_text().splitlines()
            check(set(lookups) == {rows[1]["effectId"]} and len(lookups) == len(blocked) + 1, "unexpected lookup")
            proof[name].update(queryEffectId=lookups[0], queries=len(lookups), blocked=len(blocked))
    write(output / "receivers.json", json.dumps(proof, ensure_ascii=False, indent=2))


def verify_transfer(env, output):
    resources = {}
    _, data = setup(env, lifecycle=resources, planning_budget_millis=env.tools.planning_budget_millis)
    graph = browser(data, output, "create")["graph"]
    space = data["snapshot"]["ref"]["spaceId"]
    base = "/api/control/spaces/" + space
    headers = {"Authorization": "Bearer " + data["token"], "Content-Type": "application/json"}
    producer = Producer({"bootstrap.servers": resources["endpoint"]})
    samples = (PLATFORM / "build-verification/src/test/resources/group-temperature/v1/readings.jsonl").read_bytes().splitlines()
    settings = resources["database"]
    url = urlsplit(settings["jdbc.url"].removeprefix("jdbc:"))
    evidence = {}
    run = None

    def control(sql, params=()):
        with pymysql.connect(host=url.hostname, port=url.port, database=url.path[1:],
                             user=settings["jdbc.username"], password=settings["jdbc.password"]) as db:
            with db.cursor() as cursor:
                cursor.execute(sql, params)
                return [json.loads(row[0]) for row in cursor.fetchall()]

    def api(path, body=None, auth=headers):
        return json.loads(request(data["number"], base + path, "POST" if body else "GET",
                                  json.dumps(body).encode() if body else None, auth))

    def refused_command(intent):
        # 准备过程可能超过客户端的 15 秒等待。只提交一次，超时后按原运行和请求身份查证。
        path = "/runs/" + intent["operationId"] + "/commands"
        try:
            receipt = api(path, intent)
        except TimeoutError:
            print(intent["action"], "awaiting original request", flush=True)
            deadline = time.monotonic() + 60
            while True:
                try:
                    receipt = api(path + "/" + intent["requestId"])
                    break
                except UnexpectedStatus as pending:
                    if pending.actual != 202 or time.monotonic() >= deadline:
                        raise
                    check(json.loads(pending.data)["requestId"] == intent["requestId"], "wrong pending request")
                    time.sleep(.5)
        check(all(receipt.get(k) == v for k, v in intent.items()) and receipt["phase"] == "REJECTED",
              "wrong command receipt")
        return receipt

    def perform(name, operation=None, **params):
        print("stage", name, flush=True)
        return browser(data, output, "transfer-" + name, graph=graph, run=run, operation=operation, **params)["after"]

    def wait(name, position, version, ready=lambda item: True):
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            row, = api("/runs")["items"]
            check(row["instance"] == "RUNNING" and row["version"] == version, (name, row["reason"], row["version"]))
            if row["transfer"]["nextPosition"] == str(position) and ready(row):
                evidence[name] = row
                return row
            time.sleep(.4)
        raise AssertionError((name, row["transfer"], row["deliveries"]))

    def send(index, offset):
        positions = []
        producer.produce(resources["topic"], samples[index], partition=0,
                         on_delivery=lambda err, msg: positions.append(msg.offset() if not err else -1))
        check(producer.flush(10) == 0 and positions == [offset], "Kafka offset mismatch")

    def effects(target, expected):
        folder = env.root / target
        actual = (folder / "applied.log").read_text().splitlines()
        puts = (folder / "put-requests.log").read_text().splitlines()
        values = [json.loads((folder / (key + ".effect")).read_bytes())["meanC"] for key in actual]
        check([line.split()[0] for line in puts] == actual and values == expected, (target, puts, values))
        return dict(puts=puts, effects=actual, values=values)

    def blocked_activation(name, candidate, concurrent=False):
        # 只锁本轮的候选发布持有者，当前运行和停止使用各自独立持有者。
        started = time.monotonic()
        with ThreadPoolExecutor(1) as pool, resources["asset"]() as db, db.cursor() as cursor:
            db.begin()
            cursor.execute("SELECT released FROM asset_snapshot_reference WHERE space_id=%s AND group_id=%s "
                           "AND owner_id=%s FOR UPDATE", (space, "G1", candidate))
            check(cursor.fetchone() == (0,), "missing candidate")
            try:
                reason = "CONTROL_REVISION_CONFLICT" if concurrent else "POINT_TRANSFER_TIMEOUT"
                late = pool.submit(perform, name, "ACTIVATE", expected=reason)
                while True:
                    pending = control("SELECT intent_body FROM point_rule_command WHERE result_body IS NULL")
                    if pending and pending[0]["intent"]["action"] == "ACTIVATE":
                        break
                    check(not late.done() and time.monotonic() - started < 48, "no pending activation")
                    time.sleep(.15)
                intent = pending[0]["intent"]
                query = f"/runs/{run}/commands/" + intent["requestId"]
                reply = json.loads(request(data["number"], base + query, headers=headers, expected=202))
                check(reply["phase"] == "PENDING" and reply["requestId"] == intent["requestId"], "pending lookup")
                if concurrent:
                    stopped = perform("stop", "STOP", monitor=True)
                    check(stopped["instance"] == "STOPPED", "stop lost")
                else:
                    time.sleep(30.5)
            finally:
                db.rollback()
            after = late.result()
            check(after["instance"] == ("STOPPED" if concurrent else "RUNNING"), "late activation")
            evidence[name] = dict(pending=intent, elapsed=round(time.monotonic()-started, 2),
                                  final=api(query), instance=after["instance"], epoch=after["ownerEpoch"])
            return after

    initial = perform("initial")
    run = initial["operationId"]
    check(initial["run"]["version"] == "V3", "wrong initial version")
    send(0, 0)
    send(1, 1)
    wait("first", 2, "V3", lambda row: row["delivery"] == "ACKNOWLEDGED")
    candidate = perform("denied-release", "PUBLISH", version="V4-denied")
    auth = {"X-Gewu-Service-Authorization": "Bearer " + resources["control"]}
    path = f"/internal/package-runs/spaces/{space}/references/" + candidate["published"]["id"] + "-0/close"
    check(json.loads(request(resources["pkg"], path, "POST", b"", auth))["state"] == "RELEASED", "revoke failed")
    perform("denied", "ACTIVATE", expected="RUN_PACKAGE_REFERENCE_INACTIVE")
    send(2, 2)
    before = wait("old", 3, "V3", lambda row: row["delivery"] == "UNKNOWN")
    check(before["ownerEpoch"] == "1", "denied candidate acquired a permit")
    v4 = perform("candidate", "PUBLISH", version="V4")
    check(v4["ACTIVATE"]["affected"] == [], v4["ACTIVATE"])
    timeout = blocked_activation("timeout", v4["published"]["id"])
    check(timeout["ownerEpoch"] == "1", "timeout granted write access")
    active = perform("switch", "ACTIVATE", lose=True)
    check(active["ownerEpoch"] == "2" and active["operationId"] == run, "wrong owner")
    check(active["transfer"]["segments"][0]["deliveries"] == before["deliveries"], "lost obligation")
    perform("previous", monitor=True)
    # 绕开界面直接提交同修订回退，验证锁内也会拦截原目标的未知回执。
    rollback = dict(action="ROLLBACK", requestId=str(uuid.uuid4()), operationId=run, runScope=run,
                    ownerEpoch=active["ownerEpoch"], controlRevision=active["controlRevision"], version="V4")
    refusal = refused_command(rollback)
    check(refusal["reason"] == "PREVIOUS_TARGET_UNSETTLED", "rollback bypassed unresolved receipt")
    evidence["blockedRollback"] = refusal
    send(3, 3)
    wait("both", 4, "V4", lambda row: any(d["state"] == "ACKNOWLEDGED" and d["targetId"] == "B"
                                        for d in row["deliveries"]))
    write(env.root / "A/lookup-resumed", "ready")
    wait("settled", 4, "V4", lambda row: row["delivery"] == "ACKNOWLEDGED")
    # 直接导出分区日志的原字节。重放原候选，不能把重新生产的另一个 Kafka 偏移当成原记录。
    entries = control("SELECT JSON_QUOTE(entry_body) FROM point_partition_entry WHERE operation_id=%s ORDER BY entry_no",
                      (active["run"]["id"],))
    evidence["replay"] = replay_frame(env, entries)
    check(evidence["replay"]["requested"]["frameDigest"]["value"] ==
          evidence["settled"]["frames"][0]["frameDigest"], "wrong original frame")
    perform("pause", "PAUSE", monitor=True)
    perform("resume", "RESUME", monitor=True)
    restored = wait("recovered", 4, "V4", lambda row: row["delivery"] == "ACKNOWLEDGED")
    check(restored["frames"] == evidence["settled"]["frames"], "replayed frame changed")
    evidence["A"] = effects("A", [25, 30, 35])
    evidence["B"] = effects("B", [35])
    perform("back", "ROLLBACK", monitor=True)
    perform("again", "ACTIVATE")
    send(6, 4)
    silent = wait("silent", 5, "V4")
    progress, = silent["transfer"]["partitions"]
    check(progress["stateOnly"] and progress["lastPosition"] == "4" and progress["nextPosition"] == "5",
          "state-only head not projected")
    check(silent["transfer"]["commitSeq"] == "1" and not silent["deliveries"], "state-only frame missing")
    back = perform("reverse", "ROLLBACK")
    check(back["transfer"]["nextPosition"] == "5", "rollback rewound state")
    inherited = wait("inherited", 5, "V3")
    check(inherited["members"] == silent["members"], "state lost")
    evidence["operation"] = run
    write(output / "results.json", json.dumps(evidence, ensure_ascii=False, indent=2))

    # 在暂停期间更新 P101，冻结真正指向 D3 的 R2。重新加载工作台准入材料，保留 R1 的原批准。
    perform("paused-binding", "PAUSE", monitor=True)
    access = headers | {"Authorization": "Bearer " + resources["assets"]}
    api("/assets/bindings", dict(id="P101", expectedRevision="2", businessPointId="bp101de",
        stream=data["snapshot"]["stream"]["ref"], acquisitionPointId="cp3de", deviceId="D3",
        fieldPath="properties.de"), access)
    group, = api("/assets", auth=access)["groups"]
    api("/assets/snapshots", dict(id="G1", expectedRevision=group["revision"],
                                  templatePointId="pump.driveTemperature", revision="2"), access)
    group, = api("/assets", auth=access)["groups"]
    ref, = [item for item in group["snapshots"] if item["revision"] == "2"]
    profile = json.loads(resources["profile"].read_bytes())
    for item in list(profile["bindings"]):
        config = json.loads(item["configJson"])
        if "snapshot" in config:
            config["snapshot"] = ref
            profile["bindings"].append(item | dict(configJson=json.dumps(config)))
    workbench = resources["workbench"]
    stop(workbench)
    write(resources["profile"], json.dumps(profile))
    env.start("workbench-service", workbench.args, resources["wb"], cwd=env.root / "workbench-service")
    resources["registry"].registered("workbench-service", resources["wb"])
    perform("resume-binding", "RESUME", monitor=True)
    changed = perform("incompatible", "PUBLISH", version="V5", changed=True)
    check(len(changed["ACTIVATE"]["affected"]) >= 2, "missing dependency report")
    intent = dict(action="ACTIVATE", requestId=str(uuid.uuid4()), operationId=run, runScope=run,
                  ownerEpoch=changed["ownerEpoch"], controlRevision=changed["controlRevision"], version="V3")
    refused = refused_command(intent)
    check(refused["reason"] == "POINT_STATE_INCOMPATIBLE", "unsafe inheritance")
    evidence["incompatible"] = dict(report=changed["ACTIVATE"], refusal=refused)
    wait("unchanged", 5, "V3")
    perform("finish-old", "STOP", monitor=True)
    # R2 下 D1 不再匹配。新实例只读到 D2，整个并发测试不产生额外均温。
    started = perform("new-run", "START")
    run = started["operationId"]
    check(started["run"]["version"] == "V5", "R2 start")
    candidate = perform("concurrent-release", "PUBLISH", version="V4")
    stopped = blocked_activation("race", candidate["published"]["id"], concurrent=True)
    check(stopped["ownerEpoch"] == "1" and stopped["run"]["version"] == "V5", "late grant")
    check(evidence["A"] == effects("A", [25, 30, 35]) and evidence["B"] == effects("B", [35]), "extra effects")
    commands = control("SELECT result_body FROM point_rule_command WHERE space_id=%s", (space,))
    check(all(commands) and len({item["intent"]["requestId"] for item in commands}) == len(commands),
          "unresolved or duplicate ticket")
    receiver_proof(env.root, output, evidence)
    evidence["commands"] = commands
    write(output / "results.json", json.dumps(evidence, ensure_ascii=False, indent=2))
