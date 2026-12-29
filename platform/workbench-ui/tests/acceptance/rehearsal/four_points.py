"""两分钟样本的四点原报适配。只读已冻结的登记和多角色快照，不替平台发许可。"""

import hashlib
import json
import re
from decimal import Decimal

from ledger import index, instant, require

FORMAT = "device-properties-v1"
ROLES = ("inlet", "outlet", "temperature", "power")
NUMBER = {"kind": "primitive", "data": "FLOAT64"}


def registration_digest(registration):
    encoded = json.dumps(registration, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    return hashlib.sha256(encoded).hexdigest()


def mapping(source, registration, assets):
    """用快照中每个业务角色逐点回查登记。样本设备号、线上设备号、点码和 JSON 路径各自独立。"""
    require(source["registrationSha256"] == registration_digest(registration), "registration changed")
    require(
        source["wireFormat"] == FORMAT
        and instant(source["anchorMs"])
        and 10**12 <= source["anchorMs"] < 10**13,
        "explicit epoch millisecond anchor required",
    )
    stream, snapshot = registration["stream"], registration["snapshot"]
    ref = {
        k: source[k] for k in ("spaceId", "sourceInstanceId", "streamId", "streamRevision", "parserRevision")
    }
    require(
        all(isinstance(v, str) and v.strip() for v in ref.values())
        and stream["ref"] == ref
        and registration["topic"] == source["topic"]
        and stream["formatVersion"] == 1,
        "registration scope",
    )
    content, pin = snapshot["content"], snapshot["ref"]
    members = set(assets["members"])
    require(
        snapshot["formatVersion"] == 2
        and pin["spaceId"] == source["spaceId"]
        and pin["contentDigest"] == source["snapshotDigest"]
        and pin["groupId"] == source["groupId"]
        and pin["revision"] == source.get("snapshotRevision", source["groupRevision"])
        and all(isinstance(pin[k], str) and pin[k].strip() for k in ("groupId", "revision"))
        and registration["unit"] == assets["unit"]
        and content["streams"] == [stream]
        and content["members"].keys() == members
        and all(m["memberRole"] == "pump" for m in content["members"].values())
        and content["bindings"].keys() == members,
        "snapshot scope",
    )
    fields = index(stream["fields"], ("fieldPath",), "field")
    index(stream["fields"], ("pointCode",), "point code")
    index(content["componentRoles"].values(), ("templatePointId",), "template point")
    devices = index(registration["devices"], ("deviceId",), "device")
    roles = registration["roles"]
    require(
        set(roles) == set(ROLES)
        and len(set(roles.values())) == len(ROLES)
        and content["componentRoles"].keys() == set(roles.values())
        and len(fields) == 4
        and len(devices) == 2,
        "four roles and two devices required",
    )
    result, used, acquisition, business = {}, set(), set(), set()
    for member in members:
        bindings = content["bindings"][member]
        require(bindings.keys() == set(roles.values()), "incomplete pump mapping")
        names, paths = set(), {}
        for role in ROLES:
            name = roles[role]
            binding = bindings[name]
            template, point = content["componentRoles"][name], binding["point"]
            device, path = point["deviceId"], point["fieldPath"]
            field = fields.get((path,))
            require(
                binding["stream"] == ref
                and field
                and re.fullmatch(r"properties\.[^.\s]+", path)
                and field["type"] == template["type"] == NUMBER
                and field["unit"] == template["unit"] == assets["units"][role]
                and field["pointCode"] == template["pointCode"]
                and template["templatePointId"]
                and point["bindingRevision"],
                "point mapping or unit",
            )
            require((device,) in devices and device and isinstance(device, str), "unregistered device")
            registered = index(devices[device,]["points"], ("fieldPath",), "device point")
            aid, bid = point["acquisitionPointId"], point["businessPointId"]
            require(
                registered.keys() == fields.keys()
                and registered[path,]["acquisitionPointId"] == aid
                and aid
                and aid not in acquisition
                and bid
                and bid not in business,
                "unbound or duplicate point",
            )
            acquisition.add(aid)
            business.add(bid)
            names.add(device)
            paths[role] = path.split(".", 1)[1]
        require(
            len(names) == 1 and not names.intersection(used) and len(set(paths.values())) == 4,
            "mixed devices or paths",
        )
        used.update(names)
        result[member] = (names.pop(), paths)
    return result


def encode(source, bindings, actions, records):
    """输出按冻结 order 排列的投料计划。物理位点、追加时刻、签发证明只能由独立取证端提供。"""
    require(
        source["referenceSha256"] == hashlib.sha256(b"".join(records)).hexdigest(),
        "wrong frozen reference batch",
    )
    plan = []
    raw_samples = iter(records)
    for action in actions:
        stamp = source["anchorMs"] + action["at"] * 1000
        if action["action"] != "sample":
            plan.append(action | {"atMs": stamp, "issued": False})
            continue
        original = next(raw_samples)
        require(original == json.dumps(action, separators=(",", ":")).encode(), "reference sample mismatch")
        device, paths = bindings[action["object"]]
        sample_ms = source["anchorMs"] + action["sample"] * 1000
        props = {paths[r]: float(action["fields"][r]) for r in ROLES}
        # 保持 sampling_services.encode 的字段顺序、UTF-8 和紧凑数字，不将核账字段塞进原报。
        wire = {"deviceId": device, "timestamp": sample_ms, "properties": props}
        raw = json.dumps(wire, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
        plan.append(
            {
                "action": "sample",
                "atMs": stamp,
                "order": action["order"],
                "id": action["id"],
                "position": list(action["position"]),
                "sampleDevice": action["device"],
                "object": action["object"],
                "deviceId": device,
                "sampleMs": sample_ms,
                "v2Sha256": hashlib.sha256(original).hexdigest(),
                "sha256": hashlib.sha256(raw.encode()).hexdigest(),
                "raw": raw,
            }
        )
    require(next(raw_samples, None) is None and len(records) == 50, "input denominator")
    return plan


def check_readback(action, expected, read, binding):
    """先对物理字节再按绑定解码数值，保留独立 LogAppendTime。绝不按末端位点生成原报。"""
    raw = read["raw"]
    require(hashlib.sha256(raw.encode()).hexdigest() == expected["sha256"], "wrong wire bytes")
    value = json.loads(raw, parse_float=Decimal)
    device, paths = binding
    require(
        value["deviceId"] == device
        and value["timestamp"] == expected["sampleMs"]
        and set(value["properties"]) == set(paths.values())
        and all(value["properties"][paths[k]] == Decimal(action["fields"][k]) for k in ROLES),
        "decoded sample mismatch",
    )
    require(
        read["timestampType"] == "LogAppendTime"
        and instant(read["appendMs"])
        and read["appendMs"] >= expected["sampleMs"],
        "broker append clock",
    )
    return {k: v for k, v in expected.items() if k not in ("raw", "atMs", "action")} | {
        "appendMs": read["appendMs"]
    }
