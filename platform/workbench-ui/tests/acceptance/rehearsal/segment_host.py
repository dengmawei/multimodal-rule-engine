"""双模式独占预演入口。复用原注册、审批和启动，获准后才交给分段通道。"""

import hashlib
import json
import re
import time
from pathlib import Path
from unittest.mock import patch

from check import proxy_identity
from ledger import instant, require
from segments import Segments, canonical, terminal
from target_evidence import at_cutoff, read_events, verify_events


class Prepared(Exception):
    """原驱动完成签发，分段运行不能继续走一次性 /channel。"""


def prepare(env, service):
    encode, record = service.encode, env.record
    approval = {}

    def config(value):
        if (
            isinstance(value, list)
            and len(value) == 1
            and isinstance(value[0], dict)
            and {"startOffset", "journalId", "maxRecords", "reserveBytes"} <= value[0].keys()
        ):
            # 独占空主题的两组固定样本。末端在签发前冻结，不从返回条数调整。
            require(not approval and value[0]["startOffset"] == 0, "unexpected deployment")
            approval.update(value[0], maxRecords=1, endOffsetExclusive=4 if service.REALTIME else 2)
            return encode([approval])
        return encode(value)

    def checkpoint(name, **facts):
        record(name, **facts)
        if name == "signed":
            require(approval and facts["result"] == "START", "missing segment authorization")
            raise Prepared()

    with patch.object(service, "encode", config), patch.object(env, "record", checkpoint):
        try:
            service.exercise(env)
        except Prepared:
            return approval
    raise ValueError("missing managed run")


def provision(env, service, storage):
    # 与原短样本相同的事件时间。只有现场命令才会实际写入 Kafka。
    samples = (
        [("101", 0, 10.0), ("102", 0, 40.0), ("101", 5000, 20.0), ("101", 9000, 30.0)]
        if service.REALTIME
        else [("101", 0, 1.2), ("101", 100, 1.3)]
    )
    writer = service.Producer({"bootstrap.servers": f"{service.HOST}:{env.ports['broker']}"})
    start = int(time.time() * 1000)
    errors = []
    for member, delta, value in samples:
        time.sleep(max(0, (start + delta) / 1000 - time.time()))
        fields = {"temp": value} if service.REALTIME else {"inlet": 0.5, "outlet": value}
        payload = service.encode(
            {"deviceId": "D" + member, "timestamp": start + delta, "properties": fields}
        ).encode()
        writer.produce(
            storage["sourceTopic"],
            payload,
            partition=storage["sourcePartition"],
            on_delivery=lambda error, _: errors.append(error),
        )
        require(writer.flush(10) == 0, "source not committed")
    require(
        len(errors) == len(samples)
        and not any(errors)
        and len(env.facts["input"]) == len(samples)
        and all(
            r["append"] is not None and r["offset"] < storage["endOffsetExclusive"]
            for r in env.facts["input"]
        ),
        "source receipt mismatch",
    )


def read_source(env, service, storage):
    """独立只读本轮已提交原报，以分区 EOF 收尾，禁止从游标差补原报。"""
    from confluent_kafka import Consumer, KafkaError, TopicPartition

    reader = Consumer(
        {
            "bootstrap.servers": f"{service.HOST}:{env.ports['broker']}",
            "group.id": "segment-review-" + env.id,
            "enable.auto.commit": False,
            "isolation.level": "read_committed",
            "enable.partition.eof": True,
        }
    )
    topic = storage["sourceTopic"]
    positions = []
    try:
        reader.assign([TopicPartition(topic, storage["sourcePartition"], storage["startOffset"])])
        for _ in range(30):
            row = reader.poll(1)
            if row is None:
                continue
            if row.error():
                require(row.error().code() == KafkaError._PARTITION_EOF, "source read failed")
                return {
                    "topic": topic,
                    "partition": storage["sourcePartition"],
                    "topicId": service.topic_instance(env, topic),
                    "end": row.offset(),
                    "rows": positions,
                }
            positions.append({"offset": row.offset(), "sha256": hashlib.sha256(row.value()).hexdigest()})
        raise TimeoutError("source EOF missing")
    finally:
        reader.close()


def source_evidence(data):
    source, storage = data["sourceRead"], data["storage"]
    count = 4 if data["activation"]["scenario"] == "REALTIME" else 2
    require(
        source["topic"] == storage["sourceTopic"]
        and source["partition"] == storage["sourcePartition"]
        and data["catalog"]["sourceInstanceId"] == "kafka." + storage["clusterId"] + "." + source["topicId"]
        and instant(source["end"])
        and source["end"] >= storage["endOffsetExclusive"]
        and len(data["input"]) == count
        and all(instant(r["append"]) for r in data["input"])
        and source["rows"] == [{k: r[k] for k in ("offset", "sha256")} for r in data["input"]]
        and all(storage["startOffset"] <= r["offset"] < storage["endOffsetExclusive"] for r in data["input"]),
        "independent source mismatch",
    )
    return source["rows"]


