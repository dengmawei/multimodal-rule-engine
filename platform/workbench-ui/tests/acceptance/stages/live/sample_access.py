"""本轮专用的授权切换。两个后端都是同一制品，代理只负责寻址，不生成授权结果。"""
import json
import time

from fixture import HOST, PLATFORM, check, port, properties, request, write


def settings(path):
    # 仅解析本轮 fixture.properties 逐行生成的简单键值，不输出凭据。
    return dict(line.split("=", 1) for line in path.read_text(encoding="utf8").splitlines())


class SampleAccess:
    def __init__(self, env):
        folder = env.root / "sample-access"
        for name in ("logs", "temp", "workspace"):
            (folder / name).mkdir(parents=True)
        self.folder = folder
        self.flag = folder / "limited"
        self.history = []

        # TestIdentityRealm 在启动时加载。两份身份同令牌、同主体、同到期时间，仅移除一项。
        realm = settings(env.root / "identity.properties")
        check(realm["mode"] == "ISOLATED_TEST", "isolated realm required")
        key = "account.reviewer.grant.0.permissions"
        grants = realm[key].split(",")
        grants.remove("SAMPLE_RESULT_READ")
        check({"READ", "RUN_VIEW", "RUN_START"} <= set(grants) and "SAMPLE_RESULT_READ" not in grants,
              "reviewer permissions changed")
        limited = properties(folder / "identity.properties", realm | {key: ",".join(grants)})

        # 只启用运行授权所需模块。独立安装工作目录及宿主标识，不注册第二个发现实例。
        install = properties(folder / "install.properties", settings(env.root / "install.properties") | {
            "workspace.directory": (folder / "workspace").as_posix(), "host.id": "sample-reader"})
        secondary = port()
        config = properties(folder / "bootstrap.properties", {
            "spring.profiles.active": "t02-isolated-test", "server.address": HOST, "server.port": secondary,
            "spring.cloud.nacos.discovery.enabled": "false", "spring.cloud.nacos.config.enabled": "false",
            "gewu.t02.enabled": "true", "gewu.t05.enabled": "true", "gewu.run-references.enabled": "true",
            "gewu.t02.connections-file": (env.root / "package.properties").as_posix(),
            "gewu.t02.identity-file": limited.as_posix(), "gewu.t05.runtime-file": install.as_posix(),
            "gewu.t02.temp-directory": (folder / "materials").as_posix()})
        jar = PLATFORM / "package-service/target/package-service-0.1.0-SNAPSHOT.jar"
        env.start("limited-package", env.java + ["-Duser.home=" + str(folder), "-jar", jar,
                  "--spring.config.additional-location=" + config.as_uri()], secondary, cwd=folder)

        # 仅本轮控制服务的授权请求切换，包引用、取材、受管命令与写者租约均保持原路径。
        self.port = port()
        primary = env.ports["package-service"]
        proxy = write(folder / "nginx.conf", f"""daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
  log_format auth '$msec $uri $upstream_addr $status $upstream_status';
  access_log off;
  server {{
    listen {HOST}:{self.port};
    proxy_next_upstream off;
    location ~ ^/internal/package-runs/spaces/[^/]+/authorizations(/|$) {{
      access_log logs/auth.log auth;
      set $backend {HOST}:{primary};
      if (-f "{self.flag.as_posix()}") {{ set $backend {HOST}:{secondary}; }}
      proxy_pass http://$backend;
    }}
    location / {{ proxy_pass http://{HOST}:{primary}; }}
  }}
}}
""")
        args = [env.tools.nginx, "-p", folder.as_posix() + "/", "-c", proxy.name]
        env.start("access-check", args + ["-t"], cwd=folder)
        env.start("access", args, self.port, cwd=folder)
        runtime = settings(env.root / "control.properties")
        self.service = runtime["packages.token"]
        self.fields = runtime.get("sample.result-fields", "").split(",")
        self.runtime = properties(folder / "control.properties", runtime | {
            "packages.origin": f"http://{HOST}:{self.port}"})

    def check_access(self, phase, token, space):
        denied = phase == "limited"
        if denied:
            self.flag.touch(exist_ok=False)
        elif phase == "restored":
            self.flag.unlink()
        switched = time.time_ns() // 1_000_000
        headers = {"Authorization": "Bearer " + token, "X-Gewu-Service-Authorization": "Bearer " + self.service}
        path = f"/internal/package-runs/spaces/{space}/authorizations"
        # 原服务同时检查 READ 与对应业务权限。独立核验 RUN_VIEW 和 RUN_START，不发运行写入。
        for suffix in ("", "/observation", "/sample-results"):
            expected = 403 if denied and suffix == "/sample-results" else 200
            raw = request(self.port, path + suffix, "POST", b"", headers, expected)
            if expected == 200:
                actor = json.loads(raw)
                check(actor["actorId"] == "reviewer" and actor["spaceId"] == space
                      and actor["serviceActor"] == "control", "different delegated actor")
                if not self.history and not suffix:
                    self.actor = actor
                check(actor == self.actor, "identity, scope or expiry changed")
        self.history.append(dict(phase=phase, actor=self.actor["actorId"], switched=switched,
                                 runView=200, runStart=200, sampleRead=403 if denied else 200))
        return switched
