"""独立 Kafka 入口校准。仅核验原报，业务应发列不计作 Worker 或目标实绩。"""

import hashlib
import json
import os
import sys
import tempfile
import time
from pathlib import Path
from types import SimpleNamespace

from confluent_kafka import Producer
from confluent_kafka.admin import AdminClient, NewTopic

SUPPORT = Path(__file__).resolve().parents[4] / "build-support/local-integration"
sys.path[:0] = [str(SUPPORT), str(SUPPORT / "pump-samples/v2")]
import reference
from capacity_calibration import RATE, SECOND, payload, schedule
from fixture import Environment, check
from messaging import consume, start_broker


def due(mode, second):
    # 左闭右开秒桶。第 60 秒开始同时到期，保持分钟内所有设备的独立责任。
    if mode == "single":
        return {"temperature": RATE}
    return {
        "pressure": RATE,
        "snapshot": 100 if second > 0 and second % 5 == 0 else 0,
        "energy": 10000 if second > 0 and second % 60 == 0 else 0,
    }


def readback(config, topic, size, expected):
    rows, end = consume(config, topic, "read_committed")
    check(len(rows) == end == size, "source count")
    digest = hashlib.sha256()
    for index, (offset, raw) in enumerate(rows):
        check(index == offset and raw == expected(index), f"wrong source offset or content {index}")
        digest.update(raw)
    return digest.hexdigest()


def shared(config, topic, mode):
    # 只把四点原报写入 Kafka。时钟、覆盖凭据与边界归属由独立预期复算器另行处理。
    data = reference.load("two-minutes")
    actions = [a for a in reference.replay(data, mode) if a["action"] == "sample"]
    records = [json.dumps(a, separators=(",", ":")).encode() for a in actions]
    check(len(records) == 50 and [a["sample"] for a in actions] == [n // 2 * 5 for n in range(50)], "boundary")
    writer = Producer(config)
    for raw in records:
        writer.produce(topic, raw, partition=1)
    check(writer.flush(15) == 0, "shared source")
    digest = readback(config, topic, 50, records.__getitem__)
    rows = reference.calculate(data, mode)
    reference.compare(reference.read_csv(reference.EXPECTED / "two-minutes.csv"), rows)
    return {
        "origin": mode,
        "topic": topic,
        "sha256": digest,
        "interval": 48,
        "boundary": 2,
        "oracleRows": len(rows),
    }


def measure(config, topic, mode, seconds):
    writer = Producer(config | {"linger.ms": 2, "enable.idempotence": True})
    sent, ack = [], []
    start = time.perf_counter_ns() + 4 * SECOND

    def delivered(error, message):
        check(not error and message.offset() == len(ack), "Kafka callback error or order")
        ack.append(time.perf_counter_ns() - start)

    for _, _, first, count, deadline in schedule("source-" + mode, seconds):
        delay = start + deadline - time.perf_counter_ns()
        if delay > 0:
            time.sleep(delay / SECOND)
        writer.poll(0)
        for index in range(first, first + count):
            writer.produce(topic, payload("source-" + mode, "input", index), partition=1, on_delivery=delivered)
            sent.append(time.perf_counter_ns() - start)
    check(writer.flush(20) == 0 and len(ack) == len(sent) == (seconds + 4) * RATE, "source incomplete")
    digest = readback(config, topic, len(ack), lambda i: payload("source-" + mode, "input", i))
    return {
        "topic": topic,
        "sha256": digest,
        "measured": seconds * RATE,
        "readbackIncludingWarm": len(ack),
        "curve": curve(mode, seconds, sent[4 * RATE :], ack[4 * RATE :]),
    }


def curve(mode, seconds, sent, ack):
    from bisect import bisect_right

    check(
        mode in ("single", "mixed") and seconds > 0 and len(sent) == len(ack) == RATE * seconds,
        "denominator mismatch",
    )
    check(
        all(0 <= s <= a for s, a in zip(sent, ack)) and sent == sorted(sent) and ack == sorted(ack),
        "invalid clock or order",
    )
    rows = []
    for second in range(seconds):
        end = (second + 1) * SECOND
        planned = (second + 1) * RATE
        issued, observed = bisect_right(sent, end), bisect_right(ack, end)
        rows.append(
            {
                "second": second,
                "plan": planned,
                "sent": issued,
                "callback": observed,
                "notSent": planned - issued,
                "pending": issued - observed,
                "expected": due(mode, second),
            }
        )
    return rows


def main(folder):
    folder.mkdir(parents=True, exist_ok=False)
    tools = SimpleNamespace(kafka=Path(os.environ["GEWU_JOURNAL_KAFKA_LIBS"]).resolve(strict=True))
    with tempfile.TemporaryDirectory() as root:
        env = Environment(Path(root), tools)
        env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        try:
            endpoint, cluster = start_broker(env)
            config = {"bootstrap.servers": endpoint}
            client = AdminClient(config)
            for mode in ("local", "external", "single", "mixed"):
                topic = mode + "-" + env.id
                client.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
                result = (
                    shared(config, topic, mode)
                    if mode in ("local", "external")
                    else measure(config, topic, mode, 10 if mode == "single" else 62)
                )
                result.update(cluster=cluster, worker=None, target=None)
                (folder / (mode + ".json")).write_text(json.dumps(result, indent=2) + "\n", encoding="utf8")
                print(mode, result.get("measured", 50), flush=True)
        finally:
            env.close()


if __name__ == "__main__":
    main(Path(sys.argv[1]))
