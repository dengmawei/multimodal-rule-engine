"""两套独占实例。真实 Nginx、服务和浏览器，混合目录用受控的只读样本入口。"""
import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from threading import Thread
from urllib.parse import urlencode

from confluent_kafka.admin import AdminClient, NewTopic

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here.parent))
from pressure_browser import LocalEnvironment, ui
from acquisition import services
from fixture import HOST, check, digest, port, request, write
from messaging import start_broker, topic_instance
from source_catalog_peer import fixture
from storage import mysql


@contextmanager
def catalog_host(control, source, pages, tokens):
    # 仅模拟宿主的外部目录入口。身份只向当前回环控制服务核权，没有外部凭据或转发地址。
    space = source["spaceId"]
    path = f"/v1/spaces/{space}/sources/{source['sourceInstanceId']}/catalog?"
    queries = ["pageNumber=1", "pageNumber=2&snapshotVersion=7", "pageNumber=3&snapshotVersion=7"]

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def send(self, status, value):
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(json.dumps(value).encode())

        def do_GET(self):
            auth = self.headers.get_all("Authorization", [])
            if auth not in (["Bearer " + tokens["reader"]], ["Bearer " + tokens["writer"]]):
                return self.send(403, {"code": "FORBIDDEN"})
            if self.path not in [path + q for q in queries]:
                return self.send(400, {"code": "INVALID_REQUEST"})
            request(control, f"/api/control/spaces/{space}/acquisition/topics",
                    headers={"Authorization": auth[0]})
            index = queries.index(self.path[len(path):])
            if index == 1 and self.server.failures:
                self.server.failures -= 1
                return self.send(503, {"code": "SOURCE_UNAVAILABLE"})
            self.send(200, pages[index])

    with HTTPServer((HOST, 0), Handler) as server:
        server.failures = 2
        thread = Thread(target=server.serve_forever)
        thread.start()
        try:
            yield server.server_port
        finally:
            server.shutdown()
            thread.join()


def proxy(env, gateway, peer):
    # 独立前缀只记录方法、路径和上下游状态。管理服务沿用联调网关，不转发内部授权头。
    folder = env.root / "review"
    (folder / "logs").mkdir(parents=True)
    (folder / "temp").mkdir()
    number = port()
    external = f"proxy_pass http://{HOST}:{peer};" if peer else "return 404;"
    write(folder / "nginx.conf", f"""
daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
    log_format audit '$request_method $uri $status $upstream_status';
    access_log logs/review.log audit;
    server {{
        listen {HOST}:{number};
        proxy_next_upstream off;
        proxy_set_header X-Gewu-Service-Authorization "";
        proxy_set_header Cookie "";
        location /v1/ {{ {external} }}
        location / {{ proxy_pass http://{HOST}:{gateway}; }}
    }}
}}
""")
    env.start("review", [env.tools.nginx, "-p", folder.as_posix() + "/", "-c", "nginx.conf"],
              number, cwd=folder)
    return number


