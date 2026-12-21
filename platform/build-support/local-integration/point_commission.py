"""从空白工作台启动正式规则。每个分支只使用本轮 Kafka、MySQL 和独立目标 A。"""
import json
import time
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urlencode
from confluent_kafka import Producer

from fixture import PLATFORM, check, request, write
from messaging import topic_instance
from point_accounts import journal, reconcile
from point_transfer import replay_frame
from point_workbench import browser, setup

SAMPLES = PLATFORM / "build-verification/src/test/resources/group-temperature/v1"


def replay(env, resources, run, row, record):
    # 固定本轮的原许可和已确认前缀。独立进程读取同一 Kafka 位置并提交给恢复后的协调器。
    entries = journal(resources, run)
    result = replay_frame(env, map(json.dumps, entries), resources["endpoint"], resources["topic"])
    check(result["outcome"] == "COMMITTED" and result["requested"]["frameDigest"]["value"] == row["frames"][0]["frameDigest"]
          and entries == journal(resources, run), "reread changed the journal")
    return dict(input=record.copy(), original=row["eventId"], response=result)


def verify_commission(env, output):
    resources = {}
    branch = output.name
    scenarios = json.loads((SAMPLES / "scenarios.json").read_bytes())
    arrivals, = [item["arrivals"] for item in scenarios["branches"] if item["name"] == branch]
    samples = dict(zip(scenarios["positionByLine"], (SAMPLES / "readings.jsonl").read_bytes().splitlines(), strict=True))
    records = []
    proof = dict(branch=branch, records=records, observations=[])

    def send(alias):
        offset = len(records)
        positions = []
        producer = Producer({"bootstrap.servers": resources["endpoint"]})
        producer.produce(resources["topic"], samples[alias], partition=0, on_delivery=lambda error, message:
                         positions.append(None if error else (message.topic(), message.partition(), message.offset())))
        check(producer.flush(15) == 0 and positions == [(resources["topic"], 0, offset)], "unexpected source position")
        records.append(dict(alias=alias, partition=0, offset=offset, raw=samples[alias].decode()))
        print("Kafka", alias, offset, flush=True)

    def register(number, space, token, cluster):
        source = f"kafka.{cluster}.{topic_instance(env, resources['topic'])}"
        proof.update(sourceInstance=source, topic=resources["topic"])
        send(100)
        send(101)
        browser(dict(number=number, space=space, token=token), output, "register", source=source,
                samples=[r["raw"] for r in records], review=branch == "normal")

        def read(path):
            return json.loads(request(number, f"/api/control/spaces/{space}/assets" + path,
                                      headers={"Authorization": "Bearer " + token}))

        group, = read("")["groups"]
        ref, = group["snapshots"]
        query = urlencode({k: ref[k] for k in ("revision", "contentDigest")})
        snapshot = read("/groups/G1/snapshot?" + query)
        check(snapshot["members"] == ["P101", "P102"] and snapshot["stream"]["ref"]["sourceInstanceId"] == source,
              "wrong snapshot")
        for i in (1, 2):
            check(snapshot["bindings"][f"P10{i}"] == dict(businessPointId=f"bp10{i}de", acquisitionPointId=f"cp{i}de",
                  deviceId=f"D{i}", fieldPath="properties.de", bindingRevision="1"), "wrong binding")
        proof["snapshot"] = snapshot
        return snapshot

    _, data = setup(env, lifecycle=resources, register=register)
    space = data["snapshot"]["ref"]["spaceId"]
    check(not list((env.root / "A").glob("*.effect")), "target not empty")
    plan = browser(data, output, "commission", samples=[samples[i].decode() for i in arrivals[:4]],
                   record=branch == "normal", target=str(env.root / "A"))
    run = plan["START"]["operationId"]
    proof.update(operation=run, graph=plan["graph"], fingerprint=plan["trial"]["planFingerprint"])

    def wait():
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            rows = json.loads(request(data["number"], f"/api/control/spaces/{space}/runs",
                                      headers={"Authorization": "Bearer " + data["token"]}))
            row, = rows["items"]
            check(row["operationId"] == run and row["graphId"] == plan["graph"] and row["instance"] == "RUNNING"
                  and row["version"] == row["latestVersion"] == "V3", "run mismatch")
            if row["transfer"]["nextPosition"] == str(len(records)) and row["delivery"] == "ACKNOWLEDGED":
                check(row["sources"] == [dict(sourceInstance=proof["sourceInstance"], sourcePartition=0,
                                               offset=str(len(records)-1))], "wrong observed source")
                check(row["transfer"]["commitSeq"] == str(len(records)), "wrong frame count")
                proof["observations"].append(row)
                return row
            time.sleep(.35)
        raise AssertionError((row["transfer"], row["delivery"]))

    row = wait()
    for alias in arrivals[2:]:
        if alias == 103 and records[-1]["alias"] == alias:
            proof["replay"] = replay(env, resources, run, row, records[-1])
            after = wait()
            for key in ("frames", "eventId", "sources", "deliveries", "members"):
                check(row[key] == after[key], "reread changed " + key)
        elif alias == 107:
            # 必须先在首页按原事件进入详情，才允许投递补齐报文。浏览器只读真实代理。
            with ThreadPoolExecutor(max_workers=1) as pool:
                page = pool.submit(browser, data, output, "monitor-home", space=space, row=row)
                deadline = time.monotonic() + 90
                while not (output / "home-detail.png").exists():
                    if page.done():
                        page.result()
                        raise AssertionError("missing home diagnosis")
                    check(time.monotonic() < deadline, "home diagnosis timeout")
                    time.sleep(.2)
                send(alias)
                row = wait()
                home = page.result()
                check(home["recovered"] == row["eventId"] and row["calculation"] == "NORMAL",
                      "home did not return to the recovered event")
        else:
            send(alias)
            row = wait()
        if alias == 106 or alias == arrivals[-1]:
            browser(data, output, "monitor-" + str(alias), space=space, row=row, views=branch == "normal")
    check(proof["sourceInstance"].endswith("." + topic_instance(env, resources["topic"])), "topic replaced")
    proof["entries"] = journal(resources, run)
    reconcile(proof, env.root / "A")
    write(output / "results.json", json.dumps(proof, ensure_ascii=False, indent=2))
