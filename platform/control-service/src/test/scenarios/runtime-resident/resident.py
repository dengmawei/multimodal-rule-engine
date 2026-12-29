"""回环单机常驻专项。只在放行后串行运行，前端可独立复用 prepare 和 feed。"""
import argparse
import http.client
import json
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import re
import sys
import tempfile
import time
import threading
from unittest.mock import patch

from confluent_kafka import Consumer, KafkaError, Producer, TopicPartition, TIMESTAMP_LOG_APPEND_TIME

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "runtime-segments"))
from feed_clock import stamp, wait_until
from validity_gate import approve, inspect_scope, check_gate, check_clock
from verify import Lab, Prepared, PLATFORM, service, encode, call, check, digest, capture

COUNT, CAPACITY = 67, 17
CHANNEL = "/channel/resident"


def planning_costs(text):
    """只留原日志时刻、内容摘要、节点和各段耗时，不保存线程、地址、标头或规划原文。"""
    rows = []
    for line in text.splitlines():
        match = re.search(r" : (sampling-recheck|sampling-plan|sampling-ready) (.+)$", line)
        if not match:
            continue
        fields = dict(re.findall(r"(\w+)=([^ ]+)", match.group(2)))
        allowed = ("approval", "node", "phase", "source", "discovery", "content", "readUs", "validationUs",
                   "unpackAndPlanUs", "revision", "draftDiscover", "draftResolve", "draftUs", "expandedPairs",
                   "expandedUs", "plan", "graphAndPackagesUs", "sessionUs")
        rows.append(dict(at=line.split()[0], kind=match.group(1),
                         **{k: fields[k] for k in allowed if k in fields}))
    return rows


