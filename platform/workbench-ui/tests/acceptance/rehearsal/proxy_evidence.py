"""仅供独占回环预演。业务原号只存按资源路径隔离的摘要，每次网络交换另发随机关联号。"""

import hashlib
import json
import re
import time
import uuid
from contextlib import contextmanager
from pathlib import Path

HEADER = "X-Rehearsal-Id"
TRACE = """log_format rehearsal '$http_x_rehearsal_id $request_id $msec $request_method $status $upstream_status $request_time $upstream_connect_time $upstream_header_time $upstream_response_time';
    access_log logs/exchanges.log rehearsal;"""
ACTIONS = {"PUBLISH", "START", "ACTIVATE", "ROLLBACK", "STOP", "PAUSE", "RESUME"}


def instrument(config):
    # 保持旧路由、日志格式、超时和重试策略不变。关联号只供 Nginx 记账。
    text = config.read_text(encoding="utf8")
    if text.count("access_log logs/routes.log ") != 1 or "proxy_next_upstream off;" not in text:
        raise ValueError("unexpected gateway")
    config.write_text(
        text.replace("access_log logs/routes.log ", TRACE + "\n    access_log logs/routes.log ").replace(
            "proxy_next_upstream off;", 'proxy_next_upstream off;\n    proxy_set_header X-Rehearsal-Id "";'
        ),
        encoding="utf8",
    )


def key(path, request_id):
    return hashlib.sha256((path.split("?")[0] + "\n" + request_id).encode()).hexdigest()


def code(value):
    return value if isinstance(value, str) and re.fullmatch("[A-Z][A-Z0-9_]{1,79}", value) else None


def describe(http, body, intent):
    # 非 JSON、无原号、错误原号和非终局都不能当作写入拒绝。计划拒绝仅针对该次只读校验。
    body = body if isinstance(body, dict) else {}
    reason = code(body.get("reason")) or code(body.get("code"))
    explicit = reason and reason not in ("UNKNOWN", "RESULT_UNKNOWN", "COMMAND_NOT_OBSERVED")
    outcome = "UNKNOWN"
    if intent is None:
        if http in (403, 409) and explicit:
            outcome = "PLAN_REJECTED"
        elif http == 200 and all(body.get(k) for k in ("graphId", "graphRevision", "planFingerprint")):
            outcome = "PLAN_READ"
    elif (
        intent.get("requestId")
        and intent.get("action") in ACTIONS
        and all(body.get(k) == v for k, v in intent.items())
    ):
        if http == 200 and body.get("phase") == "CONFIRMED":
            outcome = "CONFIRMED"
        if http == 200 and body.get("phase") == "REJECTED" and explicit:
            outcome = "REJECTED"
        if http == 202 and body.get("phase") == "PENDING":
            outcome = "PENDING"
    return {"http": http, "code": reason, "outcome": outcome}


def write(file, fields):
    with file.open("x", encoding="utf8") as stream:
        json.dump(fields, stream)


class Trace:
    def __init__(self, output):
        self.folder = Path(output) / "exchanges"
        self.folder.mkdir()
        self.intents = {}

    @contextmanager
    def capture(self, stage, method, path, intent=None):
        clean = path.split("?")[0]
        request_id = ""
        if "/commands" in clean:
            base, suffix = clean.rsplit("/commands", 1)
            clean = base + "/commands"
            if method == "POST":
                request_id = intent["requestId"]
                identity = key(clean, request_id)
                if identity in self.intents:
                    raise ValueError("duplicate command")
                self.intents[identity] = intent
            else:
                request_id = suffix.removeprefix("/")
                intent = self.intents.get(key(clean, request_id), {})
        tag = uuid.uuid4().hex
        start = {
            "stage": stage,
            "action": intent["action"] if intent and intent.get("action") in ACTIONS else None,
            "method": method,
            "key": key(clean, request_id),
            "startMs": time.time_ns() // 1000000,
        }
        write(self.folder / (tag + ".start"), start)
        result = describe(None, None, intent)

        def record(status, raw):
            try:
                body = json.loads(raw)
            except (ValueError, UnicodeError):
                body = None
            result.update(describe(status, body, intent))

        try:
            yield {HEADER: tag}, record
        finally:
            write(self.folder / (tag + ".end"), result | {"endMs": time.time_ns() // 1000000})

    def finish(self, root, deployment=None):
        gateway = root / "gateway/logs/exchanges.log"
        lines = gateway.read_text().splitlines() if gateway.exists() else []
        report = join(self.folder, lines)
        report["round"] = deployment
        write(self.folder.parent / "trace.json", report)
        return report


def join(folder, lines):
    # 缺失和重复记录单列为异常。未收到上游响应时保留空值，不能由原号终局倒填。
    proxy = {}
    for line in lines:
        parts = line.split()
        if not parts or parts[0] == "-":
            continue
        if not re.fullmatch(
            r"[a-f0-9]{32} [a-f0-9]{32} \d+\.\d+ (GET|POST) \d{3} (-|\d{3}) \d+\.\d+( (-|\d+\.\d+)){3}", line
        ):
            raise ValueError("invalid gateway exchange")
        tag, rid, at, method, status, upstream, elapsed, connect, header, service = parts
        proxy.setdefault(tag, []).append(
            {
                "id": rid,
                "end": at,
                "method": method,
                "status": int(status),
                "upstream": None if upstream == "-" else int(upstream),
                "seconds": elapsed,
                "connectSeconds": None if connect == "-" else connect,
                "headerSeconds": None if header == "-" else header,
                "upstreamSeconds": None if service == "-" else service,
            }
        )
    rows = []
    for file in folder.glob("*.start"):
        tag = file.stem
        start = json.loads(file.read_bytes())
        end = file.with_suffix(".end")
        reply = json.loads(end.read_bytes()) if end.exists() else {"outcome": "UNKNOWN", "http": None}
        hops = proxy.pop(tag, [])
        aligned = (
            len(hops) == 1
            and hops[0]["method"] == start["method"]
            and hops[0]["status"] == hops[0]["upstream"] == reply["http"]
        )
        rows.append(start | reply | {"id": tag, "proxy": hops, "aligned": aligned})
    rows.sort(key=lambda r: (r["startMs"], r["id"]))
    commands = []
    for identity in sorted({r["key"] for r in rows if r["method"] == "POST"}):
        group = [r for r in rows if r["key"] == identity]
        submits = [r for r in group if r["method"] == "POST"]
        lookups = [r for r in group if r["method"] == "GET"]
        # HTTP 499 不随业务查证消失。仅一致的明确回执能解除未知，仍独立报告未查到的原号。
        terminal = {(r["outcome"], r["code"]) for r in group if r["outcome"] in ("CONFIRMED", "REJECTED")}
        resolved = len(terminal) == 1 and len(submits) == 1
        outcome, reason = next(iter(terminal)) if resolved else ("UNKNOWN", None)
        commands.append(
            {
                "key": identity,
                "action": submits[0]["action"],
                "submissions": len(submits),
                "lookups": len(lookups),
                "verifiedByLookup": resolved and any(r["outcome"] == outcome for r in lookups),
                "outcome": outcome,
                "code": reason,
                "conflict": len(terminal) > 1,
            }
        )
    return {
        "exchanges": rows,
        "commands": commands,
        "settled": bool(commands) and all(c["outcome"] != "UNKNOWN" for c in commands),
        "unmatched": len(proxy),
        "aligned": bool(rows)
        and not proxy
        and all(r["aligned"] for r in rows)
        and all(c["submissions"] == 1 and not c["conflict"] for c in commands),
    }
