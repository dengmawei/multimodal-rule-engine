"""只用已预热的 Spring Boot 4.0.10 依赖。禁止解析用户 settings 或下载缺件。"""
import argparse
import os
from pathlib import Path
import subprocess
import sys

JARS = (
    "org/springframework/spring-beans/7.0.11/spring-beans-7.0.11.jar",
    "org/springframework/spring-core/7.0.11/spring-core-7.0.11.jar",
    "org/yaml/snakeyaml/2.5/snakeyaml-2.5.jar",
    "commons-logging/commons-logging/1.3.6/commons-logging-1.3.6.jar",
    "tools/jackson/core/jackson-databind/3.1.8/jackson-databind-3.1.8.jar",
    "tools/jackson/core/jackson-core/3.1.8/jackson-core-3.1.8.jar",
    "com/fasterxml/jackson/core/jackson-annotations/2.21/jackson-annotations-2.21.jar",
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path)
    parser.add_argument("--revision", default="HEAD", help="HEAD or a pinned configuration revision")
    args = parser.parse_args()
    cache = args.cache.resolve()
    for name in JARS:
        if not (cache / name).is_file():
            sys.exit("Offline dependency missing: " + name)

    # 仅给 Java/Git 传递执行必需的系统路径，不继承部署变量、代理或 JVM 附加选项。
    env = {k: v for k, v in os.environ.items() if k.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP"}}
    classpath = os.pathsep.join(str(cache / name) for name in JARS)
    try:
        run = subprocess.run(["java", "-Dfile.encoding=UTF-8", "--source", "17", "-cp", classpath,
                              "ConfigurationCompatibility.java", args.revision], cwd=Path(__file__).resolve().parent,
                             env=env, capture_output=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        sys.exit("Offline Java process could not start or finish")
    lines = run.stdout.decode("utf-8", errors="replace").splitlines()
    for line in lines:
        if line.startswith(("PASS ", "FAIL ")):
            print(line)
    if run.returncode or not any(line.startswith("PASS bootstrap,") for line in lines):
        sys.exit("Configuration verification failed (Java 17 and both Git revisions required)")


if __name__ == "__main__":
    main()
