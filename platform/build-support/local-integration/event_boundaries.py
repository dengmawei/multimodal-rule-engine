"""用本轮目录和实际业务包定位告警、计量缺少事件进度的准入边界。绝不生成运行或截止证明。"""
import json
import zipfile

from confluent_kafka.admin import AdminClient, NewTopic
from acquisition import start_control, start_package
from fixture import PLATFORM, check, digest, properties
from graph_points import install_archives
from messaging import start_broker
from proxy import identities
from registry import Registry
from sampling_services import call
from storage import mysql

ALARM = {"named-condition": "condition.evaluate", "sustained-alarm": "alarm.sustained",
         "alarm-event-mapping": "statistics.alarm-event-mapping", "event-count": "statistics.event-count"}
METER = {"gewu-meter-delta": "gewu.industrial.meter-delta", "gewu-interval-report": "gewu.industrial.interval-report"}


def packages(selection=None):
    for name, operator in (selection or (ALARM | METER)).items():
        file, = (PLATFORM / "operator-examples").glob(f"*/target/packages/{name}-1.0.0.zip")
        raw = file.read_bytes()
        with zipfile.ZipFile(file) as archive:
            manifest = json.loads(archive.read("manifest.json"))
        check(manifest["packageId"] == name and manifest["operatorType"] == operator, "unexpected archive")
        key = "sha256:" + digest(raw)
        if name in ALARM or name == "group-temperature-snapshot":
            check(key == file.with_name(file.name + ".digest").read_text().strip(), "archive digest")
        yield key, manifest, raw


def register(api, tokens, space, topic, meter=False):
    base = "/api/control/spaces/" + space
    acq = base + "/acquisition"
    source = call(api, tokens["writer"], acq + "/source?topic=" + topic)
    units = {"reading": "kWh"} if meter else {"temperature": "℃", "reading": "kWh"}
    ids = "1" if meter else "12"
    ref = dict(spaceId=space, sourceInstanceId=source["sourceInstanceId"], streamId="line",
               streamRevision="1", parserRevision="1")
    stream = dict(formatVersion=1, ref=ref, fields=[
        dict(fieldPath="properties." + k, pointCode=k, type=dict(kind="primitive", data="FLOAT64"), unit=u)
        for k, u in units.items()])
    if meter:
        stream["fields"].extend(dict(fieldPath="properties." + name, pointCode=name, unit="1",
            type=dict(kind="primitive", data="INT64" if name == "rollovers" else "STRING"))
            for name in ("sampleId", "meter", "previousSample", "rollovers"))
    devices = [dict(deviceId="D" + m, points=[
        dict(fieldPath=row["fieldPath"], acquisitionPointId="D" + m + "." + row["pointCode"])
        for row in stream["fields"]]) for m in ids]
    call(api, tokens["writer"], acq + "/registrations", dict(topic=topic, stream=stream, devices=devices))

    def model(path, data=None):
        return call(api, tokens["reviewer"], base + "/assets" + path, data)

    model("/templates", dict(id="line", name="Line", expectedRevision="0", points=[
        dict(name=k, templatePointId="line." + k, pointCode=k, type="FLOAT64", unit=u) for k, u in units.items()]))
    for m in ids:
        member = "P" + m
        model("/assets", dict(id=member, name=member, expectedRevision="0", templateId="line",
                              templateRevision="1", points=[dict(templatePointId="line." + k,
                              businessPointId=member + "." + k) for k in units]))
        for index, k in enumerate(units):
            model("/bindings", dict(id=member, expectedRevision=str(index + 1), businessPointId=member + "." + k,
                                    stream=ref, acquisitionPointId="D" + m + "." + k, deviceId="D" + m,
                                    fieldPath="properties." + k))
    members = ["P" + i for i in ids]
    model("/groups", dict(id="G1", expectedRevision="0", members=members))
    if meter:
        model("/snapshots", dict(id="G1", expectedRevision="1", templatePointId="line.reading", revision="1"))
        pin, = model("")["groups"][0]["snapshots"]
        snapshot = model("/groups/G1/snapshot?revision=1&contentDigest=" + pin["contentDigest"])

    # 使用既有测试日历的完整历史有效期，构造与两个实际绑定点一一对应且无重叠的口径。
    base_path = "/metering/GROUP/G1"
    fixtures = PLATFORM / "contract-json/src/test/resources/metering-calendar/v1"
    calendar = json.loads((fixtures / "calendar-v3.json").read_bytes())
    scope = json.loads((fixtures / "scope.json").read_bytes())
    scope["points"] = [dict(pointId=m + ".reading", direction="IMPORT", unit="kWh", multiplierOwner="SOURCE",
                            multiplier="1", objects=[m], exhaustive=True, includes=[]) for m in members]
    if meter:
        from meter_services import calendar_days, BASE
        scope.update(startMillis=str(BASE), endMillis=str(BASE + 3 * 86400000))
        calendar.update(zoneId="UTC", cutover="00:00", days=calendar_days(int(scope["startMillis"])), maintenance=[])
    for resource in (calendar, scope):
        pin = resource["ref"]
        pin["spaceId"] = space
        model(base_path + "/publish", dict(name=pin["resourceId"], resource=resource))
        check(model(base_path + "/" + "/".join(pin[k] for k in ("kind", "resourceId", "version"))) == resource,
              "published metering document drift")
    inherited = dict(spaceId=space, resourceId="line", publishedVersion="3", origin="ASSET_INHERITED")
    model(base_path + "/default", dict(expectedRevision=model(base_path)["directoryRevision"], calendar=inherited))
    check(model(base_path)["calendar"] == inherited, "group calendar mismatch")
    return snapshot if meter else dict(stream=ref, scope=scope["ref"], calendar=inherited, objects=members)


