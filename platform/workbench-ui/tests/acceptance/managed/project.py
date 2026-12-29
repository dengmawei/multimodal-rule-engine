"""Windows 离线联验。沿用 control-service/run-transfer 的一次性 MySQL 环境，不接已有实例。"""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

here = Path(__file__).resolve().parent
ui = here.parents[2]
control = ui.parent / "control-service"
report = control / "target/surefire-reports/TEST-io.gewu.platform.control.application.ManagedRunLifecycleTest.xml"
cp = ET.parse(report).find(".//property[@name='java.class.path']").attrib["value"]
if str(control / "target/test-classes") not in cp:
    raise RuntimeError("请在同一工作区复跑控制服务测试")
server = Path(os.environ["MYSQLD"]).resolve(strict=True)
if "Ver 8.0." not in subprocess.check_output([server, "--version"], text=True):
    raise RuntimeError("MySQL 8.0 required")
with socket.socket() as listener:
    listener.bind(("127.0.0.1", 0))
    port = listener.getsockname()[1]


def run(*args, **options):
    subprocess.run(args, check=True, cwd=control, **options)


with tempfile.TemporaryDirectory(dir=ui / "node_modules") as tmp:
    root = Path(tmp)
    arg = root / "classpath.args"
    arg.write_text('-cp "' + (tmp + ";" + cp).replace("\\", "/") + '"', encoding="utf-8")
    run("javac", "--release", "17", "-encoding", "UTF-8", "-parameters", "@" + str(arg),
        "-d", root, here / "ManagedProjection.java")
    admin_secret, password = secrets.token_hex(24), secrets.token_hex(24)
    init = root / "init.sql"
    init.write_text(f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{admin_secret}';\n"
                    "CREATE DATABASE run_test;\n"
                    f"CREATE USER 'run_test'@'127.0.0.1' IDENTIFIED BY '{password}';\n"
                    "GRANT SELECT,INSERT,UPDATE ON run_test.* TO 'run_test'@'127.0.0.1';\n", encoding="ascii")
    auth = root / "client.cnf"
    auth.write_text(f"[client]\nuser=root\npassword={admin_secret}\nhost=127.0.0.1\nport={port}\n", encoding="ascii")
    options = [f"--defaults-file={auth}", "--protocol=TCP"]
    mysql = server.with_name("mysql.exe")
    command = [server, "--no-defaults", "--no-monitor", "--mysqlx=OFF", "--console",
               "--innodb-buffer-pool-size=64M", f"--basedir={server.parents[1]}", f"--datadir={root / 'data'}"]
    run(*command, "--initialize-insecure")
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
        ddl = control / "src/main/resources/db/migration/V046__managed_run_transfer.sql"
        run(mysql, *options, "--default-character-set=utf8mb4", "run_test", input=ddl.read_bytes())
        out = root / "projection.json"
        run("java", "@" + str(arg), "io.gewu.platform.control.application.ManagedProjection", out,
            env=dict(os.environ, RUN_TEST_PORT=str(port), RUN_TEST_SECRET=password))
        samples = json.loads(out.read_text(encoding="utf-8"))
    finally:
        if process.poll() is None:
            run(server.with_name("mysqladmin.exe"), *options, "shutdown", timeout=90)
            process.wait(timeout=30)

target = ui / "tests/fixtures/managed-transfer.json"
target.write_text(json.dumps(samples, indent=2, sort_keys=True) + "\n", encoding="utf-8", newline="\n")
print("Projected", len(samples), "read-only samples")
