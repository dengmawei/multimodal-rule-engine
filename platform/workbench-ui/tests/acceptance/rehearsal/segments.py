"""固定 bcbec26c 的 SamplingChannel.Result.summary。只核对段级事实，不拆头推造逐帧时间。"""

import json
import re
from bisect import bisect_left
from collections import defaultdict
from http.client import HTTPException

from ledger import instant, require, segment_offsets, valid_digest


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def digest(value):
    require(isinstance(value, str) and re.fullmatch("sha256:[a-f0-9]{64}", value), "invalid segment digest")
    return value


def segment_path(storage):
    space, run = storage["spaceId"], storage["runId"]
    require(
        all(re.fullmatch("[a-zA-Z0-9._-]+", s) and s not in (".", "..") for s in (space, run)),
        "invalid scope",
    )
    return f"/api/control/spaces/{space}/rules/stage-planner-v1/managed-runs/{run}/channel/segments/"


class Segments:
    def __init__(self, storage, plan, origins, source):
        self.storage = storage
        self.path = segment_path(storage)
        self.version = plan["version"]
        self.cursor = storage["startOffset"]
        self.end = storage["endOffsetExclusive"]
        self.limit = storage["maxRecords"]
        require(
            storage["runId"] == plan["operationId"]
            and storage["planFingerprint"] == digest(plan["planFingerprint"])
            and instant(self.cursor)
            and instant(self.end)
            and self.cursor < self.end
            and instant(self.limit)
            and 1 <= self.limit <= 32
            and instant(storage["sourcePartition"])
            and storage["clusterId"]
            and storage["sourceTopic"],
            "wrong channel approval",
        )
        self.epochs = {(r["stage"], r["partition"]): int(r["epoch"]) for r in origins}
        require(
            len(self.epochs) == len(origins) == len(plan["stages"]) > 0
            and {(r["stageId"], "p0") for r in plan["stages"]} == self.epochs.keys()
            and all(r["partitions"] == 1 for r in plan["stages"])
            and all(r["inheritedSequence"] == "0" for r in origins)
            and all(v > 0 for v in self.epochs.values()),
            "wrong stage grants",
        )
        # 上游独立读回可包括范围外的哨兵。仅批准半开区间内的真实物理位置参与比对。
        offsets = [r["offset"] for r in source]
        require(
            all(instant(i) for i in offsets)
            and offsets == sorted(set(offsets))
            and all(valid_digest(r["sha256"]) for r in source),
            "invalid input evidence",
        )
        self.offsets = [i for i in offsets if self.cursor <= i < self.end]
        self.heads = {}
        self.requests = set()
        self.backlog = 0
        self.sent = {}
        self.attempts = set()
        self.pending = {}
        self.confirmed = set()
        self.history = []
        self.current = None
        self.failed = False

    @property
    def complete(self):
        return not self.failed and self.cursor == self.end and not self.backlog

    def accept(self, number, receipt):
        require(not self.failed, "invalid segment history")
        require(
            not self.complete and type(number) is int and number == len(self.history) + 1,
            "wrong segment number",
        )
        # 收据内有矛盾时，部分已登记的效果不能继续用于下一段。网络失败则仍可查原段。
        self.failed = True
        request = digest(receipt["request"]["value"])
        require(request not in self.requests, "reused segment digest")
        start, observed = receipt["started"], receipt["observed"]
        require(instant(start) and instant(observed) and start <= observed, "segment clock")
        require(
            not self.history or self.history[-1]["receipt"]["observed"] <= start,
            "overlapping segment clocks",
        )
        stop, backlog = receipt["nextOffset"], receipt["unresolved"]
        require(instant(stop) and stop <= self.end and instant(backlog), "outside approval")
        drain = self.backlog > 0
        actual = self.offsets[bisect_left(self.offsets, self.cursor) : bisect_left(self.offsets, stop)]
        segment_offsets(self.cursor, stop, actual, self.limit, drain)

        require(receipt["lanes"] == [], "not a summary")
        heads = {}
        for row in receipt["stages"]:
            head = row["head"]
            part = {k: v["value"] for k, v in head["partition"].items()}
            stage = (part["stageId"], part["partitionId"])
            require(
                stage in self.epochs
                and stage not in heads
                and row.get("evidence") is None
                and part["runScope"] == self.storage["runId"]
                and part["spaceId"] == self.storage["spaceId"]
                and part["version"] == self.version,
                "foreign or duplicate stage",
            )
            seq, position = head["commitSeq"], row["next"]
            digest(head["frameDigest"]["value"])
            require(
                instant(seq)
                and instant(position)
                and instant(head["ownerEpoch"])
                and head["ownerEpoch"] == (self.epochs[stage] if seq else 0)
                and (seq or position == 0),
                "stage origin",
            )
            prior = self.heads.get(stage)
            if prior:
                before = prior["head"]["commitSeq"]
                require(
                    seq >= before
                    and position >= prior["next"]
                    and (
                        row == prior
                        or (
                            not drain and seq > before and head["frameDigest"] != prior["head"]["frameDigest"]
                        )
                    ),
                    "stage prefix changed",
                )
            heads[stage] = row
        require(heads.keys() == self.epochs.keys(), "missing stage")
        values = receipt["values"]
        require(isinstance(values, list) and all(isinstance(v, str) for v in values), "subscription data")
        if self.storage.get("subscriber") is None:
            require(receipt["subscribed"] is None and not values, "unexpected subscription")
        else:
            require(
                instant(receipt["subscribed"]) and receipt["subscribed"] == len(values),
                "segment subscription",
            )

        # 每个目标未知时只能查原尝试。排空段可以发送旧帧尚未领取的责任，但不得生成新帧。
        confirmations = 0
        for op in receipt["effects"]:
            target, effect, attempt = op["target"], op["effect"], op["attempt"]
            token = (target, attempt, digest(op["payloadDigest"]))
            require(
                all(isinstance(s, str) and s for s in (target, effect, attempt))
                and instant(op["elapsedNanos"])
                and op["elapsedNanos"] > 0
                and instant(op["confirmed"])
                and op["confirmed"] <= 1,
                "invalid operation",
            )
            if op["operation"] == "SEND":
                require(
                    target not in self.pending and effect not in self.sent and attempt not in self.attempts,
                    "repeat send or unresolved target",
                )
                self.sent[effect] = token
                self.attempts.add(attempt)
                self.pending[target] = effect
            else:
                require(
                    op["operation"] == "LOOKUP"
                    and self.sent.get(effect) == token
                    and self.pending.get(target) == effect,
                    "not original attempt",
                )
            if op["confirmed"]:
                self.confirmed.add(effect)
                del self.pending[target]
                confirmations += 1
        require(
            backlog >= len(self.pending) and (not drain or self.backlog == backlog + confirmations),
            "backlog mismatch",
        )
        self.history.append(
            {
                "number": number,
                "first": self.cursor,
                "next": stop,
                "offsets": actual,
                "drain": drain,
                "unresolved": backlog,
                "receipt": receipt,
            }
        )
        self.heads = heads
        self.backlog = backlog
        self.cursor = stop
        self.requests.add(request)
        self.failed = False

    def step(self, exchange):
        """一次空 POST。若网络中断，只允许在本对象上继续 GET 当前段。"""
        require(not self.failed, "invalid segment history")
        require(not self.complete, "channel complete")
        number = len(self.history) + 1
        path = self.path + str(number)
        if self.current is None:
            self.current = {"reads": [], "status": None, "reply": None}
            try:
                status, body = exchange(path, b"")
            except (OSError, HTTPException, ValueError):
                status, body = None, None
            self.current.update(status=status, reply=body)
        current = self.current
        if current["status"] == 503:
            require(
                isinstance(current["reply"], dict)
                and current["reply"].get("code") == "WORKER_PREPARATION_RESULT_UNKNOWN",
                "unexpected dispatch failure",
            )
        # 即使提交明确拒绝也只查本段，禁止把旧的同号收据当成本次提交。
        while len(current["reads"]) < 2:
            status, body = exchange(path, None)
            require(status == 200, "segment lookup unavailable")
            current["reads"].append(body)
        first, second = current["reads"]
        require(current["status"] in (None, 200, 499, 502, 503, 504), "segment rejected")
        require(
            canonical(first) == canonical(second)
            and (current["status"] != 200 or canonical(current["reply"]) == canonical(first)),
            "segment readback changed",
        )
        self.accept(number, first)
        self.history[-1].update(postStatus=current["status"], reads=len(current["reads"]))
        self.current = None

    def drive(self, exchange, limit, on_commit):
        for _ in range(limit):
            self.step(exchange)
            on_commit(self.history[-1])
            if self.complete:
                return
        raise ValueError("segment budget exhausted before authorized end")