def exercise(env):
    db, _ = mysql(env, acquisition=True)
    endpoint, _ = start_broker(env)
    topic = "line-" + env.id
    admin = AdminClient({"bootstrap.servers": endpoint})
    admin.create_topics([NewTopic(topic, 1, 1)])[topic].result(30)
    space = "space-" + digest(b"5:local3:lab")
    registry = Registry(env)
    identity, tokens = identities(env, acquisition=True, admission=True)
    archives = list(packages())
    env.tools.trusted_archives = archives
    package, settings, files = start_package(env, registry, db, space, identity)
    pins = install_archives(package, tokens["editor"], space, archives)
    env.record("installed", packages=pins)
    api = start_control(env, registry, db, space, endpoint, topic, tokens)
    env.record("assets", **register(api, tokens, space, topic))
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    _, wb = registry.service("workbench", settings + """gewu.t02.proxy-enabled=true
gewu.t05.proxy-enabled=true
gewu.t05.package-service-mode=discovery
gewu.t05.package-service-id=package-service
gewu.graph-workbench.planning-budget-millis=75000
""", files | {"gewu.t02.proxy-file": proxy.as_posix()})

    def work(path, data=None, status=200):
        return call(wb, tokens["reviewer"], "/api/workbench/spaces/" + space + path, data, status)

    for kind, packages_by_name in (("ALARM", ALARM), ("METER", METER)):
        meter = kind == "METER"
        role = "reading" if meter else "temperature"
        graph = work("/graphs", dict(requestId="new-" + kind, title=kind), 201)["graphId"]
        path = "/graphs/" + graph
        selection = dict(kind=kind, groupId="G1", roles={role: role}, scopeId="workshop" if meter else None,
                         scopeVersion="1" if meter else None, snapshotDigest=None)
        form = work(path + "/scenario-forms", dict(selection=selection, saveId="save-" + kind, expectedRevision="0",
                    title=kind, template=None, packages={v: pins[k] for k, v in packages_by_name.items()}))
        check(not form["diagnostics"], "form " + str([d["code"] for d in form["diagnostics"]]))
        edit = form["edit"]
        preview = work(path + "/plan-preview", edit)
        scenario = preview["scenario"]
        codes = {d["code"] for d in preview["analysis"]["diagnostics"]}
        check(scenario["status"] == "BLOCKED" and not scenario.get("fingerprint")
              and scenario["members"] == ["P1", "P2"] and len(scenario["points"]) == 2
              and "TRUSTED_PROGRESS_REQUIRED" in codes
              and codes <= {"TRUSTED_PROGRESS_REQUIRED", "RELIABLE_CUTOFF_REQUIRED", "MANAGED_COMBINATION_MISSING"},
              "unexpected planning boundary " + str(sorted(codes)))
        if meter:
            check(scenario["calendar"]["publishedVersion"] == "3" and scenario["periods"], "calendar missing")
        saved = work(path + "/saves", edit)
        check(saved["phase"] == "COMMITTED" and saved == work("/graph-save-requests/save-" + kind),
              "draft save failed")
        route = path + "/revisions/" + saved["resultRevision"]
        denied = work(route + "/scenario-publication", status=409)
        check(denied["code"] == "GRAPH_PLAN_NOT_VALID" and work(route)["graphJson"] == edit["graphJson"],
              "unauthorized event plan")
        env.record(kind, graph=graph, revision=saved["resultRevision"], status=scenario["status"],
                   members=scenario["members"], binding=scenario["bindingDigest"], diagnostics=sorted(codes),
                   clocks=scenario["clocks"], periods=len(scenario["periods"]), publication=denied["code"],
                   formal=False)
