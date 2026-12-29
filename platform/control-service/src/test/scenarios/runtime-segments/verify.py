"""复用现有隔离发布夹具，准备成功后通过正式受管接口推进同一运行。"""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import time
from unittest.mock import patch

from confluent_kafka import Consumer, KafkaError, Producer, TopicPartition, TIMESTAMP_LOG_APPEND_TIME

PLATFORM = Path(__file__).resolve().parents[5]
sys.path[:0] = [str(PLATFORM / "build-support/local-integration"), str(PLATFORM / "workbench-ui/tests/acceptance")]
import sampling_services as service
from fixture import check, digest
from evidence import capture
from pressure_browser import LocalEnvironment

COUNT = 67
BATCH = 17
call = service.call
encode = service.encode


def source(env, topic):
    config = {"bootstrap.servers": env.endpoint}
    writer = Producer(config)
    raw, ack, expected, members = [], [], [], {}
    for index in range(COUNT + 1):
        device = "D102" if service.REALTIME and index % 2 else "D101"
        if service.REALTIME:
            values = {"temp": 10. + index}
            members[device] = values["temp"]
            if len(members) == 2 and index < COUNT:
                expected.append(sum(members.values()) / 2)
        else:
            values = {"inlet": .5, "outlet": 1. + index / 4}
            if index < COUNT:
                expected.append(.5 + index / 4)
        if env.reports is None:
            event = dict(deviceId=device, timestamp=time.time_ns() // 1000000, properties=values)
        else:
            # 仅在隔离验证中重投本图上次读回的原报。Kafka 追加时刻由本轮真实 broker 决定。
            offset, _, event = env.reports[index]
            check(offset == index and event["deviceId"] == device and event["properties"] == values,
                  "unexpected replay source")
        body = encode(event).encode()
        raw.append(body)
        writer.produce(topic, body, partition=0, on_delivery=lambda err, msg: ack.append(-1 if err else msg.offset()))
        check(writer.flush(10) == 0, "source timeout")
        time.sleep(.01)
    check(ack == list(range(COUNT + 1)), "producer offsets")
    reader = Consumer(config | {"group.id": env.id, "enable.auto.commit": False, "enable.partition.eof": True,
                                "isolation.level": "read_committed"})
    records = []
    try:
        reader.assign([TopicPartition(topic, 0, 0)])
        while True:
            row = reader.poll(10)
            check(row is not None, "Kafka readback timeout")
            if row.error():
                check(row.error().code() == KafkaError._PARTITION_EOF and row.offset() == len(raw), "unexpected end")
                break
            index = len(records)
            kind, received = row.timestamp()
            check(row.offset() == index and row.value() == raw[index] and kind == TIMESTAMP_LOG_APPEND_TIME
                  and received >= json.loads(row.value())["timestamp"], "source mismatch")
            records.append([index, received, json.loads(row.value())])
        check(len(records) == len(raw), "incomplete source")
    finally:
        reader.close()
    env.facts["source"] = records
    env.facts["expected"] = expected
    return expected


class Prepared(Exception):
    """旧夹具已核实正式准备及签收。后续只使用分段入口。"""


class Lab(LocalEnvironment):
    def approval(self, value):
        if isinstance(value, list) and len(value) == 1 and isinstance(value[0], dict) and "journalId" in value[0]:
            value = [value[0] | dict(maxRecords=BATCH, endOffsetExclusive=COUNT)]
            self.facts["approval"] = value[0]
        return encode(value)

    def start_broker(self, env):
        self.endpoint, cluster = broker(env)
        return self.endpoint, cluster

    def authorize(self, env, **kwargs):
        path, self.tokens = identities(env, **kwargs)
        return path, self.tokens

    def start(self, name, command, listen=None, *args, **kwargs):
        if name == "control-service":
            self.api = listen
        return super().start(name, command, listen, *args, **kwargs)

    def record(self, name, **facts):
        self.facts[name] = facts
        print(name, flush=True)
        if name == "signed":
            raise Prepared()


broker, identities = service.start_broker, service.identities


def exercise(env):
    with patch.object(service, "encode", env.approval), patch.object(service, "start_broker", env.start_broker), \
            patch.object(service, "identities", env.authorize):
        try:
            service.exercise(env)
        except Prepared:
            pass
        else:
            raise AssertionError("missing signed run")
    facts = env.facts
    storage = facts["approval"]
    run = storage["runId"]
    base = "/api/control/spaces/" + storage["spaceId"]
    path = base + "/rules/stage-planner-v1/managed-runs/" + run
    channel = "/channel/segments/"
    folder = env.root / "A"

    def control(suffix, data=None, status=200, who="reviewer", purpose="readback"):
        if not suffix.startswith("/channel"):
            return call(env.api, env.tokens[who], path + suffix, data, status=status)

        # 每次新建连接并仅发一个请求，直接记录 HTTP 状态。不得保存认证头或原始响应。
        entry = dict(method="GET" if data is None else "POST",
                     segment=int(suffix[len(channel):]) if suffix.startswith(channel) else None,
                     purpose=purpose if status == 200 else "negative-" + who,
                     startNs=time.monotonic_ns(), status=None, code=None)
        facts.setdefault("requests", []).append(entry)
        client = http.client.HTTPConnection(service.HOST, env.api, timeout=240)
        try:
            client.request(entry["method"], path + suffix, data,
                           {"Authorization": "Bearer " + env.tokens[who], "Content-Type": "application/json"})
            response = client.getresponse()
            entry["status"] = response.status
            result = json.loads(response.read())
            code = str(result.get("code", ""))
            entry["code"] = code if re.fullmatch("[A-Z_]+", code) else None
            if response.status != status:
                raise service.ApiFailure(path + suffix, response.status, code)
            return result
        finally:
            entry["finishNs"] = time.monotonic_ns()
            client.close()

    def advance(route):
        # 单次 POST，若控制端丢响应只对同号 GET 查证，绝不通过再次派发恢复。
        started = time.monotonic_ns()
        call_log = dict(route=route, lookups=[])
        facts.setdefault("calls", []).append(call_log)
        try:
            return control(route, b"", purpose="advance")
        except service.ApiFailure as error:
            call_log["first"] = [error.status, error.code, time.monotonic_ns() - started]
            if error.status != 503 or error.code != "WORKER_PREPARATION_RESULT_UNKNOWN":
                raise
            check(control("/commands/prepare") == facts["signed"] and not control("")["interrupted"],
                  "lost original command")
            for delay in (1, 2, 5):
                time.sleep(delay)
                try:
                    original = control(route, purpose="lookup")
                except service.ApiFailure as lookup:
                    call_log["lookups"].append([lookup.status, lookup.code])
                    if lookup.status != 503 or lookup.code != "CHANNEL_RESULT_UNKNOWN":
                        raise
                else:
                    call_log["lookups"].append([200, "RECOVERED"])
                    return original
            raise
        finally:
            call_log["elapsedNs"] = time.monotonic_ns() - started

    check(control("/commands/prepare") == facts["signed"], "changed command")
    denied = facts["denied"] = {}
    denied["reader"] = control(channel + "1", b"", 403, "reader")["code"]
    denied["legacy"] = control("/channel", b"", 409)["code"]
    denied["skip"] = control(channel + "2", b"", 409)["code"]
    check(denied == dict(reader="FORBIDDEN", legacy="CHANNEL_APPROVAL_REQUIRED",
                         skip="CHANNEL_SEGMENT_CONFLICT"), "missing refusal")

    # 没有原报时只能签收空轮，不能填补位点、推进计算或制造目标确认。
    empty = facts["empty"] = advance(channel + "1")
    check(control(channel + "1") == empty and empty["nextOffset"] == 0 and not empty["effects"]
          and not empty["unresolved"] and all(int(row["head"]["commitSeq"]) == 0 for row in empty["stages"]),
          "empty poll advanced")
    expected = source(env, storage["sourceTopic"])
    receipts = facts["receipts"] = []
    ends = list(range(BATCH, COUNT, BATCH)) + [COUNT]
    ends.insert(1, BATCH)
    for number, end in enumerate(ends, 1):
        route = channel + str(number + 1)
        if number == 2:
            (folder / "lookup-resumed").touch()
        result = advance(route)
        receipts.append(result)
        print(number, result["nextOffset"], result["unresolved"], result["observed"] - result["started"], flush=True)
        check(control(route) == result and control("/commands/prepare") == facts["signed"],
              "non-idempotent segment")
        check(result["nextOffset"] == end and all(not row.get("evidence") for row in result["stages"]),
              "position or evidence mismatch")
        if number == 1:
            check(result["unresolved"] == BATCH - int(service.REALTIME)
                  and len((folder / "put-requests.log").read_text().splitlines()) == 1, "unknown did not block")
        else:
            check(result["unresolved"] == 0, "remaining backlog")
        if number == 2:
            check(result["stages"] == receipts[0]["stages"], "drain computed additional data")
            denied["stale"] = control(channel + "1", b"", 409)["code"]
            check(denied["stale"] == "CHANNEL_SEGMENT_CONFLICT", "stale segment replay")
        progress = call(env.api, env.tokens["reviewer"], base + "/runs/" + run + "/progress")
        stages = [item["progress"] for item in progress["items"]]
        lanes = [lane for stage in stages if stage.get("source") for lane in stage["source"]["lanes"]]
        check(lanes and all(lane["partition"] == 0 and int(lane["next"]) == end for lane in lanes),
              "ingress readback")
        check({row["compute"]["stageId"]: int(row["compute"]["committed"]) for row in stages} ==
              {s["head"]["partition"]["stageId"]["value"]: int(s["head"]["commitSeq"]) for s in result["stages"]},
              "stage head mismatch")
        targets = {t["targetId"]: t for stage in stages for t in stage["targets"]}
        facts.setdefault("progress", []).append(dict(lanes=lanes, targets=targets))
        target = targets["A"]
        check(target["confirmed"] == (0 if number == 1 else end - int(service.REALTIME))
              and target["unknown"] == target["inFlight"] == int(number == 1)
              and target["backlog"]["items"] == result["unresolved"], "target progress")
        if not service.REALTIME:
            check(targets["dp"]["confirmed"] == end and targets["dp"]["backlog"]["items"] == 0
                  and result["subscribed"] == end - (ends[number - 2] if number > 1 else 0),
                  "point subscription progress")
    check(len({encode(item["request"]) for item in receipts}) == len(ends), "duplicate request")
    effects = [row for receipt in receipts for row in receipt["effects"]]
    sends = [row for row in effects if row["target"] == "A" and row["operation"] == "SEND"]
    queries = [row for row in effects if row["operation"] == "LOOKUP"]
    puts = facts["puts"] = (folder / "put-requests.log").read_text().splitlines()
    gets = facts["gets"] = (folder / "lookup-requests.log").read_text().splitlines()
    check(len(puts) == len(expected) == len({row["effect"] for row in sends})
          and puts == [row["effect"] + " " + row["attempt"] for row in sends], "PUT mismatch")
    check([row["confirmed"] for row in sends] == [0] + [1] * (len(expected) - 1)
          and [row["confirmed"] for row in queries] == [0, 1]
          and gets == [sends[0]["effect"]] * 2 and all(row["attempt"] == sends[0]["attempt"]
          and row["effect"] == sends[0]["effect"] for row in queries), "unresolved original")
    actual = facts["actual"] = []
    for row in sends:
        payload = (folder / (row["effect"] + ".effect")).read_bytes()
        check("sha256:" + digest(payload) == row["payloadDigest"], "payload digest")
        actual.append(json.loads(payload)["fields"]["value"])
    check(actual == expected, "target values")
    if not service.REALTIME:
        check([float(value) for receipt in receipts for value in receipt["values"]] == expected
              and [row["confirmed"] for row in effects if row["target"] == "dp"] == [1] * COUNT
              and sum(receipt["subscribed"] for receipt in receipts) == COUNT, "point subscription")

    capture(env.root, env.endpoint, env.id, env.tools.report.with_suffix(".private.json"))
    next_path = channel + str(len(ends) + 2)
    denied["end"] = control(next_path, b"", 409)["code"]
    check(denied["end"] == "CHANNEL_COMPLETE", "end exceeded")
    revoked = control("/commands/revoke", dict(revision="1", operation="REVOKE", confirmed=True,
                                               version=None, fingerprint=None))
    check(revoked == control("/commands/revoke") and revoked["result"] == "INTERRUPTED"
          and control("")["interrupted"] and control("/commands/prepare") == facts["signed"], "revoke")
    denied["revoked"] = control(next_path, b"", 409)["code"]
    check(denied["revoked"] in ("RUN_PREPARATION_REQUIRED", "RUN_PREPARATION_EXPIRED")
          and puts == (folder / "put-requests.log").read_text().splitlines(), "revoked run advanced")
    facts["verified"] = dict(run=run, offsets=COUNT, puts=len(puts), gets=len(gets), ends=ends)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", choices=("PRESSURE", "REALTIME"))
    parser.add_argument("report", type=Path)
    parser.add_argument("--replay", type=Path, help="本机 target 下同图成功报告，仅重投其源原报")
    args = parser.parse_args()
    if not args.report.resolve().is_relative_to(Path("target").resolve()) or args.report.exists() \
            or args.report.with_suffix(".private.json").exists():
        parser.error("请用 target 下的全新报告名，原件不入库")
    for key, name in dict(mysql="MYSQLD", minio="MINIO_EXE", kafka="GEWU_JOURNAL_KAFKA_LIBS", nacos="NACOS_JAR",
                          loopback="LOOPBACK_JAR").items():
        setattr(args, key, Path(os.environ[name]).resolve(strict=True))
    args.case, args.channel, args.run_materials, args.graph_minio = "commission", True, True, args.minio
    args.clickhouse_port = None
    service.SCENARIO = args.scenario
    temp = service.REALTIME = args.scenario == "REALTIME"
    service.MEMBERS = ["101", "102"] if temp else ["101"]
    service.ROLES = ["temp"] if temp else ["inlet", "outlet"]
    service.SPEC = dict(type="FLOAT64", unit="℃" if temp else "MPa")
    service.OUTPUT, service.FIELD = ("stats", "mean") if temp else ("calc", "dp")
    with tempfile.TemporaryDirectory() as directory:
        env = Lab(Path(directory), args)
        env.reports = None
        if args.replay:
            if not args.replay.resolve(strict=True).is_relative_to(Path("target").resolve()):
                parser.error("仅限本机隔离报告")
            previous = json.loads(args.replay.read_bytes())
            check(previous["activation"]["scenario"] == args.scenario and previous["verified"]["offsets"] == COUNT
                  and len(previous["source"]) == COUNT + 1 and previous["approval"]["maxRecords"] == BATCH,
                  "unexpected replay case")
            env.reports = previous["source"]
            env.facts["replayOf"] = previous["round"]
        env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        env.facts["services"] = {name: digest((PLATFORM / (name + "-service") / "target" /
                                             (name + "-service-0.1.0-SNAPSHOT.jar")).read_bytes())
                                 for name in ("control", "worker", "workbench", "package")}
        try:
            exercise(env)
        except Exception as error:
            env.facts["failure"] = type(error).__name__
            if isinstance(error, service.ApiFailure):
                env.facts["http"] = [error.status, error.code]
            raise
        finally:
            for name, file in (("puts", "put-requests.log"), ("gets", "lookup-requests.log")):
                endpoint_log = env.root / "A" / file
                if endpoint_log.is_file():
                    env.facts.setdefault(name, endpoint_log.read_text().splitlines())
            private = args.report.with_suffix(".private.json")
            if "signed" in env.facts and not private.exists():
                try:
                    capture(env.root, env.endpoint, env.id, private)
                except Exception as error:
                    env.facts["captureFailure"] = type(error).__name__
            env.close()
            for log in env.root.glob("*.log"):
                text = log.read_text(encoding="utf8", errors="ignore")
                if "failure" in env.facts:
                    failures = sorted(set(re.findall(r"Caused by: ([a-zA-Z.]+(?:Exception|Error))", text)))
                    if failures:
                        env.facts.setdefault("causes", {})[log.stem] = failures
                for reason in re.findall(r"SAMPLING_CHANNEL_STOPPED [\w$]+ (?:io\.gewu\.platform\.[\w.$]+\([\w.:]+\)|transport)|sampling-(?:pump|channel|unknown) run=[\w= -]+", text):
                    print(reason, flush=True)
                    env.facts.setdefault("timing", []).append(reason)
            with args.report.open("x", encoding="utf8") as report:
                json.dump(env.facts, report, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
