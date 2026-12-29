"""仅为本轮创建随机回环 MySQL，按原文件安装增量，关闭后清理临时卷。"""
from contextlib import contextmanager
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import tempfile
import time
import sys
import xml.etree.ElementTree as ET

service = Path(__file__).resolve().parents[4]
worker = service.parent / "worker-service"


def test_path(module, test):
    suite = module / f"target/surefire-reports/TEST-{test}.xml"
    return ET.parse(suite).find("./properties/property[@name='java.class.path']").attrib["value"]


def partition_restart(env, root, phases):
    # 每阶段启动新 JVM，只共享本轮独占库。不传递许可、原批或预期前沿，也不引入 Worker。
    package = "io.gewu.platform.control.application."
    cp = test_path(service, package + "PartitionRestartTest")
    paths = {Path(entry).resolve() for entry in cp.split(os.pathsep)}
    if not {service / "target/classes", service / "target/test-classes"} <= paths:
        raise RuntimeError("current control test build required")
    args = root / "control.args"
    args.write_text('-cp "' + cp.replace(chr(92), "/") + '"', encoding="utf-8")
    for phase in phases:
        expected = {"before-commit": 71, "after-commit": 72}.get(phase, 0)
        child = subprocess.run(["java", "-Dfile.encoding=UTF-8", "@" + str(args),
                                package + "PartitionRestartMysqlProbe", phase],
                               cwd=service, env=env, timeout=90, stdout=subprocess.PIPE if expected else None)
        if child.returncode != expected:
            raise RuntimeError(f"{phase} expected exit {expected}, got {child.returncode}")
        if expected:
            marker = f"partition-cut {phase} writes=verified".encode("ascii")
            if child.stdout.splitlines().count(marker) != 1:
                raise RuntimeError(f"{phase} missing transaction marker")
        print(f"partition-restart {phase} OK exit={child.returncode}", flush=True)


@contextmanager
def running_database(command, options, init=None):
    # 只管理本轮启动的进程。重开沿用原卷和本轮口令，不再传入初始化文件。
    launch = command + ["--bind-address=127.0.0.1", f"--port={port}"]
    if init is not None:
        launch.append(f"--init-file={init}")
    process = subprocess.Popen(launch)
    try:
        for attempt in range(90):
            if process.poll() is not None:
                raise RuntimeError("MySQL startup failed")
            if subprocess.run([mysql, *options, "-e", "SELECT VERSION()"], stderr=subprocess.DEVNULL).returncode == 0:
                break
            time.sleep(1)
        else:
            raise TimeoutError("MySQL startup")
        yield
    finally:
        if process.poll() is None:
            subprocess.run([admin, *options, "shutdown"], timeout=90, check=True)
            if process.wait(timeout=30) != 0:
                raise RuntimeError("MySQL shutdown failed")
        else:
            raise RuntimeError("MySQL exited before requested shutdown")


def joint(env):
    # 只在探针进程合并两端测试类路径，正式服务保持独立依赖。
    name = "io.gewu.platform.control.application"
    control_cp = test_path(service, name + ".ManagedRunLifecycleTest")
    worker_cp = test_path(worker, "io.gewu.platform.worker.ingress.PartitionExecutionTest")
    out = service / "target/worker-transfer"
    out.mkdir(exist_ok=True)
    # ControlPersistence 扫描全部 mapper 资源。只引入 Worker 的原编译类，避免混入其 ClickHouse Mapper。
    classes = worker / "target/classes"
    original = worker_cp.split(os.pathsep)
    if classes not in map(Path, original):
        raise RuntimeError("worker test classpath must use the exploded build")
    code = out / "worker-classes.jar"
    subprocess.run(["jar", "--create", "--file", code, "-C", classes, "io"], check=True)
    needed = [str(code) if Path(item) == classes else item for item in original]
    cp = os.pathsep.join(dict.fromkeys([str(out), *control_cp.split(os.pathsep), *needed]))
    args = out / "classpath.args"
    args.write_text('-cp "' + cp.replace(chr(92), "/") + '"', encoding="utf-8")
    source = Path(__file__).with_name("WorkerTransferProbe.java").resolve()
    subprocess.run(["javac", "-encoding", "UTF-8", "@" + str(args), "-d", out, source], check=True, cwd=service)
    subprocess.run(["java", "-Dfile.encoding=UTF-8", "@" + str(args), name + ".WorkerTransferProbe"],
                   check=True, cwd=service, env=env)


