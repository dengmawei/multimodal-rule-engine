"""单机验收专用。只启动新进程，不接受已有服务地址、数据目录或账号。"""
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time

import psutil

PLATFORM = Path(__file__).resolve().parents[2]
HOST = "127.0.0.1"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def secret():
    return secrets.token_hex(24)


def port():
    with socket.socket() as s:
        s.bind((HOST, 0))
        return s.getsockname()[1]


class UnexpectedStatus(Exception):
    def __init__(self, expected, actual, data):
        super().__init__(f"expected HTTP {expected}, got {actual}")
        self.actual = actual
        self.data = data


def request(number, path, method="GET", body=None, headers=None, expected=200):
    # 禁止系统代理和重定向接收本次生成的临时身份。
    client = http.client.HTTPConnection(HOST, number, timeout=15)
    try:
        client.request(method, path, body, headers or {})
        response = client.getresponse()
        data = response.read()
        if response.status != expected:
            raise UnexpectedStatus(expected, response.status, data)
        return data
    finally:
        client.close()


def write(path, content):
    path.write_text(content, encoding="utf-8")
    return path


def properties(path, entries):
    return write(path, "".join(f"{k}={v}\n" for k, v in entries.items()))


def stop(child):
    if child.poll() is None:
        child.terminate()
        child.wait(timeout=20)


class Environment:
    def __init__(self, root, tools):
        self.root = root
        self.tools = tools
        self.id = secrets.token_hex(6)
        self.children = []
        self.facts = {"round": self.id}
        self.env = {k: v for k, v in os.environ.items()
                    if k.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "COMSPEC", "JAVA_HOME"}}
        self.env.update(TEMP=str(root), TMP=str(root), USERPROFILE=str(root), HOME=str(root))
        self.java = ["java", "-Dfile.encoding=UTF-8", "-Djava.net.preferIPv4Stack=true",
                     f"-Duser.home={root}", f"-Djava.io.tmpdir={root}", "-Xmx384m"]

    def record(self, name, **facts):
        self.facts[name] = facts
        print(name, json.dumps(facts), flush=True)

    def start(self, name, command, listen=None, extra=None, cwd=None):
        with (self.root / (name + ".log")).open("ab") as output:
            child = subprocess.Popen(command, cwd=cwd or self.root, env=self.env | (extra or {}),
                                     stdout=output, stderr=subprocess.STDOUT,
                                     creationflags=subprocess.CREATE_NO_WINDOW)
        self.children.append(child)
        if listen is None:
            check(child.wait(timeout=100) == 0, name + " failed")
            return child

        # 临时端口可能被抢占。只有当前子进程持有监听端口才允许写入。
        deadline = time.monotonic() + 95
        process = psutil.Process(child.pid)
        while time.monotonic() < deadline:
            check(child.poll() is None, name + " exited")
            if any(c.status == psutil.CONN_LISTEN and c.laddr == (HOST, listen)
                   for c in process.net_connections("tcp4")):
                return child
            time.sleep(.25)
        raise TimeoutError(name + " did not bind loopback")

    def close(self):
        errors = []
        for child in reversed(self.children):
            try:
                stop(child)
            except (OSError, subprocess.TimeoutExpired) as error:
                errors.append(type(error).__name__)
        check(not errors and all(p.poll() is not None for p in self.children), "child cleanup")
