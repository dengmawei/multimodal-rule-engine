"""独立核对归档的输入、请求、回执和可选的实测包目录。无需连接服务。"""
from hashlib import sha256
import json
from pathlib import Path
import sys


def digest(body):
    return "sha256:" + sha256(body).hexdigest()


def check(condition, description):
    if not condition:
        raise ValueError(description)


def verify(lines, packages=None):
    rows = [line for line in lines if line.startswith("offset=")]
    check(len(rows) == 4, "输入条数不符")
    values = {}
    expected = []
    for offset, line in enumerate(rows):
        prefix, raw = line.split(" ", 1)
        check(prefix == f"offset={offset}", "输入位置不连续")
        row = json.loads(raw)
        now = row["timestamp"]
        values[row["deviceId"]] = (now, row["properties"]["de"])
        if set(values) == {"D1", "D2"} and all(0 <= now - t < 15000 for t, _ in values.values()):
            expected.append(sum(v for _, v in values.values()) / 2)
    check(expected == [25, 30, 35], "原文未产生预期均值")

    requests, effects = map(json.loads, lines[-2:])
    check([r["method"] for r in requests] == ["PUT", "PUT", "GET", "PUT"], "请求顺序或数量不符")
    lost, query = requests[1:3]
    check(lost["fault"] == "LOST" and not query["payload"], "未复现回执丢失查证")
    for field in ("effectId", "attemptId", "payloadDigest"):
        check(lost[field] == query[field], f"查证未沿用 {field}")

    writes = [r for r in requests if r["method"] == "PUT"]
    check(len(effects) == len({r["effectId"] for r in writes}) == 3, "效果数不符")
    receipts = set()
    for request, mean in zip(writes, expected, strict=True):
        key = request["effectId"]
        saved = effects[key]
        proof = saved["proof"]
        check(proof["effectId"] == key and proof["targetId"] == "A", "回执归属不符")
        check(saved["attemptId"] == request["attemptId"], "生效尝试不符")
        check(saved["payload"] == request["payload"], "实收原文不符")
        check(json.loads(saved["payload"]) == {"groupId": "G1", "meanC": mean}, "均值或机组不符")
        check(digest(saved["payload"].encode()) == proof["payloadDigest"] == request["payloadDigest"], "摘要不符")
        receipts.add(proof["receiptId"])
    check(len(receipts) == 3, "回执重复")
    loaded = dict(line.split()[1:] for line in lines if line.startswith("loaded "))
    check(set(loaded) == {name + "-1.0.0.zip" for name in
                         ("point-input", "member-association", "set-mean", "result-output")}, "包清单不符")
    if packages:
        for name, fingerprint in loaded.items():
            check(digest((packages / name).read_bytes()) == fingerprint, f"{name} 字节不符")
    print(f"G1 {expected} / A PUT=3 GET=1 effects=3 receipts=3 / ZIP verified={bool(packages)}")


if __name__ == "__main__":
    verify(Path(__file__).with_name("temperature-worker.txt").read_text(encoding="utf-8").splitlines(),
           Path(sys.argv[1]) if len(sys.argv) > 1 else None)
