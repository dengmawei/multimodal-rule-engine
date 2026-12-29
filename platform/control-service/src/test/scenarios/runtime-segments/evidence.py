"""只读隔离现场。完整日志和原件限本机 target，切勿作为接口响应或提交到仓库。"""
import json
from hashlib import sha256
from pathlib import Path
import re
import time

from confluent_kafka import Consumer, KafkaError, TopicPartition


def digest(data):
    return "sha256:" + sha256(data).hexdigest()


def capture(root, endpoint, run, path, *, include_handoffs=False):
    topic = "journal-" + run
    if not re.fullmatch(r"127\.0\.0\.1:\d+", endpoint) or not re.fullmatch("[a-f0-9]{12}", run):
        raise ValueError("expected isolated broker")
    if not (root / "kraft" / (topic + "-0") / "partition.metadata").is_file():
        raise ValueError("wrong local volume")
    if not Path(path).resolve().is_relative_to(Path("target").resolve()):
        raise ValueError("private output required")
    reader = Consumer({"bootstrap.servers": endpoint, "group.id": "check-" + run, "enable.auto.commit": False,
                       "allow.auto.create.topics": False, "enable.partition.eof": True,
                       "isolation.level": "read_committed"})
    records, eof = [], {}
    try:
        reader.assign([TopicPartition(topic, index, 0) for index in range(16)])
        deadline = time.monotonic() + 45
        while len(eof) < 16 and time.monotonic() < deadline:
            message = reader.poll(1)
            if message is None:
                continue
            if message.error():
                if message.error().code() != KafkaError._PARTITION_EOF:
                    raise RuntimeError("journal read failed")
                eof[message.partition()] = message.offset()
            else:
                eof.pop(message.partition(), None)
                records.append([message.partition(), message.offset(), *message.timestamp(), message.value().decode()])
        if len(eof) != 16:
            raise RuntimeError("incomplete journal")
    finally:
        reader.close()
    inputs, received = {}, {}
    for part, _, _, _, body in records:
        item = json.loads(body)
        references = [row["inputDigest"] for row in item.get("inputs", [])]
        if include_handoffs:
            references.extend(row["payloadDigest"] for row in item.get("handoffs", []))
        for ref in references:
            if not re.fullmatch("sha256:[a-f0-9]{64}", ref):
                raise ValueError("unexpected input digest")
            file, = (root / "worker-packages").glob("runtime-*/" + ref[7:])
            data = file.read_bytes()
            if digest(data) != ref:
                raise ValueError("input digest mismatch")
            inputs[ref] = data.decode()
    for file in (root / "A").glob("*.effect"):
        received[file.stem] = dict(payload=file.read_bytes().decode(), modifiedNs=file.stat().st_mtime_ns)
    with Path(path).open("x", encoding="utf8") as output:
        json.dump(dict(round=run, records=records, eof=eof, inputs=inputs, received=received), output,
                  ensure_ascii=False)
    print("private journal", len(records), "target files", len(received), flush=True)
