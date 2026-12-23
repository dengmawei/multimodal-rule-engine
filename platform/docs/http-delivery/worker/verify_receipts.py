"""独立复核本目录的 F5 归档。仅使用标准库和已保存样本，不访问网络。"""
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).parent


def load(name):
    return json.loads((ROOT / (name + ".json")).read_text(encoding="utf-8"))


def digest(raw):
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def identity(kind, domain, *items):
    raw = json.dumps([domain, items], separators=(",", ":"))
    return kind + "-" + digest(raw)


def verify(name, expected, operations):
    peer = load("peer-" + name)
    rounds = [r for r in load("rounds")["rounds"] if r["attempt"]["target"]["targetId"]["value"] == name]
    assert [r["method"] for r in peer["requests"]] == operations.split()
    confirmed = set()
    for row, request in zip(rounds, peer["requests"], strict=True):
        attempt = row["attempt"]
        progress = row["status"]["progress"]
        source = progress["delivery"]["result"]["trigger"]
        trigger = identity("trigger", "sampling-trigger-v1", "pumps", 0, str(source["offset"]),
                           source["itemId"]["value"], "G1")
        output = identity("output", "business-output-v1", "plant", "run", "avg", trigger, "out", 0)
        effect = identity("effect", "delivery-effect-v1", output, name, "1")
        assert effect == attempt["effectId"]["value"] == request["effectId"]
        assert request["attemptId"] == identity("attempt", "delivery-attempt-v1", effect, str(attempt["attemptNo"]))
        assert attempt["payloadDigest"]["value"] == request["payloadDigest"]
        assert request["method"] == row["operation"]
        if request["method"] == "PUT":
            assert "sha256:" + digest(request["payload"]) == request["payloadDigest"]
        if progress["state"] == "ACKNOWLEDGED":
            saved = peer["effects"][effect]
            assert effect not in confirmed and saved["attemptId"] == request["attemptId"]
            assert saved["proof"] == dict(targetId=name, effectId=effect, payloadDigest=request["payloadDigest"],
                                          receiptId=progress["receiptId"]["value"])
            assert "sha256:" + digest(saved["payload"]) == request["payloadDigest"]
            confirmed.add(effect)

    assert [e["payload"] for e in peer["effects"].values()] == expected
    assert confirmed == set(peer["effects"])
    assert len(confirmed) == load("backlog")[-1][name]["confirmed"]
    print(name, len(rounds), "requests,", len(confirmed), "confirmed effects")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O to enable evidence checks")
    curve = load("backlog")
    assert [x["A"]["outstanding"] for x in curve] == [2, 1, 2, 0, 0, 0, 0, 0, 0]
    assert [x["B"]["outstanding"] for x in curve] == [2, 2, 2, 2, 2, 1, 2, 0, 0]
    verify("A", ["25", "30", "35", "40"], "PUT PUT PUT PUT")
    verify("B", ["25", "30", "40"], "PUT GET GET GET PUT GET PUT PUT")
    b = load("peer-B")["requests"]
    assert len({r["attemptId"] for r in b[:4]}) == 1
    assert b[4]["effectId"] == b[5]["effectId"] == b[6]["effectId"]
    assert b[4]["attemptId"] == b[5]["attemptId"] != b[6]["attemptId"]
