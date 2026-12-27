"""独占本机临时 MySQL，复用回环端口及子进程归属检查。仅操作新建的 gewuworkbench。"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

platform = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(platform / "build-support/local-integration"))
from fixture import Environment, HOST, port, secret


def verify(root, daemon):
    env = Environment(root, None)
    number = port()
    command = [daemon, "--no-defaults", "--no-monitor", f"--basedir={daemon.parents[1]}",
               f"--datadir={root / 'mysql'}", "--console", "--mysqlx=OFF", "--innodb-buffer-pool-size=64M"]
    try:
        env.start("initialize", command + ["--initialize-insecure"])
        env.start("mysql", command + [f"--bind-address={HOST}", f"--port={number}"], number)
        password = secret()
        migrations = platform / "workbench-service/src/main/resources/db/migration"
        sql = [f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{secret()}';",
               "CREATE DATABASE gewuworkbench CHARACTER SET utf8mb4;", "USE gewuworkbench;"]
        sql.extend(path.read_text(encoding="utf-8-sig") for path in sorted(migrations.glob("V*.sql")))
        sql.extend([f"CREATE USER 'trial'@'{HOST}' IDENTIFIED BY '{password}';",
                    f"GRANT SELECT,INSERT,UPDATE ON gewuworkbench.* TO 'trial'@'{HOST}';"])
        subprocess.run([daemon.with_name("mysql.exe"), "--no-defaults", "--protocol=TCP", "-h", HOST, "-P",
                        str(number), "-uroot", "--default-character-set=utf8mb4"], check=True,
                       input="\n".join(sql).encode(), creationflags=subprocess.CREATE_NO_WINDOW)
        subprocess.run(["mvn.cmd", "-o", "-B", "-ntp", "-pl", "workbench-service", "-am", "test",
                        "-Dtest=TrialStoreIT", "-Dsurefire.failIfNoSpecifiedTests=false"], check=True,
                       env=os.environ | {"TRIAL_TEST_PORT": str(number), "TRIAL_TEST_PASSWORD": password},
                       cwd=platform, creationflags=subprocess.CREATE_NO_WINDOW)
    finally:
        env.close()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=platform / "workbench-service/target") as folder:
        verify(Path(folder), Path(sys.argv[1]).resolve(strict=True))
