"""复跑单分区提交、进程中断和双 Worker 隔离。只允许新建本机临时 Kafka。"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from fixture import Environment, PLATFORM, check
from messaging import start_broker


def run(module, test, output, variables):
    command = ["mvn.cmd", "-B", "-ntp", "-f", "platform/pom.xml", "-pl", module,
               "-am", "test", "-Dtest=io.gewu.platform." + test, "-Dsurefire.failIfNoSpecifiedTests=false"]
    target = PLATFORM / module / "target"
    result = target / output
    report = target / "surefire-reports" / ("TEST-io.gewu.platform." + test + ".xml")
    before = {p: p.stat().st_mtime_ns if p.exists() else None for p in (result, report)}
    subprocess.run(command, cwd=PLATFORM.parent, env=variables, check=True, timeout=420)
    for path, stamp in before.items():
        check(path.is_file() and path.stat().st_size and path.stat().st_mtime_ns != stamp,
              "missing new result: " + path.name)
    suite = ET.parse(report).getroot()
    check(int(suite.attrib["tests"]) > 0 and
          all(int(suite.attrib[k]) == 0 for k in ("failures", "errors", "skipped")), "incomplete test")
    print(result)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kafka", type=Path, required=True)
    args = parser.parse_args()
    args.kafka = args.kafka.resolve()
    check((args.kafka / "kafka_2.13-4.1.2.jar").is_file(), "Kafka 4.1.2 libs required")
    run("worker-service", "worker.ingress.PointCommitTest", "point-updates.json", os.environ)
    with tempfile.TemporaryDirectory(prefix="partition-commit-") as root:
        env = Environment(Path(root), args)
        try:
            endpoint, cluster = start_broker(env)
            variables = os.environ | {"COMMIT_KAFKA_PORT": endpoint.split(":")[1], "COMMIT_CLUSTER_ID": cluster}
            run("control-service", "control.persistence.KafkaPartitionJournalProbe", "partition-progress.json", variables)
        finally:
            env.close()


if __name__ == "__main__":
    main()
