"""独占 Nacos、MinIO 和数据库，仅在本轮目录安装正式窗口归档并复核新图隔离试算。"""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import tempfile
import time
import zipfile

from confluent_kafka.admin import AdminClient, NewTopic

from acquisition import start_control, start_package
from fixture import Environment, HOST, PLATFORM, check, digest, properties, request, write
from graph_points import install_archives
from messaging import start_broker
from point_workbench import prepare_assets
from proxy import identities
from registry import Registry
from storage import mysql

SAMPLE = PLATFORM / "workbench-service/target/window-replay-script.json"
ROOT = PLATFORM / "operator-examples/window-aggregation/target/packages"
CAPS = ["PORT_DISCOVERY_V1", "KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1",
        "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE"]


def encode(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def packages():
    for name in ("window-reading", "window-statistics", "same-window"):
        archive = ROOT / (name + "-1.0.0.zip")
        data = archive.read_bytes()
        key = "sha256:" + digest(data)
        check(key == Path(str(archive) + ".digest").read_text().strip(), "archive digest")
        with zipfile.ZipFile(archive) as z:
            manifest = json.loads(z.read("manifest.json"))
            check(manifest["packageId"] == name and manifest["operatorType"] == "gewu.industrial." + name,
                  "archive identity")
        yield key, manifest, data


def binding(snapshot, revision, role="temperature"):
    # 依照 ScenarioAssets 的成员、角色稳定顺序独立重算，不从草稿中反推授权。
    ref = snapshot["ref"]
    stream = snapshot["stream"]["ref"]
    points = []
    for member in sorted(snapshot["members"]):
        item = snapshot["bindings"][member]
        points.append(dict(member=member, role=role, businessPointId=item["businessPointId"],
                           deviceId=item["deviceId"], fieldPath=item["fieldPath"], type="FLOAT64", unit=snapshot["template"]["unit"],
                           bindingRevision=item["bindingRevision"], stream={k: stream[k] for k in
                           ("spaceId", "sourceInstanceId", "streamId", "streamRevision", "parserRevision")},
                           acquisitionPointId=item["acquisitionPointId"]))
    parts = [ref["spaceId"], ref["groupId"], revision, encode(sorted(snapshot["members"])), encode(points)]
    return "sha256:" + digest("".join(f"{len(v)}:{v}" for v in parts).encode())


def authorization(api, tokens, snapshot, space, source, role="temperature"):
    ref = snapshot["ref"]
    directory = json.loads(request(api, "/api/control/spaces/" + space + "/assets",
                                  headers={"Authorization": "Bearer " + tokens["reviewer"]}))
    group, = [g for g in directory["groups"] if g["groupId"] == ref["groupId"]]
    check(group["members"] == snapshot["members"], "membership changed after snapshot")
    revision = group["revision"]
    proof = binding(snapshot, revision, role)
    grant = dict(tenantId="local", orgId="lab", spaceId=space, actorId="reviewer", groupId=ref["groupId"],
                 groupRevision=revision, bindingDigest=proof, snapshotRevision=ref["revision"],
                 snapshotDigest=ref["contentDigest"], packageDigest=source["packageDigest"],
                 generation=int(source["catalogGeneration"]), connectorDigest="sha256:" + digest(encode(
                     snapshot["stream"]["ref"]).encode()), expiresAtMillis=int(time.time()*1000) + 900000)
    clock = dict(spaceId=space, bindingDigest=proof, progress="NONE", reliableCutoff=True, capabilities=CAPS)
    return grant, clock


def exercise(env):
    archives = list(packages())
    db, asset = mysql(env, acquisition=True)
    endpoint, _ = start_broker(env)
    topic = "temperature-" + env.id
    admin = AdminClient({"bootstrap.servers": endpoint})
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    space = "space-" + digest(b"5:local3:lab")
    registry = Registry(env)
    identity, tokens = identities(env, acquisition=True, admission=True)
    # 只信任本轮三份独立构建的业务归档，禁止装入测试来源。
    env.tools.trusted_archives = archives
    package, settings, files = start_package(env, registry, db, space, identity)
    pins = install_archives(package, tokens["editor"], space, archives=archives)
    api = start_control(env, registry, db, space, endpoint, topic, tokens)
    snapshot = prepare_assets(env, api, space, tokens, topic, asset)
    ref = snapshot["ref"]
    grant, clock = authorization(api, tokens, snapshot, space, pins["window-reading"])
    proof, revision = grant["bindingDigest"], grant["groupRevision"]
    env.record("approvedSource", groupRevision=revision, snapshotRevision=ref["revision"], bindingDigest=proof)
    trial = env.root / "isolated"
    trial.mkdir()
    for key, _, data in archives:
        (trial / (key[7:] + ".zip")).write_bytes(data)
    proxy = properties(env.root / "proxy.properties", {"service-bearer": tokens["proxy"]})
    _, wb = registry.service("workbench", settings + f"""gewu.t02.proxy-enabled=true
gewu.t05.proxy-enabled=true
gewu.t05.package-service-mode=discovery
gewu.t05.package-service-id=package-service
gewu.graph-workbench.planning-budget-millis=75000
gewu.graph-workbench.window-source-grants={encode([grant])}
gewu.graph-workbench.scenario-time-grants={encode([clock])}
gewu.isolated-trial.enabled=true
""", files | {"gewu.t02.proxy-file": proxy.as_posix(), "gewu.isolated-trial.directory": trial.as_posix()})
    base = "/api/workbench/spaces/" + space

    def call(path, data=None, status=200):
        client = http.client.HTTPConnection(HOST, wb, timeout=100)
        try:
            client.request("GET" if data is None else "POST", base + path, None if data is None else encode(data).encode(),
                           {"Authorization": "Bearer " + tokens["reviewer"], "Content-Type": "application/json"})
            reply = client.getresponse()
            body = json.loads(reply.read())
            code = str(body.get("code", ""))
            check(reply.status == status, f"{path} HTTP {reply.status} " + (code if re.fullmatch("[A-Z_]+", code) else ""))
            return body
        finally:
            client.close()

    graph = call("/graphs", dict(requestId="create", title="window"), 201)
    path = "/graphs/" + graph["graphId"]
    selection = dict(kind="WINDOW", groupId=ref["groupId"], roles={"temperature": "de"},
                     scopeId=None, scopeVersion=None, snapshotDigest=None)
    approvals = {"gewu.industrial." + k: v for k, v in pins.items() if k != "window-reading"}
    form = call(path + "/scenario-forms", dict(selection=selection, packages=approvals, saveId="save",
                expectedRevision=graph["resultRevision"], title="window", template=None))
    check(not form["diagnostics"], "form " + str([d["code"] for d in form["diagnostics"]]))
    edit = form["edit"]
    check(json.loads(edit["editorStateJson"])["scenarioPlan"]["bindingDigest"] == proof, "binding digest changed")
    check(len(json.loads(edit["graphJson"])["nodes"]) == 3, "missing trusted source")
    preview = call(path + "/plan-preview", edit)
    check(preview["scenario"]["status"] == "PRECHECKED" and preview["analysis"]["status"] == "PARTIAL",
          "preview " + str([d["code"] for d in preview["analysis"]["diagnostics"]]))
    saved = call(path + "/saves", edit)
    check(saved["phase"] == "COMMITTED" and saved == call("/graph-save-requests/save"), "save not committed")
    revision = saved["resultRevision"]
    route = path + "/revisions/" + revision
    original = call(route)
    check(all(original[k] == edit[k] for k in ("title", "graphJson", "editorStateJson")), "draft changed")
    scope = ["local", "lab", space, "reviewer", graph["graphId"], revision]
    filename = digest(encode(["trial-catalog", scope]).encode()) + ".json"
    env.record("window", graph=graph["graphId"], revision=revision, pins=pins, binding=proof, snapshot=ref,
               scopeFile=filename, formal=False)
    script = json.loads(SAMPLE.read_bytes())
    inputs = dict(graphDigest="sha256:" + digest(edit["graphJson"].encode()), targetRevision="1",
                  partitionBytes=65536, partitionTimers=128, memberBytes=16384, memberTimers=64, scripts=[script])
    endpoint = route + "/isolated-trial-plan"
    check(call(endpoint, status=409)["code"] == "TRIAL_MATERIAL_MISSING", "missing script admitted")
    write(trial / filename, encode(inputs))
    plan = call(endpoint)["data"]["plan"]
    check(plan["packageDigest"] == pins["same-window"]["packageDigest"] and
          plan["graph"] == dict(spaceId=space, graphId=graph["graphId"], graphRevision=revision), "wrong graph")
    data = {key: script[key] for key in ("sampleVersion", "clockScriptId", "expectationId")}
    data.update(request=dict(action="TRIAL", base=plan["graph"], requestId="isolated"), plan=plan, outputMode="ISOLATED")
    report = call(path + "/isolated-trials", dict(formatVersion=2, kind="trial", data=data))
    check(report["kind"] == "report" and report["data"]["trial"] == data and report["data"]["passed"] is True
          and report == call("/trial-requests/isolated")
          and original == call(path), "trial failed or original changed")
    env.record("trial", report=report["data"], script=digest(SAMPLE.read_bytes()), formal=False)


def audit(env, control, api, space, tokens, operation, signed, view, marks):
    from decimal import Decimal
    env.record("cutoffs", marks=marks, through=10000, sourceOffsets=[0, 1, 2, 3])
    try:
        result = control("/channel", b"")
    except Exception:
        env.record("channelFailure", original=control("/commands/prepare")["result"], revision=control("")["revision"])
        raise
    env.record("channel", **result)
    check(result == control("/channel") and signed == control("/commands/prepare"), "unknown original")
    stages = result["stages"]
    check(result["nextOffset"] == 4 and result["late"] == 1 and len(stages) == 3
          and {s["head"]["partition"]["stageId"]["value"]: s["next"] for s in stages}
          == {"source": 6, "window": 6, "equal": 2}, "incomplete window")
    events = [json.loads(event) for event in result["values"]]
    means = [event["value"]["payload"]["data"]["values"] for event in events]
    check(len(means) == 1 and set(means[0]) == {"mean"}
          and Decimal(means[0]["mean"]["data"]["value"]) == Decimal(26), "wrong timely mean or exposed fields")
    path = "/api/control/spaces/" + space + "/runs/" + operation + "/progress"
    progress = json.loads(request(api, path, headers={"Authorization": "Bearer " + tokens["reviewer"]}))
    points = [item["progress"] for item in progress["items"]]
    check(len(points) == 3 and not progress["truncated"] and not progress["hasMore"]
          and {s["compute"]["stageId"]: int(s["compute"]["committed"]) for s in points}
          == {s["head"]["partition"]["stageId"]["value"]: int(s["head"]["commitSeq"]) for s in stages}
          and all(not s["targets"] and not s["compute"].get("unresolved") for s in points), "window progress")
    env.record("progress", **progress)
    path = "/commands/revoke"
    stop = control(path, dict(revision=view["revision"], operation="REVOKE", version=None,
                              fingerprint=None, confirmed=True))
    check(control(path) == stop and stop["result"] == "INTERRUPTED" and control("")["interrupted"]
          and control("/commands/prepare") == signed, "revoke changed original decision")
    env.record("verified", mean=26, late=1, mode="DISCARD_AUDITED", deliveryVerified=False, revoked=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--boundaries", action="store_true", help="核对告警和计量的缺进度拒绝")
    for name in ("mysql", "nacos", "minio", "kafka", "report"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    args.case = "trial"
    args.graph_minio = args.minio
    with tempfile.TemporaryDirectory(dir=Path(os.environ["LOCALAPPDATA"]) / "Temp") as root:
        env = Environment(Path(root), args)
        env.java.extend(["-XX:ActiveProcessorCount=3", "-XX:TieredStopAtLevel=1"])
        try:
            if args.boundaries:
                import event_boundaries
                event_boundaries.exercise(env)
            else:
                exercise(env)
        except Exception:
            for log in env.root.glob("*.log"):
                errors = re.findall(r"\b[\w.]+(?:Exception|Error)\b|\b[A-Z]+(?:_[A-Z]+){2,}\b",
                                    log.read_text(encoding="utf-8", errors="ignore"))
                if errors:
                    print(log.stem, list(dict.fromkeys(errors))[-12:], flush=True)
            raise
        finally:
            env.close()
        args.report.write_text(json.dumps(env.facts, indent=2) + "\n", encoding="utf-8")