def receiver(folder):
    puts = []
    for row in (folder / "put-requests.log").read_text().splitlines():
        effect, attempt = row.split()
        require(re.fullmatch("effect-[a-f0-9]{64}", effect), "invalid target identity")
        raw = (folder / (effect + ".effect")).read_bytes()
        puts.append(
            {
                "effect": effect,
                "attempt": attempt,
                "value": json.loads(raw)["fields"]["value"],
                "payloadDigest": "sha256:" + hashlib.sha256(raw).hexdigest(),
            }
        )
    applied = (folder / "applied.log").read_text().splitlines()
    require(
        applied == [p["effect"] for p in puts] and len(list(folder.glob("*.effect"))) == len(puts),
        "independent effect mismatch",
    )
    return {
        "puts": puts,
        "applied": applied,
        "events": read_events(folder),
        "gets": (folder / "lookup-requests.log").read_text().splitlines(),
        "blocked": (folder / "blocked.log").read_text().splitlines(),
        "lost": (folder / "lost-receipt").read_text(),
    }


def audit_target(segments, receipts, scenario):
    expected = [0.7, 0.8] if scenario == "PRESSURE" else [25, 30, 35]
    result = terminal(segments, receipts, expected)
    lost = receipts["puts"][0]["effect"]
    require(
        receipts["applied"] == [p["effect"] for p in receipts["puts"]]
        and receipts["lost"] == lost
        and receipts["blocked"]
        and receipts["gets"] == receipts["blocked"] + [lost]
        and set(receipts["gets"]) == {lost},
        "original lookup not proven",
    )
    require(any(row["drain"] for row in segments.history), "missing drain segment")
    verify_events(segments.history, receipts)
    return result