def prepare_lease(root, dependencies):
    # 使用两次独立离线编译生成的测试依赖清单。仅夹具合并类路径，排除 Worker Mapper。
    work = root / "w"
    out = work / "target"
    out.mkdir(parents=True)
    calendar = Path("contract-json/src/test/resources/metering-calendar/v1/calendar-v3.json")
    (root / calendar).parent.mkdir(parents=True)
    (root / calendar).write_bytes((service.parent / calendar).read_bytes())
    entries = [out, service / "target/test-classes", service / "target/classes"]
    for kind in ("classes", "test-classes"):
        classes = worker / "target" / kind
        code = out / (kind + ".jar")
        subprocess.run(["jar", "--create", "--file", code, "-C", classes, "io"], check=True)
        entries.append(code)
    for path in dependencies:
        entries.extend(Path(item) for item in Path(path).read_text(encoding="utf-8").strip().split(os.pathsep))
    if any(not entry.is_absolute() or not entry.exists() for entry in entries):
        raise RuntimeError("current offline test classpaths required")
    cp = os.pathsep.join(dict.fromkeys(entry.as_posix() for entry in entries))
    args = out / "lease.args"
    args.write_text(f'-cp "{cp}"', encoding="utf-8")
    sources = [Path(__file__).resolve().with_name(name + ".java")
               for name in ("DeliveryLeaseProbe", "DeliveryLeaseRecovery")]
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "@" + str(args), "-d", out, *sources],
                   cwd=work, check=True)
    return work, args


def prepare_alarm(root, dependencies):
    # 本模式只接入本次编译的控制模块，不能借 Worker 测试类或旧报告提供控制端原件。
    entries = [service / "target/test-classes", service / "target/classes"]
    entries.extend(Path(item) for item in Path(dependencies).read_text(encoding="utf-8").strip().split(os.pathsep))
    if any(not entry.is_absolute() or not entry.exists() for entry in entries):
        raise RuntimeError("current control test classpath required")
    cp = os.pathsep.join(entry.as_posix() for entry in entries)
    args = root / "alarm.args"
    args.write_text(f'-cp "{cp}"', encoding="utf-8")
    return args


