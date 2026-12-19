"""仅测试验收脚本的失败边界。真实依赖必须由 run.py 单独验证。"""
import io
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import messaging
import run
from fixture import UnexpectedStatus


class RunnerTest(unittest.TestCase):
    def test_connection_failure_stops_owned_child_and_preserves_sibling(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sibling = root / "existing"
            sibling.write_text("keep")
            results = []

            def disconnected(env):
                (env.root / "private").write_text("temporary")
                deep = Path("\\\\?\\" + str(env.root)) / ("a" * 120) / ("b" * 120)
                deep.mkdir(parents=True)
                (deep / "xl.meta").write_text("owned")
                env.start("probe", [sys.executable, "-c", "import time; time.sleep(30)"], listen=1)

            # 子进程刚启动就模拟端口检查失败，必须仍能回收，不能接管同名进程。
            with patch.object(run, "mysql", disconnected), \
                    patch("fixture.psutil.Process", side_effect=ConnectionError):
                with self.assertRaises(ConnectionError):
                    run.exercise(SimpleNamespace(private_root=root), results)
            self.assertEqual({"processesStarted": 1, "processesExited": 1,
                              "privateDirectoryRemoved": True}, results[0]["cleanup"])
            self.assertEqual([sibling], list(root.iterdir()))
            self.assertEqual("keep", sibling.read_text())

    def test_blocked_report_omits_error_body_and_prevents_overwrite(self):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / "report.json"
            args = ["run.py", "--report", str(file)]
            for key in ("private-root", "mysql", "redis", "minio", "nginx", "nacos", "kafka"):
                args.extend(["--" + key, directory])
            error = UnexpectedStatus(403, 500, b"private error detail")
            with patch.object(sys, "argv", args), patch.object(run, "inventory", side_effect=error), \
                    patch.object(sys, "stderr", new_callable=io.StringIO) as console:
                self.assertEqual(1, run.main())
                original = file.read_text()
                self.assertEqual("BLOCKED", json.loads(original)["status"])
                self.assertNotIn("private error detail", original)
                self.assertNotIn("private error detail", console.getvalue())
                with self.assertRaises(FileExistsError):
                    run.main()
                self.assertEqual(original, file.read_text())

    def test_mismatched_topic_instances_cannot_supply_a_position(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for index, symbol in enumerate("AB"):
                path = root / "kraft" / f"input-{index}"
                path.mkdir(parents=True)
                (path / "partition.metadata").write_text("version: 0\ntopic_id: " + symbol * 22)
            with self.assertRaisesRegex(AssertionError, "different topic identities"):
                messaging.topic_instance(SimpleNamespace(root=root), "input")


if __name__ == "__main__":
    unittest.main()
