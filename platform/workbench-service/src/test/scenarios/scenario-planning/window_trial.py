"""仅在已授权的本机隔离环境运行。创建新表单修订或对它做试算，绝不生成证明或改写目录。"""
import http.client
import json
import os
from pathlib import Path
import re
import sys


def require(ok, reason):
    if not ok:
        raise SystemExit(reason)


def call(path, body=None):
    client = http.client.HTTPConnection("127.0.0.1", int(os.environ["WORKBENCH_TEST_PORT"]), timeout=90)
    headers = {"Authorization": "Bearer " + os.environ["WORKBENCH_TEST_TOKEN"], "Content-Type": "application/json"}
    try:
        client.request("GET" if body is None else "POST", path,
                       None if body is None else json.dumps(body).encode("utf-8"), headers)
        reply = client.getresponse()
        data = json.loads(reply.read())
        require(reply.status == 200, f"HTTP {reply.status} {data.get('code', '')} {path}。结果未知时只查原号。")
        return data
    finally:
        client.close()


def identifier(value):
    require(re.fullmatch(r"[A-Za-z0-9_-]+", value), "请指定独立测试标识")
    return value


def verify_draft(saved):
    require(saved["analysis"]["status"] == "PARTIAL", "隔离图不应取得正式许可")
    graph = json.loads(saved["graphJson"])
    require(json.loads(saved["editorStateJson"])["scenarioPlan"]["selection"]["kind"] == "WINDOW", "场景错误")
    require(len(graph["nodes"]) == 3 and {n["nodeId"] for n in graph["nodes"]} == {"source", "window", "equal"},
            "缺获准来源或节点不符")
    require(len(graph["edges"]) == 2 and graph["terminals"] == [
        {"nodeId": "equal", "portId": "out", "mode": "DISCARD_AUDITED"}], "拓扑或终端不符")
    return next(n["packageDigest"] for n in graph["nodes"] if n["nodeId"] == "equal")


def main(action, spec):
    space, graph = identifier(spec["spaceId"]), identifier(spec["graphId"])
    base = f"/api/workbench/spaces/{space}"
    path = f"{base}/graphs/{graph}"
    request = spec["request"]
    require(request["selection"]["kind"] == "WINDOW" and request["template"] is None, "必须从新窗口表单创建")
    if action == "save":
        old = call(path)
        require(old["revision"] == request["expectedRevision"] and not json.loads(old["graphJson"])["nodes"],
                "仅允许写入指定的空白测试图")
        form = call(path + "/scenario-forms", request)
        require(not form["diagnostics"], "表单生成被阻断")
        edit = form["edit"]
        preview = call(path + "/plan-preview", edit)
        require(preview["scenario"]["status"] == "PRECHECKED", "预检失败")
        verify_draft({**edit, "analysis": preview["analysis"]})
        save = call(path + "/saves", edit)
    else:
        save = call(base + "/graph-save-requests/" + identifier(request["saveId"]))
    require(save["phase"] == "COMMITTED" and save["graphId"] == graph
            and save["expectedRevision"] == request["expectedRevision"], "保存未查证或图修订不符")
    revision = save["resultRevision"]
    route = path + "/revisions/" + revision
    saved = call(route)
    digest = verify_draft(saved)
    require(saved["revision"] == revision and saved["graphId"] == graph, "回读图不符")
    if action == "save":
        require(all(edit[k] == saved[k] for k in ("title", "graphJson", "editorStateJson")), "保存原件漂移")
        print("已保存", graph, revision, digest)
        return

    ref = {"spaceId": space, "graphId": graph, "graphRevision": revision}
    plan = call(route + "/isolated-trial-plan")["data"]["plan"]
    require(plan["graph"] == ref and plan["packageDigest"] == digest, "信封与原件不符")
    key = identifier(spec["requestId"])
    trial = {k: spec[k] for k in ("sampleVersion", "clockScriptId", "expectationId")}
    trial.update(request={"action": "TRIAL", "base": ref, "requestId": key}, plan=plan, outputMode="ISOLATED")
    report = call(path + "/isolated-trials", {"formatVersion": 2, "kind": "trial", "data": trial})
    require(report["kind"] == "report" and report["data"]["trial"] == trial
            and report["data"]["passed"] is True, "试算未通过")
    require(call(base + "/trial-requests/" + key) == report and call(path) == saved, "报告或当前图漂移")
    print("试算已查证", graph, revision, plan["planFingerprint"], report["data"]["reportId"])


if __name__ == "__main__":
    require(len(sys.argv) == 3 and sys.argv[1] in ("save", "trial"), "window_trial.py save|trial 私有参数文件")
    main(sys.argv[1], json.loads(Path(sys.argv[2]).read_text(encoding="utf-8")))