def exercise(env, mode):
    db, _ = mysql(env, acquisition=True)
    endpoint, cluster = start_broker(env)
    topic = "proxy-review-" + env.id
    client = AdminClient({"bootstrap.servers": endpoint})
    client.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    check(client.list_topics(timeout=15).cluster_id == cluster, "cluster mismatch")
    instance = f"kafka.{cluster}.{topic_instance(env, topic)}"
    del client

    space = "space-" + digest(b"5:local3:lab")
    gateway, tokens = services(env, db, space, endpoint, topic)
    stream = fixture(mode + "/stream.json")
    source = {"spaceId": space, "sourceInstanceId": instance}
    stream["ref"].update(source)
    # 同一份六点目录。仅绑定本轮物理来源并按各自的解析声明转换字段路径。
    pages = [fixture(f"hybrid/page-{n}.json") for n in range(1, 4)]
    fields = {f["pointCode"]: f for f in stream["fields"]}
    for page in pages:
        page["source"] = source
        for row in page["items"]:
            row["field"] = fields[row["field"]["pointCode"]]

    base = f"/api/control/spaces/{space}/acquisition/"
    query = urlencode({k: stream["ref"][k] for k in ("streamId", "streamRevision", "parserRevision")})
    evidence = {"mode": mode, "round": env.id, "topic": topic, "stream": stream,
                "mysql": env.facts["mysql"]["version"], "sessions": []}
    with catalog_host(gateway, source, pages, tokens) as peer:
        number = proxy(env, gateway, peer if mode == "hybrid" else None)
        evidence["proxyPort"] = number
        for role in ("reader", "writer"):
            config = dict(port=number, role=role, mode=mode, token=tokens[role], stream=stream,
                          pages=pages if mode == "local" else None, output=str(env.tools.output))
            result = subprocess.run(["node", here / "directory.mjs"], cwd=ui, check=True, timeout=150,
                                    input=json.dumps(config).encode(), stdout=subprocess.PIPE)
            evidence["sessions"].append(json.loads(result.stdout))

            # 浏览器关闭后按相同来源与修订重新读取。只读拒绝不能留下部分写入。
            raw = request(number, base + "catalog?" + query + "&limit=20",
                          headers={"Authorization": "Bearer " + tokens["reader"]},
                          expected=404 if role == "reader" else 200)
            catalog = json.loads(raw)
            if role == "reader":
                check(catalog["code"] == "STREAM_NOT_FOUND", "denied write changed directory")

        check(catalog["stream"] == stream and catalog["nextAfter"] is None, "unexpected revision")
        codes = {f["fieldPath"]: f["pointCode"] for f in stream["fields"]}
        points = sorted([p["deviceId"], codes[p["fieldPath"]], p["acquisitionPointId"]]
                        for p in catalog["points"])
        check(points == [[d, c, d + "-" + c] for d in ("D001", "D002", "D003")
                         for c in ("inlet", "outlet")], "unexpected mappings")
        evidence["points"] = points
        audit = (env.root / "review/logs/review.log").read_text().splitlines()
        rows = [line.split() for line in audit if "/api/" in line or "/v1/" in line]
        check(all(status == upstream for _, _, status, upstream in rows), "proxy status mismatch")
        check([(method, path, status) for method, path, status, _ in rows if method != "GET"] ==
              [("POST", base + "registrations", status) for status in ("403", "200")], "write audit")
        check([int(status) for _, path, status, _ in rows if path.startswith("/v1/")] ==
              [s for session in evidence["sessions"] for _, s in session["external"]], "page audit")
        evidence["proxyAudit"] = [" ".join(row) for row in rows]
    return evidence


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("mysql", "kafka", "nacos", "nginx", "loopback", "output"):
        parser.add_argument("--" + name, type=lambda p: Path(p).resolve(), required=True)
    parser.set_defaults(graph_minio=None)
    tools = parser.parse_args()
    check(not tools.output.is_relative_to(ui.parents[1]), "use a new output directory outside repository")
    tools.output.mkdir()
    rounds = []
    artifacts = [ui / "dist/index.html", *sorted((ui / "dist/assets").glob("*")),
                 *(ui.parent / name / "target" / f"{name}-0.1.0-SNAPSHOT.jar"
                   for name in ("control-service", "package-service", "workbench-service"))]
    hashes = {file.name: digest(file.read_bytes()) for file in artifacts}
    check(any(key.endswith(".js") for key in hashes), "build dist first")
    write(tools.output / "artifacts.json", json.dumps(hashes, indent=2) + "\n")
    for mode in ("local", "hybrid"):
        with tempfile.TemporaryDirectory(dir=tools.output, prefix=mode + "-") as root:
            environment = LocalEnvironment(Path(root), tools)
            environment.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
            try:
                rounds.append(exercise(environment, mode))
            finally:
                environment.close()
        write(tools.output / (mode + ".json"), json.dumps(rounds[-1], indent=2) + "\n")
    check(all(digest(file.read_bytes()) == hashes[file.name] for file in artifacts), "artifacts changed")
    check(rounds[0]["points"] == rounds[1]["points"], "modes disagree")
    check(rounds[0]["stream"]["ref"]["sourceInstanceId"] != rounds[1]["stream"]["ref"]["sourceInstanceId"],
          "source not isolated")
    print("F1 directory subset only: six mappings agree")
