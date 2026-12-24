"""独立 Nacos 单机实例。配置和发现均来自本轮注册中心，不读个人缓存。"""
import base64
import json
import secrets
import time
from urllib.parse import urlencode

from fixture import HOST, PLATFORM, UnexpectedStatus, check, port, properties, request, secret, write


class Registry:
    def __init__(self, env):
        self.env = env
        self.number = port()
        while self.number > 64000:
            self.number = port()
        self.password = secret()
        self.group = "GEWU_" + env.id
        self.configs = {}
        home = env.root / "registry"
        conf = home / "conf"
        conf.mkdir(parents=True)
        # 共享参数仅写到本轮 Nacos。实例本身启用鉴权，后端身份和签名密钥逐轮生成。
        template = env.tools.nacos.parents[1] / "conf/application.properties"
        baseline = [line for line in template.read_text(encoding="utf-8").splitlines()
                    if line.startswith(("server.servlet.contextPath=", "nacos.security.ignore.urls=",
                                        "nacos.core.auth.system.type="))]
        write(conf / "application.properties", "\n".join(baseline) + f"""
server.address={HOST}
server.port={self.number}
server.tomcat.accesslog.enabled=false
nacos.inetutils.ip-address={HOST}
nacos.core.auth.enabled=true
""")
        # Nacos 引导早于普通配置导入。用仓库外 JVM 参数文件覆盖发行包默认值，命令行仅含文件名。
        auth = write(conf / "security.args", f"""-Dnacos.core.auth.enabled=true
-Dnacos.core.auth.server.identity.key=internal
-Dnacos.core.auth.server.identity.value={secret()}
-Dnacos.core.auth.plugin.nacos.token.secret.key={base64.b64encode(secrets.token_bytes(48)).decode()}
""")
        env.start("nacos", env.java + ["--add-opens=java.base/java.io=ALL-UNNAMED",
                  "-Dnacos.standalone=true", f"-Dnacos.home={home}", f"-Dserver.port={self.number}",
                  "@" + str(auth), "-jar", env.tools.nacos,
                  "--spring.config.location=" + (conf / "application.properties").as_uri()],
                  self.number, cwd=home)
        self.token = ""
        self.api("auth/users/admin", "POST", password=self.password)
        # 新建管理员后，等待单机认证缓存刷新，避免重复提交初始化请求。
        deadline = time.monotonic() + 20
        while True:
            try:
                login = self.api("auth/login", "POST", username="nacos", password=self.password)
                break
            except UnexpectedStatus as exc:
                if (exc.actual != 500 or b"User nacos not found" not in exc.data
                        or time.monotonic() >= deadline):
                    raise
                time.sleep(1)
        self.token = json.loads(login)["accessToken"]
        check(self.token, "missing Nacos access token")
        self.publish("common", "server.port=0\nspring.cloud.loadbalancer.cache.enabled=false\n")
        request(self.number, "/nacos/v1/cs/configs?dataId=common.properties&group=" + self.group,
                expected=403)

    def api(self, path, method="GET", expected=200, **params):
        uri = "/nacos/v1/" + path
        form = urlencode(params)
        headers = {"Content-Type": "application/x-www-form-urlencoded"}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        if method != "POST":
            uri += "?" + form
            form = None
        return request(self.number, uri, method, form, headers, expected)

    def publish(self, name, content):
        data_id = name + ".properties"
        params = dict(dataId=data_id, group=self.group)
        self.api("cs/configs", expected=404, **params)
        check(self.api("cs/configs", "POST", **params, content=content,
                       type="properties") == b"true", "Nacos publication")
        self.configs[data_id] = content
        self.wait_config(params, content)

    def wait_config(self, params, wanted):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            try:
                content = self.api("cs/configs", **params).decode()
            except UnexpectedStatus as exc:
                # 发布成功到缓存落盘之间，Nacos 可能返回 409。仅读取重试，仍须精确核对发布正文。
                if exc.actual == 409:
                    time.sleep(.25)
                    continue
                if exc.actual != 404 or b"config data not exist" not in exc.data:
                    raise
                content = None
            if content == wanted:
                return
            if content is not None and content != self.configs[params["dataId"]]:
                raise AssertionError("Nacos content changed")
            time.sleep(.25)
        raise TimeoutError("Nacos config convergence")

    def registered(self, name, number):
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            response = self.api("ns/instance/list", serviceName=name, groupName=self.group)
            hosts = json.loads(response)["hosts"]
            if number is None and not hosts:
                return
            if len(hosts) == 1 and hosts[0]["ip"] == HOST and hosts[0]["port"] == number and hosts[0]["healthy"]:
                return
            time.sleep(.5)
        raise TimeoutError(name + " registration")

    def service(self, module, settings="", local=None, *, launcher=None):
        env = self.env
        number = port()
        name = module + "-service"
        self.publish(name, f"spring.application.name={name}\nserver.port={number}\n" + settings)
        params = self.bootstrap(name, local)
        folder = env.root / name
        folder.mkdir()
        config = properties(folder / "bootstrap.properties", params)
        jar = PLATFORM / name / "target" / f"{name}-0.1.0-SNAPSHOT.jar"
        command = env.java + [f"-Duser.home={folder}"] + (launcher or ["-jar", jar])
        child = env.start(name, command + ["--spring.config.additional-location=" + config.as_uri()],
                          number, cwd=folder)
        self.registered(name, number)
        return child, number

    def bootstrap(self, name, local):
        imports = [f"nacos:{key}.properties?group={self.group}&refreshEnabled=false"
                   for key in ("common", name)]
        params = {"spring.profiles.active": "t02-isolated-test", "server.address": HOST,
                  "spring.config.import": ",".join(imports), "spring.cloud.nacos.discovery.ip": HOST}
        for feature in ("config", "discovery"):
            prefix = f"spring.cloud.nacos.{feature}."
            params.update({prefix + "enabled": "true", prefix + "server-addr": f"{HOST}:{self.number}",
                           prefix + "group": self.group, prefix + "username": "nacos",
                           prefix + "password": self.password})
        return params | (local or {})

    def clear(self):
        for key, content in self.configs.items():
            params = dict(dataId=key, group=self.group)
            check(self.api("cs/configs", **params).decode() == content, "config changed")
            check(self.api("cs/configs", "DELETE", **params) == b"true", "config removal")
            self.wait_config(params, None)
