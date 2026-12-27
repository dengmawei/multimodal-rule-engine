"""仅为本轮创建随机回环 MySQL，按原文件安装增量，关闭后清理临时卷。"""
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time

service = Path(__file__).resolve().parents[4]
server = Path(os.environ["MYSQLD"]).resolve(strict=True)
if "Ver 8.0." not in subprocess.check_output([server, "--version"], text=True):
    raise RuntimeError("MySQL 8.0 required")
with socket.socket() as listener:
    listener.bind(("127.0.0.1", 0))
    port = listener.getsockname()[1]

with tempfile.TemporaryDirectory(dir=service / "target") as temp:
    root = Path(temp)
    secret = secrets.token_hex(24)
    admin_secret = secrets.token_hex(24)
    command = [server, "--no-defaults", "--no-monitor", "--mysqlx=OFF", "--console",
               "--innodb-buffer-pool-size=64M", f"--basedir={server.parents[1]}",
               f"--datadir={root / 'data'}"]
    subprocess.run(command + ["--initialize-insecure"], check=True)
    init = root / "init.sql"
    init.write_text(f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{admin_secret}';\n"
                    "CREATE DATABASE run_test;\n"
                    f"CREATE USER 'run_test'@'127.0.0.1' IDENTIFIED BY '{secret}';\n"
                    "GRANT SELECT,INSERT,UPDATE ON run_test.* TO 'run_test'@'127.0.0.1';\n", encoding="ascii")
    auth = root / "client.cnf"
    auth.write_text(f"[client]\nuser=root\npassword={admin_secret}\nhost=127.0.0.1\nport={port}\n", encoding="ascii")
    options = [f"--defaults-file={auth}", "--protocol=TCP"]
    mysql = server.with_name("mysql.exe")
    admin = server.with_name("mysqladmin.exe")
    process = subprocess.Popen(command + ["--bind-address=127.0.0.1", f"--port={port}", f"--init-file={init}"])
    try:
        for attempt in range(90):
            if process.poll() is not None:
                raise RuntimeError("MySQL startup failed")
            if subprocess.run([mysql, *options, "-e", "SELECT VERSION()"], stderr=subprocess.DEVNULL).returncode == 0:
                break
            time.sleep(1)
        else:
            raise TimeoutError("MySQL startup")
        init.unlink()
        ddl = service / "src/main/resources/db/migration/V046__managed_run_transfer.sql"
        subprocess.run([mysql, *options, "--default-character-set=utf8mb4", "run_test"],
                       input=ddl.read_bytes(), check=True)
        subprocess.run(["mvn.cmd", "-o", "-B", "-ntp", "-pl", "control-service", "-am", "test",
                        "-Dtest=ManagedRunLifecycleTest,ManagedRunMysqlProbe",
                        "-Dsurefire.failIfNoSpecifiedTests=false"], check=True, cwd=service.parent,
                       env=dict(os.environ, RUN_TEST_PORT=str(port), RUN_TEST_SECRET=secret))
    finally:
        if process.poll() is None:
            subprocess.run([admin, *options, "shutdown"], timeout=90, check=True)
            process.wait(timeout=30)
