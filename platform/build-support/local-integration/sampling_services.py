"""在独立正式进程中从真实采样草稿取回发布计划，再由控制服务按原请求签收。"""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import tempfile
import time
import zipfile

from confluent_kafka import Producer
from confluent_kafka.admin import AdminClient, NewTopic
from acquisition import start_control, start_package
from fixture import Environment, HOST, PLATFORM, check, digest, properties, secret, stop, write
from graph_points import install_archives
from messaging import start_broker, topic_instance
from point_transfer import receivers
from point_workbench import worker_host
from proxy import identities
from registry import Registry
from storage import mysql

CAPS = ["PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1", "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1"]
PROFILE = dict(capacity=dict(partitions=1, computeConcurrency=2, commitConcurrency=2, partitionBytes=1048576,
                             partitionTimers=64, memberBytes=65536, memberTimers=4),
               formats=[dict(kind="MAP", codec="public-value-json", version="1")],
               resourceClasses=["default", "standard"], atomicRecovery=True)


def encode(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


class ApiFailure(AssertionError):
    def __init__(self, path, status, code):
        self.status = status
        self.code = code if re.fullmatch("[A-Z_]+", code) else ""
        super().__init__(f"{path} HTTP {status} {self.code}")


def call(number, token, path, data=None, status=200):
    client = http.client.HTTPConnection(HOST, number, timeout=240)
    try:
        body = None if data is None else b"" if data == b"" else encode(data).encode()
        client.request("GET" if data is None else "POST", path, body,
                       {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        reply = client.getresponse()
        body = json.loads(reply.read())
        code = str(body.get("code", "")) if isinstance(body, dict) else ""
        if reply.status != status:
            raise ApiFailure(path, reply.status, code)
        return body
    finally:
        client.close()


def packages():
    examples = PLATFORM / "operator-examples"
    files = [examples / f"field-calculation/target/packages/{name}-2.0.0.zip"
             for name in ("asset-input", "same-asset", "field-arithmetic")]
    types = ["asset.input", "asset.associate", "field.arithmetic", "gewu.result.publish"]
    if REALTIME:
        files[1:] = [examples / f"member-aggregation/target/packages/{name}-2.0.0.zip"
                     for name in ("relation-group", "set-statistics")]
        types[1:3] = ["relation.group", "collection.statistics"]
    files.append(examples / "result-output/target/result-output.zip")
    for path, expected in zip(files, types):
        with zipfile.ZipFile(path) as z:
            manifest = json.loads(z.read("manifest.json"))
        check(manifest["operatorType"] == expected, "operator type mismatch")
        data = path.read_bytes()
        yield "sha256:" + digest(data), manifest, data


def assets(api, tokens, topic, space):
    base = "/api/control/spaces/" + space
    acq = base + "/acquisition"
    stream = json.loads((PLATFORM / "contract-json/src/test/resources/source-catalog/v1/local/stream.json").read_bytes())
    source = call(api, tokens["writer"], acq + "/source?topic=" + topic)
    stream["ref"].update(spaceId=space, sourceInstanceId=source["sourceInstanceId"])
    if REALTIME:
        stream["ref"]["streamId"] = "temperature"
        stream["fields"] = [dict(fieldPath="properties.temp", pointCode="temp", unit="℃",
                                 type=dict(kind="primitive", data="FLOAT64"))]
    devices = [dict(deviceId="D" + m, points=[dict(fieldPath="properties." + r, acquisitionPointId="D" + m + "." + r)
                                             for r in ROLES]) for m in MEMBERS]
    call(api, tokens["writer"], acq + "/registrations", dict(topic=topic, stream=stream, devices=devices))

    def model(path, data=None):
        return call(api, tokens["reviewer"], base + "/assets" + path, data)

    # 先在资产目录登记无来源的输出点，再冻结输入。发布期间新建点会推进机组修订，旧审批必须失效。
    declared = ROLES if REALTIME else ROLES + ["dp"]
    model("/templates", dict(id="pump", name="Pump", expectedRevision="0", points=[
        dict(name=r, templatePointId="pump." + r, pointCode=r, **SPEC) for r in declared]))
    names = ["P" + m for m in MEMBERS]
    for m in MEMBERS:
        name, device = "P" + m, "D" + m
        model("/assets", dict(id=name, name=name, expectedRevision="0", templateId="pump", templateRevision="1",
                              points=[dict(templatePointId="pump." + r, businessPointId=name + "." + r)
                                      for r in declared]))
        for i, role in enumerate(ROLES):
            model("/bindings", dict(id=name, expectedRevision=str(i + 1), businessPointId=name + "." + role,
                                    stream=stream["ref"], acquisitionPointId=device + "." + role, deviceId=device,
                                    fieldPath="properties." + role))
    model("/groups", dict(id="G1", expectedRevision="0", members=names))
    ref = model("/model-snapshots", dict(id="G1", expectedRevision="1", revision="1", memberRole="pump",
                                        roles={r: "pump." + r for r in ROLES}))
    directory = model("")
    group, = directory["groups"]
    check(group["groupId"] == ref["groupId"] and sorted(group["members"]) == names, "group drift")
    snapshot = model("/groups/G1/snapshot?revision=1&contentDigest=" + ref["contentDigest"])
    check(snapshot["ref"]["contentDigest"] == ref["contentDigest"], "wrong frozen content")
    return directory["directoryRevision"], snapshot["ref"]


def targets(space):
    if REALTIME:
        return [dict(spaceId=space, objectId="G1", bindingRevision="7", kind="HTTP", id="A",
                     memberIds=["G1"], fields={"value": SPEC})]
    targets = [dict(spaceId=space, objectId="G1", bindingRevision="7", kind=kind, id=key,
                    memberIds=["P101"], fields={"value": SPEC}) for key, kind in (("A", "HTTP"), ("dp", "POINT"))]
    inputs = [dict(point=dict(assetId="P101", businessPointId="P101." + r), kind="VALUE", role=r) for r in ROLES]
    targets[1]["pointScope"] = dict(pointCode="dp", members=[dict(assetId="P101", businessPointId="P101.dp",
                                                               inputs=inputs)])
    return targets


def profile(space, ref, pins, targets):
    patterns = json.loads((PLATFORM / "workbench-service/src/main/resources/graph/scenario-forms.json").read_bytes())
    bindings = []

    def approve(plugin, role, config, snapshot=None):
        key = pins[plugin]["packageDigest"]
        row = dict(spaceId=space, packageDigest=key, configJson=encode(config), role=role)
        if role != "OPERATOR":
            row.update(connectorProfile="sampling", connectorDescriptorDigest=key)
        if snapshot:
            row.update(samplingSnapshot={k: snapshot[k] for k in ("groupId", "revision", "contentDigest")})
        bindings.append(row)

    for node in patterns[SCENARIO]:
        source = node["operatorType"] == "asset.input"
        config = node["config"] | (dict(snapshot="G1") if source else {})
        approve(node["operatorType"], "SOURCE" if source else "OPERATOR", config, ref if source or REALTIME else None)
    for row in targets:
        approve("gewu.result.publish", "SINK", dict(sourceNode=OUTPUT, sourcePort="row", structure="ROW",
                ruleVersion="V1", target=row["id"], kind=row["kind"], bindingRevision="7", publish="EVERY_RESULT",
                fields=[dict(source=FIELD, name="value", spec=SPEC)]))
    return dict(profile="sampling", ordering=["ordered"], time=["sampling"],
                publication=["append", "EVERY_RESULT", "ON_CHANGE", "PERIODIC"],
                resourceClasses=["default", "standard"], exchange={"KEY_BY": ["ordered"], "FORWARD": ["ordered"]},
                bindings=bindings, contextRevision="1", keyEncodings=["text"],
                stateFormats=[dict(kind="MAP", codecId="public-value-json", version="1")])


def reviewed_graph(draft, edit, graph):
    # 许可绑定服务保存的规范字节。先核对原图、参数和编辑意图，不能对未经复核的新修订签发。
    from decimal import Decimal

    def decode(raw):
        return json.loads(raw, parse_float=Decimal, parse_int=Decimal)

    def decoded(raw):
        value = decode(raw)
        for node in value["nodes"]:
            node["configJson"] = decode(node["configJson"])
        return value

    def same(a, b):
        if type(a) is not type(b):
            return False
        if isinstance(a, dict):
            return a.keys() == b.keys() and all(same(a[k], b[k]) for k in a)
        if isinstance(a, list):
            return len(a) == len(b) and all(same(x, y) for x, y in zip(a, b))
        return a == b

    check(draft["graphId"] == graph and draft["revision"] == "1" and draft["title"] == edit["title"]
          and same(decoded(draft["graphJson"]), decoded(edit["graphJson"]))
          and same(decode(draft["editorStateJson"]), decode(edit["editorStateJson"])), "unreviewed revision")
    return "sha256:" + digest(draft["graphJson"].encode())


def interrupted_parent(page, space, plan, revision):
    # 撤权关联只读父摘要。父生命周期和受管计算分属两个决定，禁止套用其他版本或沿用旧帧。
    check(page["fresh"] and page["spaceId"] == space, "parent outside observation scope")
    rows = [r for r in page["items"] if r["operationId"] == plan["operationId"]]
    check(len(rows) == 1, "wrong parent count")
    row = rows[0]
    check(all(row[k] == plan[k] for k in ("graphId", "graphRevision", "version", "planFingerprint"))
          and row["runScope"] == plan["operationId"] and row["instance"] == "RUNNING"
          and row["controlRevision"] == "2", "parent revision changed")
    check(row["calculation"] == "INTERRUPTED" and row["cause"] == "MANAGED_INTERRUPTED"
          and row["managedRevision"] == revision == "2" and row["actions"] == ["STOP"]
          and not row.get("stageCurve") and not row.get("eventExpired") and not row["frames"]
          and not row["history"], "interrupted parent retains stale data")
    return row


def modes(tools):
    # FE26 等既有调用只传 managed。启用数据通道必须明确选择，不能由签发模式推断。
    channel = getattr(tools, "channel", False) is True
    return getattr(tools, "managed", False) is True or channel, channel


def exercise(env):
    managed, channel = modes(env.tools)
    alarm = SCENARIO == "ALARM"
    meter = SCENARIO == "METER"
    event = alarm or meter or SCENARIO == "WINDOW"
    caps, limits = CAPS, PROFILE
    if event:
        import window_services as windows
        caps = windows.CAPS
        limits = PROFILE | dict(formats=[dict(kind="VALUE", codec="public-value-json", version="1")],
                                capacity=PROFILE["capacity"] | dict(partitionTimers=256, memberTimers=64))
    if alarm:
        import alarm_services as alarms
        caps = alarms.CAPS
        limits = limits | dict(formats=limits["formats"] + PROFILE["formats"])
    if meter:
        import meter_services as meters
        meters.initialize(getattr(env.tools, "timely_meter", False))
        caps = meters.CAPS
        limits = limits | dict(formats=limits["formats"] + PROFILE["formats"])
    db, asset = mysql(env, acquisition=True)
    if channel and getattr(env.tools, "redis", None):
        from storage import cache
        cache(env)
    endpoint, cluster = start_broker(env)
    topic = SCENARIO.lower() + "-" + env.id
    admin = AdminClient({"bootstrap.servers": endpoint})
    source_settings = {"message.timestamp.type": "LogAppendTime"} if channel else {}
    admin.create_topics([NewTopic(topic, 2, 1, config=source_settings)])[topic].result(30)
    space = "space-" + digest(b"5:local3:lab")
    registry = Registry(env)
    identity, tokens = identities(env, acquisition=True, admission=True)
    archives = list(meters.packages() if meter else alarms.packages() if alarm else windows.packages() if event else packages())
    env.tools.trusted_archives = archives
    package, settings, files = start_package(env, registry, db, space, identity)
    installed = install_archives(package, tokens["editor"], space, archives)
    pins = {row["operatorType"]: installed[row["packageId"]] for _, row, _ in archives}
    env.record("installed", packages=pins)

    worker_key, bridge = secret(), secret()
    extra, creds = ("", {}) if event else receivers(env, [("A", "7", 1 if channel else 0)])
    control_connections = {}
    archive = None
    backup = {}
    if channel and getattr(env.tools, "clickhouse_port", None):
        from managed_services import RawProbe
        source = "kafka." + cluster + "." + topic_instance(env, topic)
        archive = RawProbe(env, env.tools.clickhouse_port, space, source, endpoint, topic)
        backup = archive.config
        extra += "gewu.acquisition.backup-worker-id=pressure-worker\n"
    worker_connections = {}
    channel_config = ""
    if channel:
        control_connections = {"worker.timeout-millis": 60000,
                               "sample.result-fields": meters.FIELDS if meter else alarms.FIELDS if alarm
                               else "payload.mean" if event else "payload.value"}
        # 仅隔离验收显式批准整报角色和结果字段，仍需独立样本权限。
        if not event and getattr(env.tools, "stage_capture", False) is True:
            control_connections["sample.result-fields"] = ",".join(
                ["entityKey", "eventTime", "payload.value", "payload." + FIELD]
                + ["payload." + role for role in ROLES])
        journal = "journal-" + env.id
        admin.create_topics([NewTopic(journal, 16, 1, config={
            "cleanup.policy": "delete", "retention.ms": "-1", "retention.bytes": "-1"})])[journal].result(30)
        journal_id = topic_instance(env, journal)
        peer = "[]" if event else extra.split("gewu.run-start.point-targets=")[1].splitlines()[0].strip()
        worker_connections = creds | {"channel.kafka-file": properties(
            env.root / "runtime-broker.properties", {"security.protocol": "PLAINTEXT"}).as_posix()}
        channel_config = f"""gewu.worker-runtime.channel-enabled=true
gewu.worker-runtime.bootstrap-servers={endpoint}
gewu.worker-runtime.http-targets={peer}
"""
    workspace = env.root / "worker-packages"
    workspace.mkdir()
    runtime = properties(env.root / "worker.properties", {
        "worker.id": "pressure-worker", "control.token": worker_key, "packages.token": tokens["worker"],
        "workspace.directory": workspace.as_posix(), "command.capacity": 1,
        "sample.profile-file": (PLATFORM / "config-examples/control-sample-admission.json.example").as_posix()}
        | worker_connections)
    worker_limits = """gewu.worker-runtime.enabled=true
gewu.worker-runtime.control-service-id=control-service
gewu.worker-runtime.slots=8
gewu.worker-runtime.state-bytes=16777216
gewu.worker-runtime.timers=2048
gewu.worker-runtime.recovery-bytes=16777216
""" if managed else ""
    _, worker = registry.service("worker", channel_config + worker_limits + """gewu.worker-preparation.enabled=true
gewu.worker-preparation.package-service-id=package-service
gewu.worker-preparation.point-capabilities=""" + ",".join(caps) + "\n",
                                 {"gewu.worker-preparation.runtime-file": runtime.as_posix()} | backup)
    identity = worker_host(worker, worker_key)
    check(set(identity["capabilities"]) == set(caps) and identity["availableSlots"] == 1, "wrong host")
    api = start_control(env, registry, db, space, endpoint, topic, tokens,
                        extra + f"""gewu.run-start.worker-enabled=true
gewu.run-start.point-lifecycle-enabled=true
gewu.run-start.point-execution-owner=worker
gewu.run-start.sampling-runtime-profile={encode(limits)}
gewu.run-start.point-worker-grant={space}/pressure-worker/{identity["identity"]["sdkDigest"]}
""", {"workbench.token": bridge, "worker.token": worker_key, "worker.origin": f"http://{HOST}:{worker}",
      "request.timeout-millis": 60000} | creds | control_connections)
    control_process = env.children[-1]
    if event:
        rows = []
        snapshot = meters.register(api, tokens, space, topic, True) if meter else windows.prepare_assets(
            env, api, space, tokens, topic, asset)
        ref = snapshot["ref"]
        name = "gewu-counter-source" if meter else "group-temperature-snapshot" if alarm else "window-reading"
        source, clock = windows.authorization(api, tokens, snapshot, space, installed[name],
                                              "reading" if meter else "temperature")
        if alarm or meter:
            source["connectorDigest"] = ref["contentDigest"]
            clock.update(progress="VERIFIED_MARKER", reliableCutoff=meter, capabilities=caps)
        settings += f"gewu.graph-workbench.{SCENARIO.lower()}-source-grants=" + encode([source]) + "\n"
        settings += "gewu.graph-workbench.scenario-time-grants=" + encode([clock]) + "\n"
        env.record("snapshot", groupRevision=source["groupRevision"], ref=ref)
    else:
        directory, ref = assets(api, tokens, topic, space)
        env.record("snapshot", directoryRevision=directory, ref=ref)
        rows = targets(space)
        write(Path(files["gewu.graph-workbench.profile-file"]), encode(profile(space, ref, pins, rows)))
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    process, wb = registry.service("workbench", settings + f"""gewu.t02.proxy-enabled=true
gewu.t05.proxy-enabled=true
gewu.t05.package-service-mode=discovery
gewu.t05.package-service-id=package-service
gewu.graph-workbench.planning-budget-millis=75000
gewu.graph-workbench.output-targets={encode(rows)}
gewu.run-preparation.enabled=true
""", files | {"gewu.t02.proxy-file": proxy.as_posix(), "gewu.run-preparation.control-token": bridge})

    def work(path, data=None, status=200):
        return call(wb, tokens["reviewer"], "/api/workbench/spaces/" + space + path, data, status)

    graph = work("/graphs", dict(requestId="create", title=SCENARIO), 201)["graphId"]
    path = "/graphs/" + graph
    selection = dict(kind=SCENARIO, groupId="G1", roles={r: r for r in ROLES}, scopeId=None, scopeVersion=None,
                     snapshotDigest=ref["contentDigest"])
    if event:
        selection.update(groupId=ref["groupId"], roles={"temperature": "de"}, snapshotDigest=None)
    if meter:
        selection.update(roles={"reading": "reading"}, scopeId="workshop", scopeVersion="1")
    form = work(path + "/scenario-forms", dict(selection=selection, saveId="save", expectedRevision="0",
                title=SCENARIO, template=None, packages={k: v for k, v in pins.items() if k not in
                    ("gewu.result.publish", "gewu.industrial.window-reading",
                     "gewu.industrial.group-temperature-snapshot", "gewu.industrial.counter-source")}))
    check(not form["diagnostics"], "form " + str([d["code"] for d in form["diagnostics"]]))
    edit = form["edit"]
    if meter:
        meters.configure(edit)
    editor = json.loads(edit["editorStateJson"])
    if not event:
        editor["scenarioPlan"].update(targets=[dict(id=row["id"], bindingRevision="7") for row in rows], editSequence=1)
        editor["publicationPanel"] = dict(nodeId=OUTPUT, portId="row", selections=[
            dict(target=row["id"], revision="7", mode="EVERY_RESULT", fields={"value": FIELD},
                 stage="FINAL_ONLY", compare=[], periodMillis=0, repeat=False) for row in rows])
        edit["editorStateJson"] = encode(editor)
    preview = work(path + "/plan-preview", edit)
    check(preview["scenario"]["status"] == "PRECHECKED" and preview["analysis"]["status"] == "PARTIAL",
          "preview " + str([d["code"] for d in preview["analysis"]["diagnostics"]]))
    saved = work(path + "/saves", edit)
    check(saved["phase"] == "COMMITTED" and saved["resultRevision"] == "1" and saved["analysisState"] == "PARTIAL"
          and work("/graph-save-requests/save") == saved, "original not preserved")
    before = work(path)
    release = path + "/revisions/1/scenario-publication"
    approval = SCENARIO.lower() if event else "sampling"
    check(work(release, status=403)["code"] == approval.upper() + "_PUBLICATION_DENIED", "missing authorization")
    env.record("draft", graph=graph, revision="1", status="PARTIAL", unapproved=403)
    # 批准精确主体、快照与图修订。只在独占 Nacos 当前分组发布，重启原工作台读取。
    grant = dict(tenantId="local", orgId="lab", spaceId=space, actorId="reviewer", graphId=graph, graphRevision="1",
                 bindingDigest=editor["scenarioPlan"]["bindingDigest"], snapshotDigest=ref["contentDigest"],
                 expiresAtMillis=int(time.time()*1000) + 900000)
    if event:
        grant.update(graphDigest=reviewed_graph(before, edit, graph))
    else:
        grant.update(packageDigest=pins["gewu.result.publish"]["packageDigest"],
                     generation=int(pins["gewu.result.publish"]["catalogGeneration"]), directoryRevision=directory,
                     createAssets={})
    stop(process)
    params = dict(dataId="workbench-service.properties", group=registry.group)
    content = registry.configs[params["dataId"]] + f"gewu.graph-workbench.{approval}-publications=" + encode([grant]) + "\n"
    check(registry.api("cs/configs", "POST", **params, content=content, type="properties") == b"true", "grant")
    registry.wait_config(params, content)
    env.start("workbench-service", process.args, wb, cwd=env.root / "workbench-service")
    registry.registered("workbench-service", wb)
    command = work(release)
    check(command["graphId"] == graph and command["graphRevision"] == "1" and work(path) == before, "draft drift")
    env.record("compiled", **command)
    route = "/api/control/spaces/" + space + "/point-rules/" + graph

    def control(suffix, data=None):
        return call(api, tokens["reviewer"], route + suffix, data)

    for n, (action, state) in enumerate([("PUBLISH", "IDLE"), ("START", "RUNNING")]):
        key = action.lower()
        result = control("/commands", command | dict(action=action, requestId=key, controlRevision=str(n)))
        original = control("/commands/" + key)
        check(result == original, "lost original receipt")
        env.record(key, phase=result["phase"], instance=result["instance"], reason=result["reason"],
                   revision=result["revision"])
        check(result["phase"] == "CONFIRMED" and result["instance"] == state, "command refused")
    check(work(path) == before, "start changed draft")
    current = control("")
    check(current["instance"] == "RUNNING" and current["run"]["planFingerprint"] == command["planFingerprint"]
          and current["operationId"] == result["effectiveOperation"], "current run mismatch")
    env.record("activation", scenario=SCENARIO, operationId=current["operationId"], version=current["run"]["version"],
               dispatchConfirmed=not event, deliveryVerified=False)
    plan = control("/runtime-plan")
    check(plan["operationId"] == current["operationId"] and plan["version"] == current["run"]["version"]
          and all(plan[k] == command[k] for k in command)
          and len(plan["stages"]) == (4 if meter else 5 if alarm else 3 + len(rows))
          and all(s["partitions"] == 1 and s["keys"] >= 1 for s in plan["stages"]), "admission drift")
    env.record("runtimePlan", **plan)
    if not managed:
        return

    # 授权对象必须是刚刚在控制库落定的真实运行号，不能配置通配符。
    rules = ("managed-meter-reports-v1" if meter else "managed-group-alarm-v1" if alarm
             else "managed-window-timely-v1" if event else "stage-planner-v1")
    operation = current["operationId"]
    policy = dict(tenantId="local", orgId="lab", spaceId=space, serviceActor="control",
                  actorId="reviewer", ruleId=rules, runId=operation, operations=["START", "REVOKE"],
                  expiresAtMillis=int(time.time() * 1000) + 600000)
    stop(control_process)
    params = dict(dataId="control-service.properties", group=registry.group)
    content = registry.configs[params["dataId"]] + f"""gewu.managed-runs.enabled=true
gewu.managed-runs.sampling-enabled=true
gewu.managed-runs.grants={encode([policy])}
"""
    if channel:
        storage = dict(spaceId=space, runId=operation, planFingerprint=plan["planFingerprint"],
                       clusterId=cluster, sourceTopic=topic, sourcePartition=0, startOffset=0,
                       journalTopic=journal, journalId=journal_id, validMillis=40000 if alarm else 15000,
                       subscriber=None if REALTIME or event else "observer-" + env.id,
                       maxRecords=meters.record_count() if meter else 15 if alarm else 4 if REALTIME or event else 2, reserveBytes=16777216)
        content += "gewu.managed-runs.sampling-channels=" + encode([storage]) + "\n"
        if meter:
            approval = meters.markers(env, endpoint, storage, topic_instance(env, topic), snapshot, policy)
            content += "gewu.managed-runs.meter-progress=" + encode([approval]) + "\n"
        elif alarm:
            approval = alarms.markers(env, endpoint, storage, topic_instance(env, topic), snapshot, policy)
            content += "gewu.managed-runs.alarm-markers=" + encode([approval]) + "\n"
        elif event:
            # 先核实 Kafka 的真实前缀，再按设备签发截止。第四笔在签发后写入，不能改写已定稿结果。
            writer = Producer({"bootstrap.servers": endpoint})
            offsets = []

            def append(device, at, value):
                # 目录声明了双端温度。必须发送完整原报，未绑定的非驱动端不应混入均值。
                raw = encode(dict(deviceId=device, timestamp=at, properties=dict(de=value, nde=18.0)))
                writer.produce(topic, raw.encode(), partition=0,
                               on_delivery=lambda error, record: offsets.append(-1 if error else record.offset()))
                check(writer.flush(10) == 0, "uncommitted reading")

            append("D1", 0, 10.)
            append("D2", 0, 40.)
            append("D1", 9000, 30.)
            check(offsets == [0, 1, 2], "unverified prefix")
            issued = int(time.time()*1000)
            marks = [dict(member=m, nextOffset=3, throughMillis=10000, plannedMillis=issued,
                          proofId="cutoff-" + env.id + "-" + m) for m in snapshot["members"]]
            cut = dict(spaceId=space, operationId=operation, fingerprint=plan["planFingerprint"],
                       sourceTopicId=topic_instance(env, topic), nextOffset=4, marks=marks,
                       expiresAtMillis=policy["expiresAtMillis"])
            content += "gewu.managed-runs.event-cutoffs=" + encode([cut]) + "\n"
    check(registry.api("cs/configs", "POST", **params, content=content, type="properties") == b"true", "policy")
    registry.wait_config(params, content)
    env.start("control-service", control_process.args, api, cwd=env.root / "control-service")
    registry.registered("control-service", api)
    check(control("/runtime-plan") == plan, "plan changed after restart")
    route = "/api/control/spaces/" + space + "/rules/" + rules + "/managed-runs/" + operation
    intent = dict(revision="0", operation="START", confirmed=True, version=plan["version"],
                  fingerprint=plan["compiledFingerprint"])
    path = "/commands/prepare"
    try:
        signed = control(path, intent)
    except Exception:
        try:
            prior = control(path)
            env.record("prepareFailure", original=prior["result"], revision=control("")["revision"])
        except AssertionError:
            missing = call(api, tokens["reviewer"], route + path, status=404)
            check(missing["code"] == "COMMAND_NOT_OBSERVED", "unverified original")
            env.record("prepareFailure", original=missing["code"])
        raise
    observed = control(path)
    if signed["result"] != "START" or signed != observed:
        env.record("prepareFailure", original=observed["result"], same=signed == observed,
                   revision=control("")["revision"])
    check(signed == observed and signed["result"] == "START", "not signed")
    view = control("")
    check(view["revision"] == "1" and view["activeVersion"] == plan["version"] and not view["interrupted"]
          and view["origins"] == signed["atDecision"]["origins"]
          and {row["stage"] for row in view["origins"]} == {row["stageId"] for row in plan["stages"]}
          and all(row["partition"] == "p0" and row["inheritedSequence"] == "0"
                  and int(row["epoch"]) > 0 for row in view["origins"]), "unexpected grant")
    env.record("signed", **signed)
    if not channel:
        return

    def read_parent():
        if getattr(env.tools, "parent_summary", False) is not True:
            return
        current = control("")
        check(current["interrupted"] and control(path) == signed, "revocation changed original")
        page = call(api, tokens["reviewer"], "/api/control/spaces/" + space + "/runs")
        parent = interrupted_parent(page, space, plan, current["revision"])
        env.record("parent", **parent)

    if event:
        if meter:
            meters.audit(env, control, api, space, tokens, operation, signed, view)
        elif alarm:
            alarms.audit(env, control, api, space, tokens, operation, signed, view)
        else:
            append("D1", 5000, 20.)
            check(offsets == [0, 1, 2, 3], "unverified late position")
            windows.audit(env, control, api, space, tokens, operation, signed, view, marks)
        read_parent()
        return

    # 目标已持久化第一笔 PUT，但主动丢弃回复，允许按原尝试 GET 查证。
    folder = env.root / "A"
    (folder / "lookup-resumed").touch()
    writer = Producer({"bootstrap.servers": endpoint})
    offsets = []
    payloads = []
    expected = [25.0, 30.0, 35.0] if REALTIME else [.7, .8]
    readings = [("101", 0, 10.), ("102", 0, 40.), ("101", 5000, 20.), ("101", 9000, 30.)] if REALTIME else [
        ("101", 0, 1.2), ("101", 100, 1.3)]
    begin = int(time.time()*1000)
    for member, elapsed, value in readings:
        time.sleep(max(0, (begin + elapsed) / 1000 - time.time()))
        values = {"temp": value} if REALTIME else {"inlet": 0.5, "outlet": value}
        raw = encode(dict(deviceId="D" + member, timestamp=begin + elapsed, properties=values))
        payloads.append(raw.encode())
        writer.produce(topic, raw.encode(), partition=0,
                       on_delivery=lambda error, record: offsets.append(-1 if error else record.offset()))
        check(writer.flush(10) == 0, "uncommitted source")
        time.sleep(.1)
    check(offsets == list(range(len(readings))), "source positions")
    try:
        observed = control("/channel", b"")
    except Exception:
        original = control(path)
        env.record("channelFailure", original=original["result"], revision=control("")["revision"],
                   effects=len(list(folder.glob("*.effect"))))
        raise
    env.record("channel", **observed)
    check(control("/channel") == observed and control(path) == signed, "channel query mismatch")
    check(observed["unresolved"] == 0 and observed["nextOffset"] == len(readings)
          and len(observed["stages"]) == len(rows)+3
          and all(int(s["head"]["commitSeq"]) > 0 and s.get("evidence") is None for s in observed["stages"]),
          "incomplete computation")
    progress_path = "/api/control/spaces/" + space + "/runs/" + operation + "/progress"
    progress = call(api, tokens["reviewer"], progress_path)
    stages = [row["progress"] for row in progress["items"]]
    check(len(stages) == len(observed["stages"]) and not progress["hasMore"] and not progress["truncated"]
          and {row["compute"]["stageId"]: int(row["compute"]["committed"]) for row in stages} ==
              {s["head"]["partition"]["stageId"]["value"]: int(s["head"]["commitSeq"]) for s in observed["stages"]}
          and all(row["compute"].get("unresolved") is None for row in stages), "stage readback")
    check({t["targetId"]: t["confirmed"] for row in stages for t in row["targets"]} ==
          {target["id"]: len(expected) for target in rows}, "target projection")
    env.record("progress", **progress)
    positions = [lane for row in stages if row.get("source") for lane in row["source"]["lanes"]]
    check(positions and all(lane["partition"] == 0 and int(lane["next"]) == len(readings) for lane in positions),
          "ingress position missing")
    attempts = []
    for row in stages:
        for receipt in row["window"]["attempts"]:
            original = receipt["original"]
            probe = (progress_path.removesuffix("/progress") + "/targets/{targetId}/bindings/{bindingRevision}"
                     "/effects/{effectId}/attempts/{attemptId}").format(**original)
            message = call(api, tokens["reviewer"], probe)
            check(message["kind"] == "attemptReceipt" and message["data"]["original"] == original
                  and message["data"]["receipt"] == "CONFIRMED", "attempt projection mismatch")
            attempts.append(message["data"])
    check(len(attempts) == len(rows), "target original missing")
    env.record("attempts", receipts=attempts)
    if backup:
        def source_observation():
            return call(api, tokens["reviewer"], "/api/control/spaces/" + space + "/acquisition/source?topic=" + topic)
        archive.verify(env, source_observation, payloads)
        check(all(row["backup"]["observation"]["state"] == "ENABLED" and
                  row["backup"]["observation"]["committedAt"] is not None for row in stages), "missing backup")
    effects = observed["effects"]
    sends = [row for row in effects if row["target"] == "A" and row["operation"] == "SEND"]
    lookup, = [row for row in effects if row["operation"] == "LOOKUP"]
    put = (folder / "put-requests.log").read_text().splitlines()
    check(put == [row["effect"] + " " + row["attempt"] for row in sends] and len(put) == len(expected),
          "PUT mismatch")
    check((folder / "lookup-requests.log").read_text().splitlines() == [sends[0]["effect"]]
          and lookup["attempt"] == sends[0]["attempt"] and lookup["effect"] == sends[0]["effect"]
          and lookup["confirmed"] == 1 and sends[0]["confirmed"] == 0, "original lookup mismatch")
    actual = []
    for row in sends:
        payload = (folder / (row["effect"] + ".effect")).read_bytes()
        check("sha256:" + digest(payload) == row["payloadDigest"], "target payload mismatch")
        actual.append(json.loads(payload)["fields"]["value"])
    check(actual == expected, "target values mismatch")
    if not REALTIME:
        check(observed["subscribed"] == 2 and list(map(float, observed["values"])) == expected
              and [r["confirmed"] for r in effects if r["target"] == "dp"] == [1, 1], "subscription mismatch")
    env.record("verified", values=actual, httpPuts=len(put), originalGets=1, sourceOffsets=offsets,
               subscribed=observed["subscribed"])
    stop_path = "/commands/revoke"
    decision = control(stop_path, dict(revision=view["revision"], operation="REVOKE",
                                      version=None, fingerprint=None, confirmed=True))
    check(control(stop_path) == decision and decision["result"] == "INTERRUPTED"
          and control("")["interrupted"] and control(path) == signed, "original decision changed on revoke")
    refused = call(api, tokens["reviewer"], route + "/channel", b"", status=409)
    check(refused["code"] in ("RUN_PREPARATION_REQUIRED", "RUN_PREPARATION_EXPIRED")
          and (folder / "put-requests.log").read_text().splitlines() == put, "revoked channel wrote again")
    env.record("revoked", result=decision["result"], blocked=refused["code"], original=signed["result"])
    read_parent()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in ("mysql", "nacos", "minio", "kafka", "report"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--scenario", choices=["PRESSURE", "REALTIME", "WINDOW", "ALARM", "METER"], default="PRESSURE")
    parser.add_argument("--managed", action="store_true")
    parser.add_argument("--channel", action="store_true")
    parser.add_argument("--parent-summary", action="store_true", help="撤权后核对同图、同版、同运行的父摘要")
    parser.add_argument("--timely-meter", action="store_true", help="单独核对新建全天班的实际到期结算")
    parser.add_argument("--redis", type=Path)
    parser.add_argument("--clickhouse-port", type=int, choices=range(1024, 65536), metavar="PRIVATE_PORT")
    args = parser.parse_args()
    SCENARIO = args.scenario
    if args.parent_summary and not args.channel:
        parser.error("--parent-summary requires --channel")
    if args.timely_meter and SCENARIO != "METER":
        parser.error("--timely-meter requires --scenario METER")
    if SCENARIO in ("WINDOW", "ALARM", "METER") and (not args.channel or args.clickhouse_port):
        parser.error(f"{SCENARIO} requires --channel without --clickhouse-port")
    REALTIME = SCENARIO == "REALTIME"
    MEMBERS = ["101", "102"] if REALTIME else ["101"]
    ROLES = ["temp"] if REALTIME else ["inlet", "outlet"]
    SPEC = dict(type="FLOAT64", unit="℃" if REALTIME else "MPa")
    OUTPUT, FIELD = ("stats", "mean") if REALTIME else ("calc", "dp")
    args.case = "commission"
    args.run_materials = True
    args.graph_minio = args.minio
    with tempfile.TemporaryDirectory(dir=Path(os.environ["LOCALAPPDATA"]) / "Temp") as root:
        env = Environment(Path(root), args)
        env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        try:
            exercise(env)
        except Exception:
            for log in env.root.glob("*.log"):
                contents = log.read_text(encoding="utf-8", errors="ignore")
                for stop_reason in re.findall(
                        r"(?:SAMPLING|EVENT)_CHANNEL_STOPPED [\w$]+ (?:io\.gewu\.platform\.[\w.$]+\([\w.:]+\)|transport)",
                        contents):
                    print(stop_reason, flush=True)
                failures = re.findall(r"\b[\w.]+(?:Exception|Error)\b|\b[A-Z]+(?:_[A-Z]+){2,}\b",
                                      contents)
                if failures:
                    print(log.stem, list(dict.fromkeys(failures))[-12:], flush=True)
            raise
        finally:
            env.close()
        args.report.write_text(json.dumps(env.facts, indent=2) + "\n", encoding="utf-8")
