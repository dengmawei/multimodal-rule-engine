"""只读正式分区日志，按原文独立计算成员、身份和目标回执。"""
import base64
import csv
from datetime import datetime
import json
from urllib.parse import urlsplit

import pymysql
from fixture import PLATFORM, check, digest


def journal_connection(resources):
    settings = resources["database"]
    url = urlsplit(settings["jdbc.url"].removeprefix("jdbc:"))
    return pymysql.connect(host=url.hostname, port=url.port, database=url.path[1:], autocommit=True,
                           user=settings["jdbc.username"], password=settings["jdbc.password"])


def read_entries(db, run, after):
    # 仅用于独占验证库。按追加位置读取新确认的日志，避免采样事务长期持有旧快照。
    with db.cursor() as cursor:
        cursor.execute("SELECT entry_no,entry_body FROM point_partition_entry WHERE operation_id=%s AND entry_no>%s "
                       "ORDER BY entry_no", (run, after))
        entries = []
        for number, body in cursor.fetchall():
            check(number == after + len(entries) + 1, "journal gap")
            entries.append(json.loads(body))
        return entries


def journal(resources, run):
    with journal_connection(resources) as db:
        return read_entries(db, run, 0)


def identity(prefix, domain, *fields):
    # 公共契约使用十进制字符串承载 long，分区和输出序号为 int。
    wire = json.dumps([domain, fields], separators=(",", ":")).encode()
    return prefix + "-" + digest(wire)


def account(proof, record, candidate, latest):
    offset = record["offset"]
    raw = record["raw"].encode()
    data = json.loads(raw)
    asset = {"D1": "P101", "D2": "P102"}[data["deviceId"]]
    now = data["timestamp"]
    latest[asset] = dict(time=now, value=data["properties"]["de"])
    members = {pump: row | dict(age=now-row["time"]) for pump, row in latest.items()}
    valid = len(members) == 2 and all(0 <= row["age"] < 15000 for row in members.values())
    mean = sum(row["value"] for row in members.values()) / 2 if valid else None

    frame, update = candidate["frame"], candidate["update"]
    partition = frame["writer"]["partition"]
    source = proof["sourceInstance"]
    trigger = frame["input"]["trigger"]
    event = identity("trigger", "sampling-trigger-v1", source, 0, str(offset), "de", "G1")
    check(frame["commitSeq"] == offset+1 and frame["input"] == update["input"]
          and frame["input"]["position"] == offset and frame["input"]["nextPosition"] == offset+1
          and frame["input"]["inputDigest"]["value"] == "sha256:" + digest(raw)
          and base64.b64decode(update["source"]) == raw and partition["version"]["value"] == "V3"
          and partition["runScope"]["value"] == proof["operation"], "input bytes or partition mismatch")
    check(trigger == dict(sourceInstance=dict(value=source), sourcePartition=0, offset=offset,
                          itemId=dict(value="de"), groupId=dict(value="G1")), "wrong trigger")
    delta_bytes = base64.b64decode(update["delta"], validate=True)
    check(frame["deltaDigest"]["value"] == "sha256:" + digest(delta_bytes), "wrong delta digest")
    delta = json.loads(delta_bytes)
    check(delta == dict(partition=0, position=offset, asset=dict(value=asset), **latest[asset]), "bad contribution")
    outputs = update["outputs"]
    check(frame["outbox"] == [o["delivery"] for o in outputs] and len(outputs) == int(valid), "wrong output count")
    record.update(eventId=event, members=members, meanC=mean, commitSeq=frame["commitSeq"])
    if not valid:
        return None

    payload = base64.b64decode(outputs[0]["payload"])
    delivery = outputs[0]["delivery"]
    payload_digest = "sha256:" + digest(payload)
    expected_result = dict(spaceId=partition["spaceId"], runScope=partition["runScope"], nodeId=partition["stageId"],
                           trigger=trigger, portId=dict(value="out"), outputOrdinal=0)
    check(json.loads(payload) == dict(groupId="G1", meanC=mean) and delivery["payloadDigest"]["value"] == payload_digest
          and delivery["result"] == expected_result
          and delivery["target"] == dict(targetId=dict(value="A"), bindingVersion=dict(value="7")), "mean or target mismatch")
    output = identity("output", "business-output-v1", proof["snapshot"]["ref"]["spaceId"], proof["operation"],
                      partition["stageId"]["value"], event, "out", 0)
    effect = identity("effect", "delivery-effect-v1", output, "A", "7")
    attempt = identity("attempt", "delivery-attempt-v1", effect, "1")
    receipt = "receipt-" + digest(f"A\n{effect}\n{payload_digest}".encode())
    record["delivery"] = dict(outputId=output, effectId=effect, attemptId=attempt, payloadDigest=payload_digest,
                              receiptId=receipt, state="ACKNOWLEDGED", bindingVersion="7", targetId="A")
    return payload