def run_probe(env, work, args, case, prefix):
    # 只转发本探针的合成证据。异常只保留类型和用例位置，不转发运行配置或授权原件。
    child = subprocess.run(["java", "-Xmx256m", "-Dfile.encoding=UTF-8", "@" + str(args), case],
                           cwd=work, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    lines = child.stdout.decode("utf-8", errors="replace").splitlines()
    for line in lines:
        if re.fullmatch(prefix + r" [a-zA-Z0-9,._:= -]+", line):
            print(line, flush=True)
    if child.returncode or lines.count(prefix + " verified") != 1:
        for line in lines:
            location = re.search(r"(?:DeliveryLease(?:Probe|Recovery)|AlarmLedgerMysqlProbe|AlarmMysqlSample)\.java:\d+", line)
            failure = re.search(r"\b[A-Za-z]+(?:Exception|Error)\b", line)
            if location or failure:
                print(prefix, "failure", (location or failure).group())
        raise RuntimeError(prefix + " verification incomplete")


lease = len(sys.argv) == 4 and sys.argv[1] == "--delivery-lease"
alarm = len(sys.argv) == 3 and sys.argv[1] == "--alarm-ledger"
if not (lease or alarm) and sys.argv[1:] not in ([], ["--worker"], ["--partition-restart"], ["--partition-interrupt"]):
    raise ValueError("expected no arguments, --worker, --partition-restart, --partition-interrupt "
                     "--alarm-ledger CONTROL_DEPS or --delivery-lease CONTROL_DEPS WORKER_DEPS")
with_worker = sys.argv[1:] == ["--worker"]
restart = sys.argv[1:] == ["--partition-restart"]
interrupt = sys.argv[1:] == ["--partition-interrupt"]
if (with_worker or lease) and not (Path(os.environ["GEWU_JOURNAL_KAFKA_LIBS"]) / "kafka_2.13-4.1.2.jar").is_file():
    raise FileNotFoundError("Kafka 4.1.2 test libraries required")
service.joinpath("target").mkdir(exist_ok=True)
server = Path(os.environ["MYSQLD"]).resolve(strict=True)
if "Ver 8.0." not in subprocess.check_output([server, "--no-defaults", "--version"], text=True):
    raise RuntimeError("MySQL 8.0 required")
with socket.socket() as listener:
    listener.bind(("127.0.0.1", 0))
    port = listener.getsockname()[1]

parent = (service.parent if lease or alarm else service) / "target"
parent.mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(dir=parent) as temp:
    root = Path(temp)
    if lease:
        work, args = prepare_lease(root, sys.argv[2:])
    elif alarm:
        args = prepare_alarm(root, sys.argv[2])
    secret = secrets.token_hex(24)
    admin_secret = secrets.token_hex(24)
    command = [server, "--no-defaults", "--no-monitor", "--mysqlx=OFF", "--console",
               "--innodb-buffer-pool-size=64M", f"--basedir={server.parents[1]}",
               f"--datadir={root / 'data'}"]
    if restart or interrupt or lease or alarm:
        command.extend([f"--tmpdir={root}", "--secure-file-priv=NULL"])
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
    with running_database(command, options, init):
        init.unlink()
        ddl = service / "src/main/resources/db/migration/V046__managed_run_transfer.sql"
        subprocess.run([mysql, *options, "--default-character-set=utf8mb4", "run_test"],
                       input=ddl.read_bytes(), check=True)
        subprocess.run([mysql, *options, "--default-character-set=utf8mb4", "run_test"],
                       input=ddl.with_name("V047__managed_partition_authority.sql").read_bytes(), check=True)
        env = dict(os.environ, RUN_TEST_PORT=str(port), RUN_TEST_SECRET=secret)
        if alarm:
            subprocess.run([mysql, *options, "--default-character-set=utf8mb4", "run_test"],
                           input=ddl.with_name("V048__managed_alarm_delivery.sql").read_bytes(), check=True)
            run_probe(env, root, args, "io.gewu.platform.control.application.AlarmLedgerMysqlProbe", "alarm")
        elif lease:
            run_probe(env, work, args, "io.gewu.platform.worker.commit.DeliveryLeaseRecovery", "lease")
        elif interrupt:
            identity = (root / "data/auto.cnf").read_bytes()
            partition_restart(env, root, ("register", "before-commit", "verify-rollback", "after-commit"))
        elif restart:
            partition_restart(env, root, ("register", "rollback", "move", "readback"))
        elif with_worker:
            joint(env)
        else:
            subprocess.run(["mvn.cmd", "-o", "-B", "-ntp", "-pl", "control-service", "-am", "test",
                            "-Dtest=ManagedRunLifecycleTest,ManagedRunMysqlProbe",
                            "-Dsurefire.failIfNoSpecifiedTests=false"], check=True, cwd=service.parent, env=env)
    if interrupt:
        with running_database(command, options):
            if not identity or identity != (root / "data/auto.cnf").read_bytes():
                raise RuntimeError("MySQL data directory identity changed")
            print("partition-database clean-shutdown same-volume reopen OK", flush=True)
            partition_restart(env, root, ("verify-commit",))
