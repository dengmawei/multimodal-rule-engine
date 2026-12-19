"""Windows 单机验收。每轮仅销毁自己新建的临时卷，不允许指向现有服务。"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from fixture import Environment, PLATFORM, UnexpectedStatus, check
from messaging import kafka, targets
from proxy import proxy
from storage import cache, mysql, storage


def inventory(tools):
    def version(*args):
        output = subprocess.check_output(args, stderr=subprocess.STDOUT, timeout=20,
                                         creationflags=subprocess.CREATE_NO_WINDOW)
        return output.decode(errors="replace").splitlines()[0]

    def checksum(path):
        with path.open("rb") as file:
            return hashlib.file_digest(file, "sha256").hexdigest()

    with ZipFile(tools.nacos) as jar:
        manifest = jar.read("META-INF/MANIFEST.MF").decode()
        check("Implementation-Version: 2.5.2\r\n" in manifest, "expected Nacos 2.5.2")
    java = version("java", "-version")
    check('version "17.' in java, "Java 17 required")
    broker = tools.kafka / "kafka_2.13-4.1.2.jar"
    artifacts = {module: checksum(PLATFORM / module / "target" / f"{module}-0.1.0-SNAPSHOT.jar")
                 for module in ("package-service", "workbench-service", "worker-service", "control-service")}
    artifacts["receipt-target"] = checksum(
        PLATFORM / "build-verification/target/test-classes/io/gewu/platform/verification/ReceiptTargetProcess.class")
    return {"os": platform.system() + " " + platform.version(), "python": platform.python_version(),
            "java": java, "nacos": "2.5.2", "kafka": "4.1.2", "nginx": version(tools.nginx, "-v"),
            "minio": version(tools.minio, "--version"), "sha256": artifacts | {
                name: checksum(path) for name, path in dict(mysql=tools.mysql, minio=tools.minio,
                    nginx=tools.nginx, redis=tools.redis, nacos=tools.nacos, kafka=broker).items()}}


def exercise(tools, results):
    # 由标准库独占创建，清理范围永远是该随机子目录。只把结构化的验证事实交给外部。
    # MinIO 的对象名含空间摘要和两层 UUID，落盘后可能超过 MAX_PATH。
    # 标准库用扩展路径创建并回收该卷，子进程仍接收普通路径。
    volume = tempfile.TemporaryDirectory(dir="\\\\?\\" + str(tools.private_root),
                                         prefix="gewu-integration-")
    env = Environment(tools.private_root / Path(volume.name).name, tools)
    results.append(env.facts)
    env.facts["startedUtc"] = datetime.now(timezone.utc).isoformat(timespec="seconds")

    def run(step, *args):
        env.facts["stage"] = step.__name__
        print("Starting", step.__name__, flush=True)
        return step(env, *args)

    try:
        connections = run(mysql) | run(storage)
        run(cache)
        run(kafka)
        run(targets)
        run(proxy, connections)
        env.facts["stage"] = "cleanup"
    finally:
        try:
            env.close()
            volume.cleanup()
            check(not env.root.exists(), "temporary directory remains")
        finally:
            env.record("cleanup", processesExited=sum(p.poll() is not None for p in env.children),
                       processesStarted=len(env.children), privateDirectoryRemoved=not env.root.exists())
            env.facts["finishedUtc"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
    env.facts["stage"] = "PASS"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("private-root", "mysql", "redis", "minio", "nginx", "nacos", "kafka", "report"):
        parser.add_argument("--" + option, required=True, type=lambda value: Path(value).resolve())
    tools = parser.parse_args()
    check(sys.platform == "win32", "Windows required")
    check(not tools.private_root.drive.startswith("\\\\") and tools.private_root.is_dir()
          and tools.private_root.parent != tools.private_root
          and not tools.private_root.is_relative_to(PLATFORM.parent),
          "private root must be an existing directory outside the repository")
    report = {"status": "BLOCKED", "rounds": []}
    with tools.report.open("x", encoding="utf-8") as output:
        try:
            report["tools"] = inventory(tools)
            exercise(tools, report["rounds"])
            exercise(tools, report["rounds"])
            first, second = report["rounds"]
            check(first["round"] != second["round"] and
                  first["kafka"]["cluster"] != second["kafka"]["cluster"], "environment reuse")
            check(inventory(tools) == report["tools"], "tool or artifact changed during verification")
            report["status"] = "PASS"
        except Exception as error:
            # 服务错误响应或连接串可能含身份材料。外发只报告异常类型与验证位置。
            report["failure"] = type(error).__name__
            if isinstance(error, (AssertionError, UnexpectedStatus)):
                report["reason"] = str(error)
            print("BLOCKED", report["failure"], report.get("reason", ""), file=sys.stderr)
            return 1
        finally:
            json.dump(report, output, indent=2)
            output.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
