"""在独占的本机 KRaft 实例上验证 Worker。只接收 Kafka 库目录，不连接已有集群。"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from fixture import Environment, PLATFORM, check
from messaging import start_broker


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kafka", type=Path, required=True)
    args = parser.parse_args()
    args.kafka = args.kafka.resolve()
    check((args.kafka / "kafka_2.13-4.1.2.jar").is_file(), "Kafka 4.1.2 libs required")
    with tempfile.TemporaryDirectory(prefix="point-routing-") as root:
        env = Environment(Path(root), args)
        try:
            endpoint, cluster = start_broker(env)
            variables = os.environ | {"POINT_KAFKA_PORT": endpoint.split(":")[1], "POINT_CLUSTER_ID": cluster}
            command = ["mvn.cmd", "-B", "-ntp", "-f", "platform/pom.xml", "-pl", "worker-service",
                       "-am", "test", "-Dtest=KafkaPointReaderIT", "-Dsurefire.failIfNoSpecifiedTests=false"]
            target = PLATFORM / "worker-service/target"
            report = target / "surefire-reports/TEST-io.gewu.platform.worker.ingress.KafkaPointReaderIT.xml"
            outputs = [target / name for name in ("point-routing.json", "stage-progress.json", "stage-queue.csv")]
            before = {path: path.stat().st_mtime_ns if path.exists() else None for path in [report, *outputs]}
            subprocess.run(command, cwd=PLATFORM.parent, env=variables, check=True, timeout=300)
            for path, stamp in before.items():
                check(path.is_file() and path.stat().st_size and path.stat().st_mtime_ns != stamp,
                      f"missing new integration result: {path.name}")
            suite = ET.parse(report).getroot()
            check(int(suite.attrib["tests"]) >= 3 and
                  all(int(suite.attrib[k]) == 0 for k in ("failures", "errors", "skipped")),
                  "integration test incomplete")
            for path in outputs:
                print(path)
        finally:
            env.close()


if __name__ == "__main__":
    main()
