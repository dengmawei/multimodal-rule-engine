"""独占源的冻结约束和离线复核。受控输入目录、持久化回读和物理来源分别验。"""

from four_points import NUMBER
from ledger import index, instant, require

PROFILE = "isolated-source-v1"
REALTIME = "realtime-source-v1"
MODES = {"local": "local", "hybrid": "external"}
ROLES = {"inlet": "inlet", "outlet": "outlet", "temperature": "temp", "power": "power"}
UNITS = {"inlet": "MPa", "outlet": "MPa", "temp": "℃", "power": "kW"}
MEMBERS = ("P101", "P102")
MAX_LAG_MS = 1000
MAX_DRIFT_MS = 100


def declaration(mode, origin):
    """独立和混合沿用各自的解析修订，二者只共享业务点语义。"""
    local = mode == "local"
    ref = {k: origin[k] for k in ("spaceId", "sourceInstanceId")}
    ref.update(streamId="pump-four-points", streamRevision="1", parserRevision="1" if local else "2")
    paths = list(UNITS) if local else ["p_in", "p_out", "de", "kw"]
    fields = [
        {"fieldPath": "properties." + path, "pointCode": code, "type": NUMBER, "unit": unit}
        for (code, unit), path in zip(UNITS.items(), paths, strict=True)
    ]
    devices = []
    for name in ("D101", "D102") if local else ("gateway-1", "gateway-2"):
        points = [
            {"fieldPath": f["fieldPath"], "acquisitionPointId": name + "." + f["pointCode"]} for f in fields
        ]
        devices.append({"deviceId": name, "points": points})
    return {
        "topic": origin["topic"],
        "stream": {"formatVersion": 1, "ref": ref, "fields": fields},
        "devices": devices,
    }


def templates():
    return [
        {"templatePointId": "pump." + code, "name": code, "pointCode": code, "type": "FLOAT64", "unit": unit}
        for code, unit in UNITS.items()
    ]


def bindings(body):
    for member, device in zip(MEMBERS, body["devices"], strict=True):
        for revision, (code, point) in enumerate(zip(UNITS, device["points"], strict=True), 1):
            yield dict(
                id=member,
                expectedRevision=str(revision),
                businessPointId=member + "." + code,
                stream=body["stream"]["ref"],
                deviceId=device["deviceId"],
                **point,
            )


def check_catalog(source, registration, evidence):
    """核对独立 GET 取得的物理来源、精确登记、当前目录和精确快照，拒绝只提供登记回显。"""
    body = declaration(source["directoryMode"], source)
    stream, devices = body["stream"], body["devices"]
    catalog, directory = evidence["catalog"], evidence["directory"]
    require(
        evidence["origin"]
        == {k: source[k] for k in ("clusterId", "topic", "topicId", "sourceInstanceId")}
        | {"partitions": [0, 1]},
        "wrong source instance",
    )
    expected = [dict(deviceId=d["deviceId"], **p) for d in devices for p in d["points"]]
    require(
        catalog["nextAfter"] is None
        and catalog["stream"] == stream
        and index(catalog["points"], ("acquisitionPointId",), "catalog")
        == index(expected, ("acquisitionPointId",), "expected points"),
        "catalog drift",
    )
    snapshot = evidence["snapshot"]
    require(
        source["snapshotRevision"] == "1"
        and registration == body | {"unit": "U01", "roles": ROLES, "snapshot": snapshot}
        and snapshot["ref"]
        == {
            "spaceId": source["spaceId"],
            "groupId": "G1",
            "revision": "1",
            "contentDigest": source["snapshotDigest"],
        },
        "snapshot drift",
    )
    (group,) = directory["groups"]
    (template,) = directory["templates"]
    require(
        directory["spaceId"] == source["spaceId"]
        and directory["writable"] is False
        and directory["directoryRevision"] == source["directoryRevision"]
        and source["directoryRevision"].isdigit()
        and int(source["directoryRevision"]) > 0
        and group["groupId"] == "G1"
        and group["revision"] == source["groupRevision"] == "1"
        and sorted(group["members"]) == list(MEMBERS)
        and template["templateId"] == "pump"
        and template["revision"] == "1"
        and directory["inheritedRevisions"] == {"P101": "1", "P102": "1"}
        and index(template["points"], ("templatePointId",), "template")
        == index(templates(), ("templatePointId",), "expected templates"),
        "asset revision or template",
    )
    assets = index(directory["assets"], ("assetId",), "assets")
    require(
        len(assets) == 2
        and all(
            a["revision"] == "5" and a["templateId"] == "pump" and len(a["points"]) == 4
            for a in assets.values()
        ),
        "asset revision",
    )
    for binding in bindings(body):
        member = binding["id"]
        code = binding["businessPointId"].split(".")[1]
        actual = index(assets[member,]["points"], ("pointCode",), "business point")[code,]
        point = {k: binding[k] for k in ("deviceId", "fieldPath", "acquisitionPointId")}
        point["bindingRevision"] = "1"
        require(
            actual["binding"] == point | {"stream": stream["ref"]}
            and actual["businessPointId"] == binding["businessPointId"]
            and actual["templatePointId"] == "pump." + code
            and actual["type"] == "FLOAT64"
            and actual["unit"] == UNITS[code]
            and snapshot["content"]["bindings"][member][code]
            == {"stream": stream["ref"], "point": point | {"businessPointId": binding["businessPointId"]}},
            "live binding mismatch",
        )