def reconcile_entries(proof, folder=None):
    """在线从独立进程读取实效，离线仅核对归档内容与冻结基准。"""
    entries = proof["entries"]
    frames = [entry["candidate"] for entry in entries if entry.get("candidate")]
    changes = [entry["delivery"] for entry in entries if entry.get("delivery")]
    if folder:
        applied = (folder / "applied.log").read_text().splitlines()
        puts = (folder / "put-requests.log").read_text().splitlines()
        check(len(applied) == len(set(applied)) == len(puts) and {p.stem for p in folder.glob("*.effect")} == set(applied),
              "extra target effects")
        writes = []
        for event, line in zip(applied, puts, strict=True):
            effect, attempt = line.split()
            check(event == effect, "PUT order differs from target")
            writes.append(dict(effectId=effect, attemptId=attempt, payload=(folder / (effect + ".effect")).read_bytes().decode()))
        proof["receiver"] = writes

    writes = proof["receiver"]
    latest, index = {}, 0
    # 同一持有者下逐帧校验前驱，避免用另一轮内容相同的回执拼接本轮观测。
    grant, = [entry["grant"] for entry in entries if entry["grant"]]
    previous = grant["inherited"]["frameDigest"]["value"]
    frame_digests = []
    for pos, (source, candidate) in enumerate(zip(proof["records"], frames, strict=True)):
        record = {key: source[key] for key in ("alias", "partition", "offset", "raw")}
        check(record["partition"] == 0 and record["offset"] == pos, "wrong source offset")
        payload = account(proof, record, candidate, latest)
        frame = candidate["frame"]
        check(frame["writer"] == grant["permit"] and frame["predecessor"]["frameDigest"]["value"] == previous,
              "broken commit chain")
        previous = "sha256:" + digest(json.dumps(frame, separators=(",", ":")).encode())
        frame_digests.append(previous)
        if folder:
            source.update(record)
        check(source == record, "derived record mismatch")
        if payload is None:
            continue
        delivery = record["delivery"]
        effect, attempt = delivery["effectId"], delivery["attemptId"]
        check(index < len(writes) and writes[index] == dict(effectId=effect, attemptId=attempt, payload=payload.decode()),
              "target write mismatch")
        begin, end = changes[2*index:2*index+2]
        responsibility, = frame["outbox"]
        expected_attempt = dict(target=responsibility["target"], effectId=dict(value=effect),
                                payloadDigest=responsibility["payloadDigest"], attemptNo=1)
        expected_receipt = dict(target=responsibility["target"], effectId=dict(value=effect),
                                payloadDigest=responsibility["payloadDigest"], receiptId=dict(value=delivery["receiptId"]))
        check(begin["reply"] is None and end["reply"]["finding"] == "APPLIED"
              and end["attempt"] == begin["attempt"] == expected_attempt
              and end["reply"]["receipt"] == expected_receipt, "wrong acknowledgement")
        index += 1
    check(len(changes) == 2*index and index == len(writes), "extra or missing effects")
    return frame_digests


def reconcile(proof, folder=None):
    frame_digests = reconcile_entries(proof, folder)
    baseline(proof)
    for row in proof["observations"]:
        record = proof["records"][int(row["sources"][0]["offset"])]
        last = next(r for r in reversed(proof["records"][:record["commitSeq"]]) if r.get("delivery"))
        check(row["eventId"] == record["eventId"] and row["deliveries"] == [last["delivery"]]
              and row["frames"][0]["frameDigest"] == frame_digests[record["offset"]], "observation mismatch")
        check(row["cause"] == ("MISSING" if record["meanC"] is None else "NONE"), "wrong diagnosis")
        check(sorted(m["assetId"] for m in row["members"]) == ["P101", "P102"], "member mismatch")
        for member in row["members"]:
            expected = record["members"][member["assetId"]]
            instant = datetime.fromisoformat(member["lastValidAt"])
            check(round(instant.timestamp()*1000) == expected["time"]
                  and member["state"] == ("VALID" if expected["age"] < 15000 else "EXPIRED"), "member mismatch")


