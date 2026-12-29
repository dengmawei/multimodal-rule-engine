"""独占本机临时 MySQL，复用回环端口及子进程归属检查。仅操作新建的 gewuworkbench。"""
from pathlib import Path
import re
import subprocess
import sys
import tempfile

platform = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(platform / "build-support/local-integration"))
from fixture import Environment, HOST, check, port, secret


def run_tests(env, number, password, reader, settings, cache):
    # 仅本次子进程持有临时身份。禁止继承本机 Maven 设置或回显可能含连接参数的原始日志。
    command = ["mvn.cmd", "-o", "-B", "-ntp", "-gs", str(settings), "-s", str(settings),
               f"-Dmaven.repo.local={cache}", "-pl", "workbench-service", "-am", "test",
               "-Dtest=TrialStoreIT,AlarmDeliveryStoreIT", "-Dsurefire.failIfNoSpecifiedTests=false"]
    passed = set()
    with subprocess.Popen(command, cwd=platform, creationflags=subprocess.CREATE_NO_WINDOW,
                          env=env.env | {"TRIAL_TEST_PORT": str(number), "TRIAL_TEST_PASSWORD": password,
                                         "TRIAL_READER_PASSWORD": reader},
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
        for raw in process.stdout:
            line = raw.decode("utf-8", "replace").strip()
            case = re.search(r"io\.gewu\.platform\.workbench\.preview\.trial\.(TrialStoreIT|AlarmDeliveryStoreIT)$", line)
            if case and line.startswith("[INFO] Running "):
                print("running", case[1], flush=True)
            result = re.match(r"\[INFO\] Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)", line)
            if case and result and result.groups() == ("1", "0", "0", "0"):
                passed.add(case[1])
                print("passed", case[1], flush=True)
            if location := re.search(r"(AlarmDeliveryStoreIT|TrialStoreIT)\.java:(?:\[)?(\d+)", line):
                print("test location", location[1], location[2], flush=True)
        check(process.wait() == 0 and passed == {"TrialStoreIT", "AlarmDeliveryStoreIT"}, "trial tests failed")


def verify(root, daemon, settings, cache):
    env = Environment(root, None)
    version = subprocess.run([daemon, "--no-defaults", "--version"], env=env.env, capture_output=True,
                             creationflags=subprocess.CREATE_NO_WINDOW)
    check(version.returncode == 0 and re.search(rb"\bVer 8\.0\.46\b", version.stdout), "MySQL 8.0.46 required")
    number = port()
    command = [daemon, "--no-defaults", "--no-monitor", f"--basedir={daemon.parents[1]}",
               f"--datadir={root / 'mysql'}", "--console", "--mysqlx=OFF", "--innodb-buffer-pool-size=64M"]
    try:
        env.start("initialize", command + ["--initialize-insecure"])
        env.start("mysql", command + [f"--bind-address={HOST}", f"--port={number}"], number)
        password = secret()
        reader = secret()
        migrations = platform / "workbench-service/src/main/resources/db/migration"
        sql = [f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{secret()}';",
               "CREATE DATABASE gewuworkbench CHARACTER SET utf8mb4;", "USE gewuworkbench;"]
        sql.extend(path.read_text(encoding="utf-8-sig") for path in sorted(migrations.glob("V*.sql")))
        sql.extend([f"CREATE USER 'trial'@'{HOST}' IDENTIFIED BY '{password}';",
                    f"GRANT SELECT,INSERT,UPDATE ON gewuworkbench.* TO 'trial'@'{HOST}';",
                    f"CREATE USER 'trial_reader'@'{HOST}' IDENTIFIED BY '{reader}';",
                    f"GRANT SELECT ON gewuworkbench.* TO 'trial_reader'@'{HOST}';"])
        # 客户端异常可能带回建用户的原始语句，只输出固定阶段。临时库由 env.start 确认监听归属。
        client = subprocess.run([daemon.with_name("mysql.exe"), "--no-defaults", "--protocol=TCP", "-h", HOST,
                                 "-P", str(number), "-uroot", "--default-character-set=utf8mb4"],
                                env=env.env, input="\n".join(sql).encode(), capture_output=True,
                                creationflags=subprocess.CREATE_NO_WINDOW)
        check(client.returncode == 0, "isolated database preparation failed")
        print("MySQL 8.0.46 isolated database ready", flush=True)
        run_tests(env, number, password, reader, settings, cache)
    finally:
        env.close()
        print("isolated children stopped", flush=True)


if __name__ == "__main__":
    settings = (platform / "build-support/maven-central.settings.xml").resolve(strict=True)
    cache = (Path(sys.argv[2]) if len(sys.argv) > 2 else Path.home() / ".m2/repository").resolve(strict=True)
    check(settings.is_file() and (cache / "org/springframework/boot").is_dir(), "offline cache required")
    target = platform / "workbench-service/target"
    target.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target) as folder:
        verify(Path(folder), Path(sys.argv[1]).resolve(strict=True), settings, cache)