def clock_step(origin, last, stamp):
    require(
        all(instant(n) for n in stamp)
        and len(stamp) == 2
        and stamp[0] >= last[0]
        and stamp[1] >= last[1]
        and abs((stamp[0] - origin[0]) * 1_000_000 - (stamp[1] - origin[1])) <= MAX_DRIFT_MS * 1_000_000,
        "clock order or drift",
    )


def check_clocks(source, samples, capture):
    """同机回环交叉核对墙钟、单调钟和 broker 追加。时钟异常不能调锚或补交。"""
    origin = capture["originClock"]
    last = origin

    def advance(stamp):
        nonlocal last
        clock_step(origin, last, stamp)
        last = stamp

    advance(origin)
    if source["captureProtocol"] == PROFILE:
        require(source["anchorMs"] == (origin[0] + 64999) // 60000 * 60000, "anchor changed")
        require("armed" not in capture, "unexpected realtime clock")
    advance(capture["frozen"])
    if source["captureProtocol"] == REALTIME:
        advance(capture["armed"])
        advance(capture["launch"])
        require(
            last[1] - origin[1] < (source["anchorMs"] - origin[0]) * 1_000_000
            and capture["events"][0]["send"][0] < capture["validityThroughMs"] + 15000,
            "launch deadline",
        )
    require(last[0] < source["anchorMs"], "late freeze")
    for sample, event in zip(samples, capture["events"], strict=True):
        advance(event["send"])
        require(
            event["order"] == sample["order"]
            and event["topic"] == source["topic"]
            and event["partition"] == source["partition"]
            and event["offset"] == sample["offset"]
            and event["sha256"] == sample["sha256"]
            and event["timestampType"] == "LogAppendTime"
            and event["appendMs"] == sample["appendMs"]
            and 0 <= last[0] - sample["sampleMs"] <= MAX_LAG_MS
            and last[1] - origin[1] >= (sample["sampleMs"] - origin[0]) * 1_000_000
            and last[0] <= event["appendMs"] <= event["ack"][0],
            "send/append/ack mismatch",
        )
        advance(event["ack"])
    advance(capture["readStart"])
    advance(capture["eof"])
    advance(capture["closed"])


def audit(read, manifest, samples, plan):
    source = manifest["source"]
    mode = source["directoryMode"]
    capture = read("capture")
    require(
        source["captureProtocol"] in (PROFILE, REALTIME)
        and MODES[mode] == manifest["mode"]
        and read("plan") == plan
        and [e["raw"] for e in capture["events"]]
        == [a["raw"] for a in plan["actions"] if a["action"] == "sample"]
        and capture["sourceKey"] == plan["sourceKey"]
        and read("readback")["eof"] == [source["topic"], 0, 50]
        and (source["partition"], source["startOffset"], source["endOffsetExclusive"]) == (0, 0, 50)
        and [s["offset"] for s in samples] == list(range(50)),
        "isolated source scope",
    )
    registration = read("registration")
    mapped = capture["mapping"]
    reads = [] if mode == "local" else [[1, 200], [2, 503], [2, 503], [1, 200], [2, 200], [3, 200]]
    require(
        mapped
        == {
            "mode": mode,
            "sourceInstanceId": source["sourceInstanceId"],
            "version": "7",
            "devices": registration["devices"],
            "reads": reads,
        }
        and capture["registered"] == {"stream": registration["stream"], "devices": registration["devices"]}
        and capture["ref"] == registration["snapshot"]["ref"],
        "mapping or registration receipt",
    )
    realtime = source["captureProtocol"] == REALTIME
    if realtime:
        from wire_realtime import check_gate

        check_gate(read, capture, plan)
    require(capture["before"] == capture["after"], "directory drift")
    check_catalog(source, registration, capture["before"])
    for key, end in (("empty", 0), ("final", 50)):
        require(
            capture[key]
            == {
                "clusterId": source["clusterId"],
                "topicId": source["topicId"],
                "watermarks": [[0, end], [0, 0]],
            },
            "broker identity or boundary",
        )
    check_clocks(source, samples, capture)
    check_proxy(source, reads, capture["proxy"], 2 if realtime else 1)


def check_proxy(source, reads, actual, rechecks):
    path = "/api/control/spaces/" + source["spaceId"]
    peer = f"/v1/spaces/{source['spaceId']}/sources/{source['sourceInstanceId']}/catalog"
    pages = [["GET", peer, str(status), str(status)] for _, status in reads]
    lookup = [
        ["GET", path + url, "200", "200"]
        for url in (
            "/acquisition/source",
            "/acquisition/catalog",
            "/assets",
            "/assets/groups/G1/model-snapshot",
        )
    ]
    changes = ["/acquisition/registrations"] + [
        "/assets/" + name
        for name in ["templates", "assets", "assets", *(["bindings"] * 8), "groups", "model-snapshots"]
    ]
    writes = [["POST", path + url, "200", "200"] for url in changes]
    expected = pages + lookup[:1] + writes + lookup[1:] + lookup * rechecks
    require(actual == expected, "incomplete proxy trace")
