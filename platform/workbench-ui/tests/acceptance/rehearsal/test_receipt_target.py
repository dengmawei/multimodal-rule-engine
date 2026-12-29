"""单独编译 JDK 17 测试夹具，仅连接本机临时端口，不启动平台服务。"""

import hashlib
import json
import secrets
import socket
import subprocess
import time
import unittest
from contextlib import contextmanager
from http.client import HTTPConnection, RemoteDisconnected
from pathlib import Path
from tempfile import TemporaryDirectory

from target_evidence import EVENTS, at_cutoff, enable, read_events

PLATFORM = Path(__file__).resolve().parents[4]
SOURCE = PLATFORM / "build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java"
MAIN = "io.gewu.platform.verification.ReceiptTargetProcess"
HOST = "127.0.0.1"
EFFECT = "effect-" + "a" * 64
ATTEMPT = "attempt-" + "b" * 64
BODY = b'{"fields":{"value":0.7}}'


class Target(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        classes = TemporaryDirectory()
        cls.addClassCleanup(classes.cleanup)
        cls.classes = classes.name
        subprocess.run(
            ["javac", "--release", "17", "-encoding", "UTF-8", "-d", cls.classes, SOURCE], check=True
        )

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.folder = self.root / "A"
        self.folder.mkdir()
        self.token = secrets.token_hex(24)

    @contextmanager
    def target(self, settings="", capture=False):
        with socket.socket() as sock:
            sock.bind((HOST, 0))
            self.port = sock.getsockname()[1]
        config = self.root / "A.properties"
        config.write_text(
            f"port={self.port}\nstore={self.folder.as_posix()}\ntarget-id=A\ntoken={self.token}\n{settings}",
            encoding="utf8",
        )
        command = ["java", "-cp", self.classes, MAIN, config]
        if capture:
            enable(self.root, command)
        with subprocess.Popen(
            command, cwd=self.root, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)
        ) as child:
            try:
                for _ in range(100):
                    self.assertIsNone(child.poll(), "receiver exited before health")
                    try:
                        self.assertEqual(self.request("GET", path="/health"), (200, {}))
                        break
                    except ConnectionRefusedError:
                        time.sleep(0.05)
                else:
                    self.fail("receiver unavailable")
                yield
            finally:
                if child.poll() is None:
                    child.terminate()
                    try:
                        child.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        child.kill()

    def request(self, method, body=BODY, attempt=ATTEMPT, path="/effects/" + EFFECT, auth=True):
        headers = {"Authorization": "Bearer " + (self.token if auth else "invalid"), "X-Gewu-Target-Id": "A"}
        if attempt is not None:
            headers["X-Gewu-Attempt-Id"] = attempt
            headers["X-Gewu-Effect-Digest"] = "sha256:" + hashlib.sha256(body).hexdigest()
        client = HTTPConnection(HOST, self.port, timeout=5)
        try:
            client.request(method, path, body if method == "PUT" else None, headers)
            response = client.getresponse()
            return response.status, json.loads(response.read())
        finally:
            client.close()

    def test_lost_then_original_and_repeats(self):
        with self.target("lose-on-delivery=1", capture=True):
            self.assertEqual(self.request("PUT", auth=False)[0], 403)
            self.assertFalse((self.folder / EVENTS).exists())
            with self.assertRaises(RemoteDisconnected):
                self.request("PUT")
            # 尚未调用查证。只接受已发生移动且故障标记、目标原件全都存在的断连。
            (first,) = read_events(self.folder)
            self.assertEqual(
                (first["outcome"], first["target"], first["effect"], first["attempt"]),
                ("MOVE", "A", EFFECT, ATTEMPT),
            )
            self.assertEqual((self.folder / "lost-receipt").read_text(), EFFECT)
            self.assertEqual((self.folder / (EFFECT + ".effect")).read_bytes(), BODY)
            self.assertEqual(first["payloadDigest"], "sha256:" + hashlib.sha256(BODY).hexdigest())
            self.assertEqual(self.request("GET"), (503, {"code": "LOOKUP_TEMPORARILY_BLOCKED"}))
            (self.folder / "lookup-resumed").touch()
            original = self.request("GET")
            self.assertEqual(original[0], 200)
            self.assertEqual(original[1]["payloadDigest"], first["payloadDigest"])
            self.assertEqual(self.request("PUT"), original)
            self.assertEqual(self.request("PUT", body=b"different")[0], 409)
        # 同一存储重启后允许旧式无尝试头 GET，也能识别换号重复 PUT。不能回填原时刻。
        with self.target("lose-on-delivery=1", capture=True):
            self.assertEqual(self.request("GET", attempt=None), original)
            self.assertEqual(self.request("PUT", attempt="attempt-" + "c" * 64), original)
        events = read_events(self.folder)
        self.assertEqual(events[0], first)
        self.assertEqual(
            [r["outcome"] for r in events],
            ["MOVE", "BLOCKED", "FOUND", "REPEAT", "CONFLICT", "FOUND", "REPEAT"],
        )
        self.assertEqual(events[5]["attempt"], "-")
        self.assertEqual(events[5]["payloadDigest"], "-")
        self.assertEqual(events[-1]["attempt"], "attempt-" + "c" * 64)
        self.assertTrue(all(r["beforeMoveMs"] is None and r["afterMoveMs"] is None for r in events[1:]))
        self.assertEqual((self.folder / "applied.log").read_text().splitlines(), [EFFECT])
        self.assertEqual(len(list(self.folder.glob("*.effect"))), 1)
        raw = (self.folder / EVENTS).read_bytes()
        for value in (self.token.encode(), BODY, b"different", b"Bearer", b"Authorization"):
            self.assertNotIn(value, raw)

    def test_default_off_and_first_502(self):
        with self.target():
            self.assertEqual(self.request("PUT"), (502, {}))
            self.assertEqual(self.request("GET", attempt=None)[0], 200)
            self.assertEqual(self.request("PUT")[0], 200)
        self.assertFalse((self.folder / EVENTS).exists())
        self.assertEqual(len(list(self.folder.glob("*.effect"))), 1)

    def test_enabling_late_never_reconstructs_move(self):
        with self.target("lose-on-delivery=0"):
            original = self.request("PUT")
            self.assertEqual(original[0], 200)
        with self.target("lose-on-delivery=0", capture=True):
            self.assertEqual(self.request("GET"), original)
            self.assertEqual(self.request("PUT"), original)
        events = read_events(self.folder)
        self.assertEqual([r["outcome"] for r in events], ["FOUND", "REPEAT"])
        with self.assertRaisesRegex(ValueError, "missing atomic move"):
            at_cutoff(events, events[-1]["decidedMs"])
        self.assertEqual((self.folder / "applied.log").read_text().splitlines(), [EFFECT])

    def test_legacy_write_only_still_appends(self):
        with self.target("unqueryable=true"):
            self.assertEqual(self.request("PUT")[0], 502)
            self.assertEqual(self.request("GET")[0], 405)
            self.assertEqual(self.request("PUT")[0], 200)
        self.assertFalse((self.folder / EVENTS).exists())
        self.assertEqual(len(list(self.folder.glob("*.effect"))), 2)


if __name__ == "__main__":
    unittest.main()
