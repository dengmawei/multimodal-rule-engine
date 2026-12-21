"""真实均温负载。单调时钟记录投递与首次读到的持久化进度，原始日志另由离线核账复核。"""
from concurrent.futures import ThreadPoolExecutor
import json
import time
from confluent_kafka import Producer
from fixture import PLATFORM, check, digest, request, write
from point_accounts import journal_connection, read_entries, reconcile_entries
from point_workbench import setup, browser

# 同一序列在各档独占环境重放。第一次仅建成员，后续每条均应生成一笔 A。
PHASES = (("burst", 20, 200), ("fault", 12, 200), ("paced", 24, 2000))
SUSTAINED = PHASES + (("sustained", 300, 200),)
LOST = 22
HOLD_US = 25_000_000


def message(index):
    return json.dumps(dict(deviceId="D" + str(1 + index % 2), timestamp=1767225600000 + index * 1000,
                           properties=dict(de=20 + 2 * (index % 18), nde=41)), separators=(",", ":"))


def artifacts():
    jars = [PLATFORM / name / "target" / (name + "-0.1.0-SNAPSHOT.jar")
            for name in ("package-service", "workbench-service", "control-service", "worker-service")]
    packages = list((PLATFORM / "operator-examples/group-temperature/target/packages").glob("*-1.0.0.zip"))
    check(len(packages) == 4, "wrong packages")
    files = jars + packages + [f for f in (PLATFORM / "workbench-ui/dist").rglob("*") if f.is_file()]
    return {f.relative_to(PLATFORM).as_posix(): digest(f.read_bytes()) for f in sorted(files)}


def measure(env, output):
    batch = int(output.name.split("-")[1])
    resources = {}
    hashes = artifacts()
    _, data = setup(env, lifecycle=resources, load=dict(batch=batch, lost=LOST))
    graph = browser(data, output, "create")["graph"]
    run = browser(data, output, "publish", graph=graph)["run"]
    snapshot = data["snapshot"]
    space = snapshot["ref"]["spaceId"]
    target = env.root / "A"
    proof = dict(profile="sustained", batch=batch, operation=run, graph=graph, snapshot=snapshot, artifacts=hashes,
                 sourceInstance=snapshot["stream"]["ref"]["sourceInstanceId"], topic=resources["topic"],
                 records=[], entries=[], samples=[], periods=[], fault={})
    records, entries, fault = proof["records"], proof["entries"], proof["fault"]
    producer = Producer({"bootstrap.servers": resources["endpoint"], "acks": "all", "linger.ms": 0})
    producer.list_topics(resources["topic"], timeout=10)
    zero = time.monotonic_ns()

    def now():
        return (time.monotonic_ns() - zero) // 1000

    def inspect(stage):
        response = request(data["number"], f"/api/control/spaces/{space}/runs",
                           headers={"Authorization": "Bearer " + data["token"]})
        row, = json.loads(response)["items"]
        check(row["operationId"] == run and row["graphId"] == graph and row["instance"] == "RUNNING"
              and row["version"] == "V3" and row["transfer"]["commitSeq"] == str(len(records))
              and row["sources"][0]["offset"] == str(len(records)-1), "wrong monitor progress")
        check(row["delivery"] == ("UNKNOWN" if stage == "backlog" else "ACKNOWLEDGED")
              and int(row["deliveryBacklog"]) == (len(records)-LOST if stage == "backlog" else 0),
              "wrong monitor backlog")
        browser(data, output, stage, row=row)

    def send(offset):
        raw = message(offset)
        record = dict(alias=offset, partition=0, offset=offset, raw=raw)
        records.append(record)
        positions = []
        record_time = dict(send=now())
        proof["timings"].append(record_time)
        producer.produce(resources["topic"], raw.encode(), partition=0,
                         on_delivery=lambda err, msg: positions.append(None if err else
                                                                       (msg.topic(), msg.partition(), msg.offset())))
        check(producer.flush(10) == 0 and positions == [(resources["topic"], 0, offset)], "broker mismatch")
        record_time["broker"] = now()

    proof["timings"] = []
    committed = reserved = confirmed = 0
    future = None
    with journal_connection(resources) as db, ThreadPoolExecutor(max_workers=1) as pool:
        for name, count, interval in SUSTAINED:
            first = len(records)
            end = first + count
            start = now()
            period = dict(name=name, first=first, count=count, intervalMs=interval, start=start)
            proof["periods"].append(period)
            print(name, start, flush=True)
            while True:
                due = start + (len(records)-first)*interval*1000
                if len(records) < end and now() >= due:
                    send(len(records))
                changes = read_entries(db, run, len(entries))
                stamp = now()
                for entry in changes:
                    entries.append(entry)
                    if entry["candidate"]:
                        proof["timings"][committed]["commit"] = stamp
                        committed += 1
                    elif entry["delivery"]:
                        if entry["delivery"]["reply"] is None:
                            reserved += 1
                            proof["timings"][reserved]["reserve"] = stamp
                        else:
                            confirmed += 1
                            proof["timings"][confirmed]["ack"] = stamp

                # 目标写入另有独立证据。数据库与文件顺序读取，不能假定二者处于同一事务。
                applied = len(list(target.glob("*.effect")))
                proof["samples"].append([stamp, len(records), committed, reserved, applied, confirmed])
                if name == "sustained" and (len(records)-first) % 50 == 0 and len(records) != end:
                    if proof["samples"][-2][1] < len(records):
                        print("progress", name, proof["samples"][-1], flush=True)
                if name == "fault":
                    if not fault and (target / "lost-receipt").exists():
                        fault.update(lost=now(), effect=(target / "lost-receipt").read_text())
                    if fault and "blocked" not in fault and (target / "blocked.log").exists():
                        fault["blocked"] = now()
                    if committed == end and "blocked" in fault and future is None:
                        fault["monitor"] = now()
                        future = pool.submit(inspect, "backlog")
                    if fault and "resume" not in fault and now() >= fault["lost"] + HOLD_US:
                        write(target / "lookup-resumed", "ready")
                        fault["resume"] = now()
                if confirmed == end-1 and committed == end and applied == confirmed:
                    period["drained"] = now()
                    if name == "fault":
                        check(future is not None, "no blocked sample")
                        future.result()
                        inspect("drained")
                    break
                if now() > start + count * interval * 1000 + 90_000_000:
                    write(output / "timeout.json", json.dumps(proof))
                    raise AssertionError(("drain timeout", name, proof["samples"][-1]))
                remaining = (start + (len(records)-first)*interval*1000 - now()) if len(records) < end else 50000
                time.sleep(max(0, min(50000, remaining))/1e6)
            print("drained", name, proof["samples"][-1], flush=True)

    for key, file in (("lookups", "lookup-requests.log"), ("denied", "blocked.log")):
        fault[key] = (target / file).read_text().splitlines()
    check(hashes == artifacts(), "artifacts changed")
    reconcile_entries(proof, target)
    write(output / "run.json", json.dumps(proof, separators=(",", ":")))
    print("verified", run, len(records), "commits", confirmed, "acknowledgements", flush=True)
