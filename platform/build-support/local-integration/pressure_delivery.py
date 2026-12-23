"""回放 JointOutputIT 的已提交结果，真实核对 HTTP 效果、回执和 Redis 原文。"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

from fixture import Environment, HOST, PLATFORM, check, port, properties, request, secret, write

SUPPORT = Path(__file__).resolve().parent
JOINT = PLATFORM / "operator-examples/result-output/verify/joint"
SOURCE = PLATFORM / "operator-examples/field-calculation/target"


def classpath(module, test):
    reports = PLATFORM / module / "target/surefire-reports"
    report, = reports.glob(f"TEST-*.{test}.xml")
    suite = ET.parse(report).getroot()
    check(int(suite.attrib["tests"]) > 0 and
          all(int(suite.attrib[k]) == 0 for k in ("failures", "errors", "skipped")), test)
    return suite.find(".//property[@name='surefire.test.class.path']").attrib["value"].split(os.pathsep)


def compile_probe(folder):
    # 仅在本轮临时目录拼装测试依赖，不修改服务间依赖关系。
    paths = [str(folder), *classpath("control-service", "PartitionCoordinatorTest"),
             *classpath("operator-examples/field-calculation", "JointOutputIT")]
    cp = os.pathsep.join(dict.fromkeys(paths)).replace("\\", "/")
    args = write(folder / "classes.args", '-cp "' + cp + '"')
    target = PLATFORM / "build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java"
    subprocess.run(["javac", "-encoding", "UTF-8", "--release", "17", "@" + str(args), "-d", folder,
                    SUPPORT / "PressureDeliveryProbe.java", SUPPORT / "PressureReplay.java", target], check=True)
    return args


def replay(tools, directory, cp, workers, steps):
    # 账号和配置只在仓库外临时目录中存在。接收端、Kafka 和 Redis 每轮从空目录启动。
    directory.mkdir()
    (directory / "target").mkdir()
    (directory / "steps.json").write_bytes(steps)
    with tempfile.TemporaryDirectory(prefix="pressure-", dir=cp.parent) as base:
        env = Environment(Path(base), tools)
        try:
            number, password = port(), secret()
            config = write(env.root / "redis.conf",
                           f'bind {HOST}\nport {number}\nsave ""\nappendonly no\nrequirepass {password}\n')
            env.start("redis", [tools.redis, config.name], number)
            for name in ("joint-each", "joint-change", "joint-period", "joint-fresh"):
                store = directory / name
                store.mkdir()
                listener = port()
                target = properties(env.root / (name + ".properties"), {
                    "target-id": name, "port": listener, "store": store.as_posix(),
                    "token": secret(), "lose-on-delivery": 2 if name == "joint-change" else 0})
                env.start(name, env.java + ["-cp", cp.parent, "io.gewu.platform.verification.ReceiptTargetProcess",
                                            target], listener)
                request(listener, "/health")

            variables = env.env | {"PROJECTION_REDIS_PORT": str(number), "PROJECTION_REDIS_PASSWORD": password,
                                   "GEWU_JOURNAL_KAFKA_LIBS": str(tools.kafka)}
            subprocess.run(env.java + ["@" + str(cp), "io.gewu.platform.worker.commit.PressureReplay",
                                       directory, env.root, str(workers)], cwd=directory,
                           env=variables, timeout=300, check=True)
        finally:
            env.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--redis", type=Path, required=True)
    parser.add_argument("--kafka", type=Path, required=True)
    args = parser.parse_args()
    args.redis, args.kafka = args.redis.resolve(), args.kafka.resolve()
    check(args.redis.is_file() and (args.kafka / "kafka_2.13-4.1.2.jar").is_file(), "Redis or Kafka missing")
    subprocess.run([sys.executable, "-B", JOINT / "confirm.py"], check=True)
    steps = (SOURCE / "joint-recovered-4.json").read_bytes()
    parent = PLATFORM / "target"
    parent.mkdir(exist_ok=True)
    result = Path(tempfile.mkdtemp(prefix="pressure-delivery-", dir=parent))
    print("本轮回放目录", result, flush=True)
    # Maven 离线构建有时将 TEMP 指到仓库，不能把回执凭据写入该路径。
    outside = Path(os.environ["LOCALAPPDATA"]) / "Temp"
    check(not outside.resolve().is_relative_to(PLATFORM.parent), "需要仓库外的用户临时目录")
    with tempfile.TemporaryDirectory(prefix="pressure-probe-", dir=outside) as folder:
        cp = compile_probe(Path(folder))
        replay(args, result / "parallel", cp, 2, steps)
        replay(args, result / "saturated", cp, 1, steps)

    subprocess.run([sys.executable, "-B", JOINT / "http/verify.py", "--runs",
                    result / "parallel", result / "saturated"], check=True)


if __name__ == "__main__":
    main()