class ResidentLab(Lab):
    def record(self, name, **facts):
        if name == "runtimePlan" and getattr(self.tools, "validity", False):
            origin = self.facts["originClock"] = stamp()
            self.facts["anchorMs"] = (origin[0] // 60000 + 2) * 60000
            inspect_scope(self, service, stamp)
        super().record(name, **facts)

    def approval(self, value):
        if isinstance(value, list) and len(value) == 1 and isinstance(value[0], dict) and "journalId" in value[0]:
            value = [value[0] | dict(resident=True, maxRecords=CAPACITY, endOffsetExclusive=COUNT)]
            if "frozenSource" in self.facts:
                storage = value[0]
                storage["endOffsetExclusive"] = 50
                storage["validitySourceKey"] = approve(self.facts["frozenSource"], storage,
                                                       service.topic_instance(self, storage["sourceTopic"]))
            self.facts["approval"] = value[0]
        return encode(value)


class Registry(service.Registry):
    def service(self, module, settings="", local=None, *, launcher=None):
        if module == "worker":
            settings += "\ngewu.worker-runtime.resident-threads=3\n"
        return super().service(module, settings, local, launcher=launcher)


def prepare(env, mode):
    env.facts["mode"] = mode
    target = service.receivers
    # 仅调整现有隔离接收端的丢回复序号。正式通道、目标认证和写入路径不替换。
    def receivers(lab, bindings):
        check(bindings == [("A", "7", 1)], "unexpected binding")
        return target(lab, [("A", "7", 0 if mode == "normal" else 1)])

    with patch.object(service, "Registry", Registry), patch.object(service, "receivers", receivers), \
            patch.object(service, "encode", env.approval), patch.object(service, "start_broker", env.start_broker), \
            patch.object(service, "identities", env.authorize):
        try:
            service.exercise(env)
        except Prepared:
            return env.facts["approval"]
        raise AssertionError("missing signed run")


def feed(env, ready):
    facts = env.facts
    storage = facts["approval"]
    check(ready["phase"] == "READY" and ready["nextOffset"] == storage["startOffset"]
          and ready["emptyPolls"] > 0 and ready["generation"] == 1, "no ready cut")
    topic = storage["sourceTopic"]
    config = {"bootstrap.servers": env.endpoint}
    producer = Producer(config)
    count = storage["endOffsetExclusive"]
    timed = "validitySourceKey" in storage
    previous = facts.setdefault("originClock", stamp())
    base = facts["anchorMs"] if timed else previous[0] + 500
    anchor = previous[1] + (base - previous[0]) * 1000000
    plan = facts["schedule"] = []
    expected = facts["expected"] = []
    members, raw = {}, []
    for index in range(count + 1):
        temp = service.REALTIME
        device = "D102" if temp and index % 2 else "D101"
        delay = index // 2 * 400 if temp and index < count - 1 else index * 200
        if timed:
            delay = index // 2 * 5000 if index < count else 120200
        values = {"temp": 10. + index} if temp else {"inlet": .5, "outlet": 1. + index / 4}
        event = dict(deviceId=device, timestamp=base + delay, properties=values)
        body = encode(event).encode()
        raw.append(body)
        plan.append(dict(index=index, due=base + delay, tick=anchor + delay * 1000000, sha256=digest(body)))
        if index >= count:
            continue
        if temp:
            members[device] = (index, values["temp"])
            if len(members) < 2:
                continue
            contributors = sorted(row[0] for row in members.values())
            value = sum(row[1] for row in members.values()) / 2
        else:
            contributors, value = [index], values["outlet"] - values["inlet"]
        expected.append(dict(index=index, inputs=contributors, value=value))

    # 计划先冻结，供数同时核对墙钟和单调钟。两个泵同刻按原定顺序入同一分区，末笔单独发送。
    if timed:
        check_gate(facts)
        if stamp()[0] >= base:
            facts["feedRejected"] = dict(index=0, now=stamp(), reason="anchor missed")
            raise TimeoutError("no time to arm producer")
    ack = facts["producerOffsets"] = []
    for row, body in zip(plan, raw, strict=True):
        previous = wait_until(facts, previous, row)
        producer.produce(topic, body, partition=0, on_delivery=lambda err, msg: ack.append(-1 if err else msg.offset()))
        producer.poll(0)
    facts["supplyEnd"] = time.time_ns() // 1000000
    check(producer.flush(10) == 0 and ack == list(range(count + 1)), "producer gaps")
    reader = Consumer(config | {"group.id": env.id, "enable.auto.commit": False, "enable.partition.eof": True,
                                "isolation.level": "read_committed"})
    records = facts["source"] = []
    try:
        reader.assign([TopicPartition(topic, 0, 0)])
        while True:
            row = reader.poll(10)
            check(row is not None, "source timeout")
            if row.error():
                check(row.error().code() == KafkaError._PARTITION_EOF
                      and row.offset() == len(raw) == len(records), "incomplete source")
                break
            index = len(records)
            kind, received = row.timestamp()
            check(row.offset() == index and row.value() == raw[index] and kind == TIMESTAMP_LOG_APPEND_TIME,
                  "source mismatch")
            records.append([index, received, json.loads(row.value())])
            check(received >= plan[index]["sentMillis"], "append precedes send")
    finally:
        reader.close()


class ReceiverWatch:
    """只观察独立接收目录的原子可见区间，文件修改时间不是生效时刻。"""
    def __init__(self, folder, facts):
        self.folder = folder
        self.seen = facts["visible"] = {}
        self.done = threading.Event()
        self.worker = ThreadPoolExecutor(max_workers=1)

    def observe(self):
        before = time.time_ns()
        while True:
            started = time.time_ns()
            for file in self.folder.glob("*.effect"):
                self.seen.setdefault(file.stem, [before, time.time_ns()])
            before = started
            if self.done.wait(.01):
                for file in self.folder.glob("*.effect"):
                    self.seen.setdefault(file.stem, [before, time.time_ns()])
                return

    def __enter__(self):
        self.future = self.worker.submit(self.observe)
        return self

    def __exit__(self, *args):
        self.done.set()
        self.worker.shutdown()
        self.future.result()


def exercise(env, mode):
    storage = prepare(env, mode)
    facts = env.facts
    path = "/api/control/spaces/" + storage["spaceId"] + "/rules/stage-planner-v1/managed-runs/" + storage["runId"]
    timed = "validitySourceKey" in storage
    if timed:
        inspect_scope(env, service, stamp)
    folder = env.root / "A"
    views = facts["views"] = []
    requests = facts["requests"] = []

    def invoke(method="GET", suffix=CHANNEL, expected=200, who="reviewer"):
        entry = dict(method=method, path=suffix, expected=expected, status=None, code=None, startNs=time.monotonic_ns())
        requests.append(entry)
        client = http.client.HTTPConnection(service.HOST, env.api, timeout=60)
        try:
            client.request(method, path + suffix, b"" if method == "POST" else None,
                           {"Authorization": "Bearer " + env.tokens[who], "Content-Type": "application/json"})
            response = client.getresponse()
            entry["status"] = response.status
            data = json.loads(response.read())
            code = str(data.get("code", ""))
            entry["code"] = code if re.fullmatch("[A-Z_]+", code) else None
            if response.status == 503 and expected == 200:
                check(entry["code"] in ("MANAGED_RESULT_UNKNOWN", "WORKER_PREPARATION_RESULT_UNKNOWN",
                                        "CHANNEL_RESULT_UNKNOWN"), "unexpected availability failure")
                return None
            if response.status != expected:
                raise service.ApiFailure(path + suffix, response.status, code)
            if expected == 200 and suffix == CHANNEL + "/validity":
                return data
            if expected == 200:
                views.append(data)
                entry["view"] = len(views) - 1
                check(data["phase"] != "FAILED", "worker failed")
            return data
        except (OSError, http.client.HTTPException) as error:
            entry["connection"] = type(error).__name__
            if expected != 200:
                raise
            return None
        finally:
            entry["finishNs"] = time.monotonic_ns()
            client.close()

    def observe(until):
        stop = time.monotonic() + 360
        while time.monotonic() < stop:
            row = invoke()
            if row and until(row):
                return row
            time.sleep(.3)
        raise TimeoutError("original operation unresolved")

    def read_validity(*, allow_pending=False):
        observation = dict(start=stamp(), request=len(requests))
        facts.setdefault("validityReads", []).append(observation)
        try:
            observation["report"] = invoke(suffix=CHANNEL + "/validity")
            check(allow_pending or observation["report"] is not None, "validity unknown")
        finally:
            observation.update(finish=stamp())
        return observation

    def target(row, name):
        lane, = [item for item in row["targets"] if item["target"] == name and item["revision"] == "7"]
        return lane

    check(invoke(expected=404)["code"] == "CHANNEL_NOT_OBSERVED", "query started computation")
    check(invoke("POST", expected=403, who="reader")["code"] == "FORBIDDEN", "reader started computation")
    for suffix in ("/channel", "/channel/segments/1"):
        check(invoke("POST", suffix, 409)["code"] == "CHANNEL_APPROVAL_REQUIRED", "mixed protocols")
    invoke("POST")
    ready = facts["ready"] = observe(lambda row: row["phase"] == "READY" and row["emptyPolls"] > 0)
    check(all(int(stage["head"]["commitSeq"]) == 0 for stage in ready["stages"]), "nonempty prefix")
    if not service.REALTIME:
        check(ready["point"]["initial"] == "MISSING" and ready["point"]["position"] == 0, "point cut")

    if timed:
        # 独立记录原件读取。目录、Kafka 空水位和原签发查证耗时均占用末次五秒预算。
        check(invoke(suffix=CHANNEL + "/validity", expected=403, who="reader")["code"] == "FORBIDDEN",
              "unauthorized validity")
        gate = facts["gate"] = [read_validity()]
        check_clock(facts, gate[0], True)
        origin, at = facts["originClock"], facts["anchorMs"] - 5000
        wait_until(facts, origin, dict(index=-1, due=at, tick=origin[1] + (at - origin[0]) * 1000000))
        inspect_scope(env, service, stamp)
        inspection = facts["inspections"][-1]
        check(call(env.api, env.tokens["reviewer"], path + "/commands/prepare") == facts["signed"], "changed grant")
        inspection["grantFinish"] = stamp()
        gate.append(read_validity())
        check_gate(facts)

    with ReceiverWatch(folder, facts), ThreadPoolExecutor(max_workers=1) as producer:
        pending = producer.submit(feed, env, ready)
        if mode == "fault":
            blocked = facts["blocked"] = observe(lambda row: row["phase"] == "READY"
                and target(row, "A")["blocked"] and target(row, "A")["unknown"] == 1
                and (service.REALTIME or target(row, "dp")["confirmed"] >= 2))
            check(len((folder / "put-requests.log").read_text().splitlines()) == 1, "unknown resent")
            invoke("POST", CHANNEL + "/quiesce/1")
            stopped = facts["stopped"] = observe(lambda row: row["phase"] == "STOPPED")
            check(stopped["nextOffset"] == blocked["nextOffset"] and target(stopped, "A")["unknown"] == 1,
                  "unstable prefix")
            invoke("POST", CHANNEL + "/reopen/1")
            restored = facts["restored"] = observe(lambda row: row["generation"] == 2 and row["phase"] == "READY"
                and target(row, "A")["unknown"] == 1)
            check(restored["nextOffset"] == stopped["nextOffset"], "reopen changed prefix")
            check(invoke("POST", CHANNEL + "/quiesce/1", 409)["code"] == "CHANNEL_GENERATION_CONFLICT", "stale stop")
            (folder / "lookup-resumed").touch()
        if timed:
            drain = observe(lambda row: row["phase"] in ("DRAINING", "COMPLETED"))
            check(drain["phase"] == "DRAINING", "missed current validity interval")
            while True:
                current = read_validity(allow_pending=True)
                check(current["finish"][0] < facts["anchorMs"] + 135000, "late validity observation")
                if current["report"] and current["report"]["progress"]["nextOffset"] == 50:
                    break
                time.sleep(.2)
            check_clock(facts, current, False)
            facts["liveRead"] = current
            progress = current["report"]["progress"]
            check(progress["valid"] == 2 and progress["nextDueMs"] == facts["anchorMs"] + 135000
                  and progress["expiries"] == 0, "current membership not proven")
        final = facts["final"] = observe(lambda row: row["phase"] == "COMPLETED")
        pending.result()

    if timed:
        latest = facts["expiryRead"] = read_validity()
        clock = check_clock(facts, latest, False)
        end = latest["report"]
        check(clock["clockId"] == facts["gate"][0]["report"]["validity"]["clockId"]
              and end["lastExpiry"]["dueMs"] == facts["anchorMs"] + 135000
              and end["lastExpiry"]["state"] == "UNKNOWN" and end["progress"]["expiries"] == 1
              and end["progress"]["valid"] == 0 and end["progress"]["nextOffset"] == 50
              and end["progress"]["generation"] == final["generation"], "missing final expiry")
    check(final["nextOffset"] == storage["endOffsetExclusive"] and all(t["confirmed"] == len(facts["expected"])
          and t["backlog"] == 0 and t["inFlight"] == 0 for t in final["targets"]), "incomplete delivery")
    if not service.REALTIME:
        check(final["point"]["state"] == "EXPIRED", "missing expiry")
    revoked = call(env.api, env.tokens["reviewer"], path + "/commands/revoke",
                   dict(revision="1", operation="REVOKE", confirmed=True, version=None, fingerprint=None))
    check(revoked["result"] == "INTERRUPTED" and revoked == call(env.api, env.tokens["reviewer"],
          path + "/commands/revoke"), "missing revoke")
    check(invoke("POST", CHANNEL + "/reopen/" + str(final["generation"]), 409)["code"]
          in ("RUN_PREPARATION_REQUIRED", "RUN_PREPARATION_EXPIRED"), "revoked restart")
    if timed:
        check(invoke(suffix=CHANNEL + "/validity", expected=409)["code"]
              in ("RUN_PREPARATION_REQUIRED", "RUN_PREPARATION_EXPIRED"), "revoked read")
    facts["revoked"] = revoked["result"]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", choices=("PRESSURE", "REALTIME"))
    parser.add_argument("report", type=Path)
    parser.add_argument("--mode", choices=("normal", "fault"), default="normal")
    parser.add_argument("--validity", action="store_true", help="REALTIME 双读和两分钟有效性专项")
    args = parser.parse_args()
    if args.validity and args.scenario != "REALTIME":
        parser.error("validity requires REALTIME")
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
        env = ResidentLab(Path(directory), args)
        env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        env.facts["services"] = {name: digest((PLATFORM / (name + "-service") / "target" /
                                             (name + "-service-0.1.0-SNAPSHOT.jar")).read_bytes())
                                 for name in ("control", "worker", "workbench", "package")}
        try:
            exercise(env, args.mode)
        except Exception as error:
            env.facts["failure"] = type(error).__name__
            if isinstance(error, service.ApiFailure):
                env.facts["http"] = [error.status, error.code]
            raise
        finally:
            for name, file in (("puts", "put-requests.log"), ("gets", "lookup-requests.log"), ("applied", "applied.log")):
                endpoint_log = env.root / "A" / file
                if endpoint_log.is_file():
                    env.facts.setdefault(name, endpoint_log.read_text().splitlines())
            private = args.report.with_suffix(".private.json")
            if "signed" in env.facts and not private.exists():
                try:
                    capture(env.root, env.endpoint, env.id, private, include_handoffs=args.validity)
                except Exception as error:
                    env.facts["captureFailure"] = type(error).__name__
            env.close()
            for log in env.root.glob("*.log"):
                text = log.read_text(encoding="utf8", errors="ignore")
                if "failure" in env.facts:
                    failures = sorted(set(re.findall(r"Caused by: ([a-zA-Z.]+(?:Exception|Error))", text)))
                    if failures:
                        env.facts.setdefault("causes", {})[log.stem] = failures
                for cost in re.findall(r"resident-validity-check [^\r\n]+", text):
                    env.facts.setdefault("revisionTimings", []).append(cost)
                env.facts.setdefault("planningTimings", []).extend(planning_costs(text))
                for reason in re.findall(r"(?:RESIDENT_FAILED|resident-(?:cut|ready|ingress|stage|delivery|http|point|validity|validity-unknown|cost)) [^\r\n]+", text):
                    env.facts.setdefault("timing", []).append(reason)
            with args.report.open("x", encoding="utf8") as report:
                json.dump(env.facts, report, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