def terminal(segments, receiver, expected):
    """独立回执按实际顺序核账，重复 GET 保留重数。只证明终局，不估算逐笔生效时间。"""
    require(
        segments.complete and not segments.pending and segments.confirmed == segments.sent.keys(),
        "unsettled channel",
    )
    require(all(s["head"]["commitSeq"] > 0 for s in segments.heads.values()), "inactive probe stage")
    operations = defaultdict(list)
    values = []
    for segment in segments.history:
        receipt = segment["receipt"]
        values.extend(receipt["values"])
        for op in receipt["effects"]:
            operations[op["target"]].append(op)
    require(
        set(operations) == ({"A", "dp"} if segments.storage.get("subscriber") else {"A"}), "wrong targets"
    )
    sends = [r for r in operations["A"] if r["operation"] == "SEND"]
    gets = [r["effect"] for r in operations["A"] if r["operation"] == "LOOKUP"]
    require(
        receiver["gets"] == gets and len(receiver["puts"]) == len(sends) == len(expected), "receiver count"
    )
    for put, op, value in zip(receiver["puts"], sends, expected, strict=True):
        require(
            all(put[k] == op[k] for k in ("effect", "attempt", "payloadDigest")) and put["value"] == value,
            "receiver mismatch",
        )
    if segments.storage.get("subscriber"):
        require(
            [float(v) for v in values] == expected
            and sum(r["operation"] == "SEND" for r in operations["dp"]) == len(expected),
            "wrong point values",
        )
    return {
        "terminalConsistent": True,
        "httpPuts": len(sends),
        "httpGets": len(gets),
        "pointValues": values,
        "nextOffset": segments.cursor,
        "unverified": [
            "stageFrames",
            "issuedAt",
            "committedAt",
            "appliedAt",
            "confirmedAt",
            "cutoff",
            "backlogAge",
            "p99",
        ],
    }
