"""原样执行四服务拒绝探针，把受管请求经本轮 Nginx 送达，随后在 Chrome 查原意向。"""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace

ui = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ui.parent / "build-support/local-integration"))
import managed_services
from fixture import Environment, HOST, check, digest, port, request, stop, write


class Review(Environment):
    def __init__(self, root, tools):
        super().__init__(root, tools)
        self.ports = {}
        self.reviewer = None
        self.checks = []

    def start(self, name, command, listen=None, **kwargs):
        child = super().start(name, command, listen, **kwargs)
        if listen:
            self.ports[name] = listen
        return child

    def gateway(self):
        folder = self.root / "gateway"
        (folder / "logs").mkdir(parents=True)
        (folder / "temp").mkdir()
        number = port()
        config = write(folder / "nginx.conf", f"""daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
  types {{ text/html html; text/css css; application/javascript js; image/svg+xml svg; }}
  log_format audit '$request_method $uri $status $upstream_status';
  access_log logs/proxy.log audit;
  server {{
    listen {HOST}:{number};
    root "{(ui / 'dist').as_posix()}";
    location = /workbench-runtime.json {{ default_type application/json; return 200 '{{"pluginOrigin":"http://localhost:{port()}"}}'; }}
    proxy_next_upstream off;
    proxy_set_header X-Gewu-Service-Authorization "";
    proxy_set_header Cookie "";
    location /api/t05/ {{ proxy_pass http://{HOST}:{self.ports["package-service"]}; }}
    location /api/workbench/ {{ proxy_pass http://{HOST}:{self.ports["workbench-service"]}; }}
    location /api/control/ {{ proxy_pass http://{HOST}:{self.ports["control-service"]}; }}
    location /internal/ {{ return 404; }}
  }}
}}
""")
        args = [self.tools.nginx, "-p", folder.as_posix() + "/", "-c", config.name]
        self.start("nginx-test", args + ["-t"], cwd=folder)
        self.proxy = self.start("nginx", args, number, cwd=folder)
        self.record("gateway", ports=self.ports.copy(), config=digest(config.read_bytes()),
                    nginx=digest(self.tools.nginx.read_bytes()), index=digest((ui / "dist/index.html").read_bytes()))

    def routed(self, number, path, method="GET", body=None, headers=None, expected=200):
        if "/managed-runs/" not in path:
            return request(number, path, method, body, headers, expected)
        check(number == self.ports["control-service"], "wrong backend")
        if "nginx" not in self.ports:
            self.gateway()
        # 原脚本负责提供未准备的负例，不生成请求号、确认正文或授权。异常及断言照原样传播。
        data = request(self.ports["nginx"], path, method, body, headers, expected)
        self.checks.append([method, path, expected, json.loads(data)["code"]])
        if method == "POST":
            check(expected == 409, "unexpected command")
            self.reviewer = headers["Authorization"].removeprefix("Bearer ")
        return data


def binary(name):
    return Path(os.environ[name]).resolve(strict=True)


tools = SimpleNamespace(mysql=binary("MYSQLD"), redis=binary("GEWU_TEST_REDIS_SERVER"),
                        kafka=binary("GEWU_JOURNAL_KAFKA_LIBS"), nginx=binary("NGINX"),
                        graph_minio=None, case="trial")
out = ui / "node_modules" / ("managed-live-" + os.urandom(5).hex())
out.mkdir()
print(out.name, flush=True)
with tempfile.TemporaryDirectory(dir=ui / "node_modules") as directory:
    env = Review(Path(directory), tools)
    original = managed_services.request
    try:
        managed_services.request = env.routed
        managed_services.exercise(env)
        check(len(env.checks) == 20 and env.reviewer, "negative paths incomplete")
        env.facts["managed"] = env.checks
        space = "space-" + digest(b"5:local3:lab")
        subprocess.run(["node", "tests/acceptance/managed/live.mjs", str(out), str(env.ports["nginx"]), space],
                       cwd=ui, input=env.reviewer.encode("ascii"), check=True, timeout=120)
        stop(env.proxy)
        access = (env.root / "gateway/logs/proxy.log").read_text(encoding="utf8")
        check(" 502 " not in access, "gateway failure")
        write(out / "proxy.txt", access)
        write(out / "services.json", json.dumps(env.facts, indent=2) + "\n")
    finally:
        managed_services.request = original
        env.close()