def baseline(proof):
    samples = PLATFORM / "build-verification/src/test/resources/group-temperature/v1"
    with (samples / "expected.csv").open(encoding="utf-8") as fp:
        steps = [s for s in csv.DictReader(fp) if s["branch"] == proof["branch"] and s["outcome"] != "REPLAY"]
    raw = (samples / "readings.jsonl").read_bytes().splitlines()
    aliases = json.loads((samples / "scenarios.json").read_bytes())["positionByLine"]
    for record, step in zip(proof["records"], steps, strict=True):
        expected = step["newEffects_C"]
        check(record["alias"] == int(step["position"]) and record["raw"].encode() == raw[aliases.index(record["alias"])]
              and record["meanC"] == (None if expected == "-" else float(expected.removeprefix("A="))), "baseline mismatch")
    if proof["branch"] == "replay":
        first, second = proof["records"][3:5]
        retry = proof["replay"]
        check(retry["original"] == first["eventId"] and retry["response"]["outcome"] == "COMMITTED"
              and retry["input"] == {k: first[k] for k in ("alias", "partition", "offset", "raw")}
              and retry["response"]["requested"]["frameDigest"]["value"] == proof["observations"][2]["frames"][0]["frameDigest"],
              "wrong replay receipt")
        check(first["eventId"] != second["eventId"] and all(first["delivery"][key] != second["delivery"][key]
              for key in ("outputId", "effectId", "attemptId", "receiptId")), "new sampling identity reused")


def verify_archive(folder):
    """对齐浏览器与独占库记录。只读取脱敏归档，不连接存储或服务。"""
    proof = json.loads((folder / "results.json").read_bytes())
    form = json.loads((folder / "commission.json").read_bytes())
    registration = json.loads((folder / "register.json").read_bytes())
    check(registration["first"] == registration["repeat"]
          and registration["first"]["stream"] == proof["snapshot"]["stream"]
          and registration["conflict"]["code"] == "ACQUISITION_POINT_CONFLICT", "registration mismatch")
    trial = form["trial"]
    check(proof["branch"] == folder.name and form["graph"] == trial["graphId"] == proof["graph"]
          and trial["snapshotDigest"] == proof["snapshot"]["ref"]["contentDigest"]
          and trial["planFingerprint"] == proof["fingerprint"] == form["START"]["run"]["planFingerprint"]
          and form["PUBLISH"]["instance"] == "IDLE" and form["START"]["operationId"] == proof["operation"],
          "release mismatch")
    check([s["raw"] for s in trial["steps"]] == [r["raw"] for r in proof["records"][:4]]
          and [s["meanC"] for s in trial["steps"]] == [None, 25, 30, 35], "unexpected trial")
    nodes = form["draft"]["nodes"]
    ports = [(edge["from"]["portId"], edge["to"]["portId"]) for edge in form["draft"]["edges"]]
    check(ports == [("reading", "sample"), ("members", "collection"), ("average", "result")], "wrong ports")
    check([command["action"] for command in form["commands"]] == ["PUBLISH", "START"]
          and all(c["planFingerprint"] == proof["fingerprint"] and c["phase"] == "CONFIRMED" for c in form["commands"])
          and form["commands"][-1]["effectiveOperation"] == proof["operation"], "wrong command")
    check(len(nodes) == len(form["packages"]) == 4, "wrong node count")
    for item in form["packages"]:
        node, = [n for n in nodes if n["operatorType"] == item["operatorType"]]
        check(item["selection"] == "LISTED" and item["state"] == "AVAILABLE"
              and item["packageDigest"] == node["packageDigest"] and item["catalogGeneration"] == node["catalogGeneration"],
              "package reference mismatch")
    check([row["sources"][0]["offset"] for row in proof["observations"]] ==
          (["1", "2", "3", "3", "4"] if folder.name == "replay" else [str(i) for i in range(1, len(proof["records"]))]),
          "incomplete observations")
    for row in proof["observations"]:
        check(row["operationId"] == proof["operation"] and row["graphId"] == proof["graph"]
              and row["sources"][0]["sourceInstance"] == proof["sourceInstance"]
              and {n["nodeId"] for n in row["nodes"]} == {n["nodeId"] for n in nodes}, "wrong run or nodes")
    reconcile(proof)
    return proof


if __name__ == "__main__":
    import sys
    from pathlib import Path

    root = Path(sys.argv[1])
    proofs = [verify_archive(root / branch) for branch in ("normal", "replay", "beforeExpiry", "expiryRefill")]
    for key in ("sourceInstance", "topic", "operation", "graph"):
        check(len({proof[key] for proof in proofs}) == len(proofs), "shared " + key)
    for proof in proofs:
        print(proof["branch"], [json.loads(row["payload"])["meanC"] for row in proof["receiver"]])
