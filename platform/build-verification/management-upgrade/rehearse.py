"""仅使用本机新建的独占 MySQL 8.0。拒绝外部地址、存量库及原库覆盖恢复。"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile

import pymysql

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "build-support/local-integration"))
from fixture import Environment, HOST, PLATFORM, check, digest, write
from storage import start_mysql
from upgrade_rehearsal import apply
from samples import PENDING, RowMismatch, insert, legacy, verify
import alarm_delivery

# M2 b47cce4 末版、当前末版、当前表数。新增迁移必须先补齐旧数据及回退预期。
BOUNDARIES = {
    "package": (21, 21, 25),
    "control": (45, 47, 79),
    "workbench": (7, 8, 16),
    "asset": (9, 10, 26),
}
# 固定旧库输入，避免用改写后的历史脚本同时生成基准和对照。仅统一文本换行。
M2_DDL = {
    "package": "e3f8e85ad513a3fdeb19a8b74ba1cf90063dd9a324cb6e154a8e3f22d8f0b83c",
    "control": "d42653092118f7aa67f690637e50e8dcd858222382a7ad9dca87c4f30e8f4afb",
    "workbench": "80afc8f527a8843e52cf35379983c6a885cae4e5a3eb005fab4466f9c568293c",
    "asset": "27c93c5858ef7706057259f5141e9e5fe76a97c53873958cdfdb631fbe28cf23",
}


def migrations(role, *, stage=None):
    folder = PLATFORM / (role + "-service") / "src/main/resources/db/migration"
    files = sorted(folder.glob("*.sql"))
    if role == "control":
        files = alarm_delivery.control_paths(files, stage=stage)
    check((role == "control" or len(files) == BOUNDARIES[role][1]) and all(
        path.name.startswith(f"V{i:03}__") for i, path in enumerate(files, 1)), "migration sequence: " + role)
    original = files[:BOUNDARIES[role][0]]
    fingerprint = digest(b"".join((p.name + "\0" + p.read_text(encoding="utf-8") + "\0").encode()
                                  for p in original))
    check(fingerprint == M2_DDL[role], "historical migration drift: " + role)
    return files


class Backups:
    def __init__(self, env, number, password):
        self.env = env
        self.config = write(env.root / "client.cnf",
                            f"[client]\nhost={HOST}\nport={number}\nuser=root\npassword={password}\n"
                            "protocol=tcp\ndefault-character-set=utf8mb4\n")

    def client(self, tool, *args, data=None):
        # 隔离用户的 login-path 与默认连接，密码只存在本轮临时文件中。
        binary = self.env.tools.mysql.with_name(tool + ".exe")
        isolated = self.env.env | {"MYSQL_TEST_LOGIN_FILE": str(self.env.root / "unused.login")}
        return subprocess.run([binary, "--defaults-file=" + str(self.config), *args],
                              cwd=self.env.root, env=isolated, input=data, stdout=subprocess.PIPE,
                              check=True, timeout=90, creationflags=subprocess.CREATE_NO_WINDOW).stdout

    def capture(self, cursor, schema):
        content = self.client("mysqldump", "--single-transaction", "--set-gtid-purged=OFF",
                              "--skip-comments", "--skip-add-drop-table", "--order-by-primary",
                              "--hex-blob", schema)
        # 与历史演练相同，仅消除再导出时的显式字符集拼写差异，实际字符集与排序规则另计入摘要。
        cursor.execute("SELECT table_name,column_name,character_set_name,collation_name "
                       "FROM information_schema.columns WHERE table_schema=%s ORDER BY table_name,ordinal_position",
                       (schema,))
        columns = json.dumps(cursor.fetchall()).encode()
        canonical = re.sub(rb"(?m)^(  `[^`]+` [^\r\n]*?) CHARACTER SET (\w+) COLLATE (\2_\w+)",
                           rb"\1 COLLATE \3", content)
        return content, digest(columns + b"\n" + canonical)

    def restore(self, cursor, schema, backup):
        content, expected = backup
        create(cursor, schema)
        self.client("mysql", "--binary-mode", schema, data=content)
        check(self.capture(cursor, schema)[1] == expected, "restore mismatch: " + schema)


def create(cursor, schema):
    cursor.execute(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4")
    cursor.execute(f"USE {schema}")


def replay(cursor, role, files):
    # 检查已升级库的误重放行为。仅明确的同名表错误为预期，连接失败或其他错误原样抛出。
    if role in ("asset", "control"):
        for path in files:
            try:
                apply(cursor, [path])
            except pymysql.MySQLError as exc:
                if exc.args[0] != 1050:
                    raise
            else:
                raise AssertionError("expected duplicate table: " + path.name)
        return "rejected-1050"
    apply(cursor, files)
    return "unchanged"


def check_protection(cursor, role):
    if role == "asset":
        # 维护脚本通过结果集拒绝归档。执行成功或表名未变，单独看都不能证明命中了保护分支。
        script = PLATFORM / "asset-service/maintenance/archive-metering.sql"
        cursor.execute(script.read_text(encoding="utf-8-sig"))
        results = []
        while True:
            if cursor.description:
                results.append((cursor.description[0][0], cursor.fetchall()))
            if not cursor.nextset():
                break
        check(results == [("rollback_blocked", (("ACTIVE_RESOURCE_HOLDS",),))], "archive guard")
        return "ACTIVE_RESOURCE_HOLDS"
    if role == "workbench":
        # V008 的 IF NOT EXISTS 不会检查既有表的约束。同一主体重试且报告号改变时仍须命中请求唯一键。
        table, row = PENDING[role]
        try:
            insert(cursor, table, (*row[:5], "00000000-0000-4000-8000-000000000002", *row[6:]))
        except pymysql.IntegrityError as exc:
            if exc.args[0] != 1062 or "uq_isolated_trial_request" not in exc.args[1]:
                raise
            return "duplicate-request-1062"
        raise AssertionError("duplicate trial accepted")


def exercise(cursor, backups, role, paths):
    end, _, tables = BOUNDARIES[role]
    alarm = role == "control" and len(paths) == 48
    if alarm:
        tables = 80
    changes = paths[end:]
    source = role + "_source"
    create(cursor, source)
    seeds = list(legacy(role))
    for version, path in enumerate(paths[:end], 1):
        apply(cursor, [path])
        for start, table, row in seeds:
            if start == version:
                insert(cursor, table, row)

    verify(cursor, role, upgraded=False)
    before = backups.capture(cursor, source)
    details = {}
    if alarm:
        apply(cursor, changes[:-1])
        verify(cursor, role, upgraded=True)
        details["alarmDelivery"] = alarm_delivery.exercise(cursor, backups, source, paths[-1])
        apply(cursor, changes[-1:])
    else:
        apply(cursor, changes)
    verify(cursor, role, upgraded=True)
    cursor.execute("SELECT COUNT(*), SUM(engine='InnoDB') FROM information_schema.tables "
                   "WHERE table_schema=DATABASE()")
    check(cursor.fetchone() == (tables, tables), "table or engine mismatch: " + role)
    upgraded = backups.capture(cursor, source)

    # 升级后已有新写入时，必须另存新库。旧副本只作停写时点验证，不授权切换写入方。
    insert(cursor, *PENDING[role])
    verify(cursor, role, upgraded=True, pending=True)
    retained = backups.capture(cursor, source)
    check(retained[1] != upgraded[1], "new writes invisible: " + role)

    preserved = role + "_retained"
    backups.restore(cursor, preserved, retained)
    verify(cursor, role, upgraded=True, pending=True)
    behavior = replay(cursor, role, changes or paths[-1:])
    protection = check_protection(cursor, role)
    verify(cursor, role, upgraded=True, pending=True)
    check(backups.capture(cursor, preserved)[1] == retained[1], "replay modified data: " + role)

    rollback = role + "_rollback"
    backups.restore(cursor, rollback, before)
    verify(cursor, role, upgraded=False)
    apply(cursor, changes)
    verify(cursor, role, upgraded=True)
    repeated = backups.capture(cursor, rollback)[1]
    check(repeated == upgraded[1], "repeat upgrade drift: " + role)
    # 同版表结构也可能缺少切换后的新责任。用同一逐行核验器确认旧副本不能替代新版备份。
    try:
        verify(cursor, role, upgraded=True, pending=True)
    except RowMismatch as exc:
        if exc.args != (PENDING[role][0],):
            raise
    else:
        raise AssertionError("stale backup accepted: " + role)
    check(backups.capture(cursor, source)[1] == retained[1], "original overwritten: " + role)
    return dict(m2=end, migrations=[path.name for path in changes], tables=tables,
                legacyRows=len(seeds), before=before[1], upgraded=upgraded[1], retained=retained[1],
                replay=behavior, restoredBoth=True, repeatFromBackup=repeated,
                staleBackupRejectedFor=PENDING[role][0], **details, **({"guard": protection} if protection else {}))


def run(env):
    # 先固定全部输入再初始化临时实例。外部版本只接受指定提交，绝不向仓库迁移目录写入。
    stage = env.root if env.tools.control_revision else None
    plans = {role: migrations(role, stage=stage) for role in BOUNDARIES}
    number, password, connect = start_mysql(env)
    backups = Backups(env, number, password)
    with connect("root", password) as db, db.cursor() as cursor:
        cursor.execute("SELECT VERSION(), @@datadir")
        version, directory = cursor.fetchone()
        check(version.startswith("8.0.") and Path(directory).samefile(env.root / "mysql"),
              "expected private MySQL 8.0")
        report = {"mysql": version, "schemas": {role: exercise(cursor, backups, role, paths)
                                                for role, paths in plans.items()}}
        if len(plans["control"]) == 48:
            report["controlInput"] = dict(source=env.tools.control_revision or "local",
                                          prefix=alarm_delivery.PREFIX_SHA256, migration=alarm_delivery.SHA256)
        return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mysql", required=True, type=lambda value: Path(value).resolve(strict=True))
    parser.add_argument("--control-revision", choices=[alarm_delivery.REVISION],
                        help="只从这个已核提交读取 V048。省略时严格核对本地迁移目录与已跟踪版本。")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="management-upgrade-") as root:
        lab = Environment(Path(root), args)
        try:
            report = run(lab)
        finally:
            lab.close()
    print(json.dumps(report, indent=2))
