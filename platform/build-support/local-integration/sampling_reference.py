"""按冻结报文复算同刻等齐的前两帧和 A 的尝试，不读取运行输出或写回文件。"""

import hashlib
import json
from pathlib import Path

FIXTURES = Path(__file__).resolve().parents[2] / "execution-plan/src/test/resources/sampling/v1"
SOURCE = {"spaceId": "plant-a", "sourceInstanceId": "pumps-1"}
RULE = dict(device=dict(source=SOURCE, deviceId="D001"), subjectId="P001",
            policy="COMPLETE_AT_TIME", requiredPoints=["inlet", "outlet"])
SCOPE = dict(spaceId="plant-a", runScope="joined", version="v1", stageId="pressure", partitionId="p0")


def digest(text):
    return "sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest()


def compact(data, *, sort=True):
    return json.dumps(data, sort_keys=sort, ensure_ascii=False, separators=(",", ":"))


def identity(prefix, domain, fields):
    return prefix + "-" + digest(compact([domain, fields])).removeprefix("sha256:")


def wrapped(value):
    return {"value": value}


def check(name, actual, expected):
    if compact(actual) != compact(expected):
        raise ValueError(f"{name} 差异，期望 {expected}，实际 {actual}")


def verify():
    rows = [json.loads(line) for line in (FIXTURES / "reports.jsonl").read_text("utf-8").splitlines()]
    check("原位置", [r["offset"]["position"] for r in rows],
          ["10", "10", "11", "12", "10", "13", "14", "15", "15"])
    check("重读", [rows[1], rows[4], rows[8]], [rows[0], rows[0], rows[7]])
    check("同值新报", rows[5]["payload"], rows[3]["payload"])

    partition = {key: wrapped(value) for key, value in SCOPE.items()}
    previous = dict(partition=partition, commitSeq=0, nextPosition=20, frameDigest=wrapped(digest("initial")))
    members, offsets = [], []
    for seq, row in enumerate((rows[0], rows[2]), 1):
        point = RULE["requiredPoints"][seq - 1]
        offset = dict(source=SOURCE, partition=0, position=str(seq + 9))
        check("来源", row["offset"], offset)
        check("报文", json.loads(row["payload"]), dict(
            deviceId="D001", timestamp=0, properties={point: 0.30 if seq == 1 else 1.00}))
        offsets.append(offset)
        stream = dict(**SOURCE, streamId=point, streamRevision="1", parserRevision="1")
        position = dict(stream=stream, partition=0, position=offset["position"])
        members.append(dict(position=position, deviceId="D001", timestampMillis="0",
                            points=[point], payloadDigest=digest(row["payload"])))
        event = dict(formatVersion=1, rule=RULE, reports=members)
        group = identity("group", "sample-group-v1", offsets)

        # 分区帧按 v1 声明顺序写出。第一帧的引用只结算状态，补齐才产生结果。
        trigger = dict(sourceInstance=wrapped("pumps-1"), sourcePartition=0, offset=10,
                       itemId=wrapped(group), groupId=wrapped("P001"))
        writer = dict(partition=partition, ownerEpoch=6 + seq, permitId=wrapped(f"permit-{6 + seq}"))
        interval = dict(position=19 + seq, nextPosition=20 + seq, trigger=trigger,
                        inputDigest=wrapped(digest(compact(event))))
        outbox, outputs = [], []
        if seq == 2:
            trigger_id = identity("trigger", "sampling-trigger-v1", ["pumps-1", 0, "10", group, "P001"])
            outputs.append(identity("output", "business-output-v1",
                                    ["plant-a", "joined", "pressure", trigger_id, "out", 0]))
            result = dict(spaceId=wrapped("plant-a"), runScope=wrapped("joined"), nodeId=wrapped("pressure"),
                          trigger=trigger, portId=wrapped("out"), outputOrdinal=0)
            for target, revision in (("A", "7"), ("B", "1")):
                binding = dict(targetId=wrapped(target), bindingVersion=wrapped(revision))
                outbox.append(dict(result=result, target=binding, payloadDigest=wrapped(digest("0.70"))))

        frame = dict(format="partition-commit-v1", writer=writer, predecessor=previous, commitSeq=seq,
                     input=interval, deltaDigest=wrapped(digest(row["payload"])), outbox=outbox)
        checksum = digest(compact(frame, sort=False))
        previous = dict(partition=partition, commitSeq=seq, nextPosition=20 + seq, frameDigest=wrapped(checksum))
        receipt = dict(formatVersion=1, **SCOPE, ownerEpoch=str(6 + seq), commitSeq=str(seq),
                       nextPosition=str(20 + seq), frameDigest=checksum, sampleGroupId=group, outputIds=outputs)
        if seq == 2:
            receipt["triggerId"] = trigger_id
        for kind, expected in (("event", event), ("receipt", receipt)):
            path = FIXTURES / f"{kind}-{seq}.json"
            check(path.name, json.loads(path.read_text("utf-8")), expected)
        print(f"第 {seq} 帧事件、回执一致 {checksum}")

    effect = identity("effect", "delivery-effect-v1", [outputs[0], "A", "7"])
    print(effect)
    for attempt in ("1", "2"):
        print(identity("attempt", "delivery-attempt-v1", [effect, attempt]))


if __name__ == "__main__":
    verify()