def exercise(env, service):
    storage = prepare(env, service)
    env.record("storage", **storage)
    token = env.tokens["reviewer"]
    port = env.ports["nginx"]
    folder = env.root / "A"
    base = f"/api/control/spaces/{env.space}/rules/stage-planner-v1/managed-runs/{storage['runId']}"
    signed = env.facts["signed"]
    exchanges = env.facts["segmentExchanges"] = []
    clocks = env.facts["segmentClocks"] = []

    def api(suffix, body=None):
        return service.call(port, token, base + suffix, body)

    def request(path, body):
        method = "GET" if body is None else "POST"
        item = {"method": method, "path": path, "status": None}
        exchanges.append(item)
        point = {"index": len(exchanges), "startMs": time.time_ns() // 1_000_000}
        clocks.append(point)
        try:
            data = service.call(port, token, path, body)
        except service.ApiFailure as error:
            item.update(status=error.status, code=error.code)
            return error.status, {"code": error.code}
        finally:
            point["endMs"] = time.time_ns() // 1_000_000
        item.update(status=200, sha256=hashlib.sha256(canonical(data).encode()).hexdigest())
        return 200, data

    def exchange(path, body):
        # 固定槽可能已完成原派发。只在该业务码后重验准备与写权状态，按原号有界回查。
        if body is None and exchanges and exchanges[-1].get("code") == "WORKER_PREPARATION_RESULT_UNKNOWN":
            require(
                exchanges[-1]["status"] == 503
                and exchanges[-1]["path"] == path
                and exchanges[-1]["method"] == "POST"
                and api("/commands/prepare") == signed
                and not api("")["interrupted"],
                "unknown command changed",
            )
            for delay in (1, 2, 5):
                time.sleep(delay)
                status, result = request(path, None)
                if status != 503 or result.get("code") != "CHANNEL_RESULT_UNKNOWN":
                    break
            return status, result
        return request(path, body)

    def committed(row):
        # 本地先保留原段，控制端进入下一段后不再提供历史段回读。
        with (env.tools.output / f"segment-{row['number']}.json").open("x", encoding="utf8") as file:
            json.dump(row, file)
        if row["unresolved"] and (folder / "blocked.log").exists():
            (folder / "lookup-resumed").touch()

    try:
        require(
            storage["spaceId"] == env.space
            and env.facts["catalog"]["sourceInstanceId"]
            == "kafka." + storage["clusterId"] + "." + service.topic_instance(env, storage["sourceTopic"]),
            "source mismatch",
        )
        # 首报前冻结同机观察截止。只按接收端原子移动区间归类，不作为命令时限或吞吐门槛。
        start_ms = time.time_ns() // 1_000_000
        observation = {"runId": storage["runId"], "startMs": start_ms, "cutoffMs": start_ms + 15_000}
        with (env.tools.output / "observation.json").open("x", encoding="utf8") as file:
            json.dump(observation, file)
        env.facts["observation"] = observation
        provision(env, service, storage)
        segments = Segments(
            storage, env.facts["runtimePlan"], signed["atDecision"]["origins"], env.facts["input"]
        )
        env.facts["segments"] = segments.history
        segments.drive(exchange, 16, committed)
        env.record("sourceRead", **read_source(env, service, storage))
        source_evidence(env.facts)
        receipts = receiver(folder)
        env.record("receiver", **receipts)
        env.record("verified", **audit_target(segments, receipts, service.SCENARIO))
    finally:
        # 仅撤销原运行。撤权响应缺失时只查原请求，不能用重发弥补。
        try:
            decision = api(
                "/commands/revoke",
                {
                    "revision": signed["atDecision"]["revision"],
                    "operation": "REVOKE",
                    "version": None,
                    "fingerprint": None,
                    "confirmed": True,
                },
            )
        finally:
            original = api("/commands/revoke")
        require(
            decision == original
            and decision["result"] == "INTERRUPTED"
            and api("")["interrupted"]
            and api("/commands/prepare") == signed,
            "revocation mismatch",
        )
        env.record("revoked", result=decision["result"])
    require(receiver(folder) == receipts, "receiver changed")


def verify(data):
    """现场必须同时提供同一运行的用户、目录、原命令、源日志和段记录。"""
    activation, plan, storage = data["activation"], data["runtimePlan"], data["storage"]
    mode = data["catalog"]["mode"]
    require(
        mode in ("local", "hybrid")
        and activation["scenario"] in ("PRESSURE", "REALTIME")
        and storage["maxRecords"] == 1
        and storage["startOffset"] == 0
        and storage["endOffsetExclusive"] == (2 if activation["scenario"] == "PRESSURE" else 4)
        and (activation["scenario"] == "PRESSURE") == bool(storage["subscriber"])
        and activation["operationId"] == storage["runId"]
        and activation["version"] == plan["version"] == data["signed"]["atDecision"]["activeVersion"]
        and data["signed"]["result"] == "START"
        and data["revoked"]["result"] == "INTERRUPTED"
        and data["browser"]["space"] == storage["spaceId"] == data["snapshot"]["ref"]["spaceId"],
        "wrong scenario or owner",
    )
    proxy_identity(data, mode, activation["scenario"], storage["runId"])
    return verify_segments(data, source_evidence(data))


def verify_segments(data, source):
    """重放新入口采集的原段和路径，不将段级摘要拼成旧 /channel 或计时账。"""
    segments = Segments(data["storage"], data["runtimePlan"], data["signed"]["atDecision"]["origins"], source)
    expected = []
    for row in data["segments"]:
        segments.accept(row["number"], row["receipt"])
        saved = segments.history[-1]
        require(row == saved | {"postStatus": 200, "reads": 2}, "segment confirmation")
        path = segments.path + str(row["number"])
        digest = hashlib.sha256(canonical(row["receipt"]).encode()).hexdigest()
        for method in ("POST", "GET", "GET"):
            expected.append({"method": method, "path": path, "status": 200, "sha256": digest})
    routes = [
        r for r in data["gateway"]["routes"] if "/channel/segments/" in r[1] or r[1].endswith("/channel")
    ]
    require(
        data["segmentExchanges"] == expected
        and routes == [[r["method"], r["path"], "200", "200"] for r in expected],
        "proxy or original mismatch",
    )
    result = audit_target(segments, data["receiver"], data["activation"]["scenario"])
    require(data["verified"] == result, "terminal mismatch")
    return result


def replay_report(path, cutoff=None):
    data = json.loads(path.read_bytes())
    result = verify(data)
    events = read_events(path.parent)
    require(events == data["receiver"]["events"], "saved receiver evidence changed")
    if "observation" in data or (path.parent / "observation.json").exists():
        observation = json.loads((path.parent / "observation.json").read_bytes())
        require(
            data["observation"] == observation
            and observation["runId"] == data["storage"]["runId"]
            and observation["cutoffMs"] == observation["startMs"] + 15_000
            and observation["startMs"] <= data["input"][0]["append"],
            "cutoff drift",
        )
        clocks = data["segmentClocks"]
        require(len(clocks) == len(data["segmentExchanges"]), "missing observation")
        previous = observation["startMs"]
        for i, row in enumerate(clocks, 1):
            require(
                row["index"] == i
                and instant(row["startMs"]) and instant(row["endMs"])
                and previous <= row["startMs"] <= row["endMs"],
                "exchange clock",
            )
            previous = row["endMs"]
        result["frozenObservation"] = at_cutoff(events, observation["cutoffMs"])
        result["lastReadbackMs"] = previous
    if cutoff is not None:
        result["httpMoveIntervals"] = at_cutoff(events, cutoff)
    return result


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser()
    parser.add_argument("report", type=Path)
    parser.add_argument("--cutoff-ms", type=int, help="仅分类目标 A 的原子移动区间，含截止毫秒")
    args = parser.parse_args()
    print(json.dumps(replay_report(args.report, args.cutoff_ms), ensure_ascii=False))
