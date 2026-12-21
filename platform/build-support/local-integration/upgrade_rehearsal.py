"""本机独占 MySQL。验证旧库升级、备份回退和从原备份再次升级，禁止接入已有实例。"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import tempfile

from fixture import Environment, HOST, PLATFORM, check, digest, write
from storage import start_mysql

# M0 联验末版的迁移边界。资产库首次创建，工作台没有新增脚本。
BASELINE = {"package": 20, "control": 43, "workbench": 6, "asset": 0}


def apply(cursor, paths):
    for path in paths:
        if path.name == "V002__wp01_t02_use_holder.sql":
            cursor.execute("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                           "AND table_name='package_material_reference' AND column_name IN ('holder_id','purpose')")
            check(cursor.fetchone() == (2,), "incomplete package baseline")
            continue
        cursor.execute(path.read_text(encoding="utf-8-sig"))
        while cursor.nextset():
            pass


def rehearse(env):
    number, password, connect = start_mysql(env)
    credentials = write(env.root / "local.cnf",
                        f"[client]\nhost={HOST}\nport={number}\nuser=root\npassword={password}\nprotocol=tcp\n")

    def client(tool, *args, data=None):
        return subprocess.run([env.tools.mysql.with_name(tool + ".exe"), "--defaults-file=" + str(credentials),
                               *args], input=data, stdout=subprocess.PIPE, check=True, timeout=90,
                              creationflags=subprocess.CREATE_NO_WINDOW).stdout

    def dump(schema):
        return client("mysqldump", "--single-transaction", "--set-gtid-purged=OFF", "--skip-comments",
                      "--skip-add-drop-table", "--order-by-primary", "--hex-blob", schema)

    def snapshot(schema, content):
        # MySQL 再导出时会将列排序规则隐含的字符集写成显式声明。
        # 逐列核实实际字符集和排序规则，只统一列定义的这个拼写差异，数据行逐字节比对。
        cursor.execute("SELECT table_name,column_name,character_set_name,collation_name "
                       "FROM information_schema.columns WHERE table_schema=%s ORDER BY table_name,ordinal_position",
                       (schema,))
        columns = json.dumps(cursor.fetchall()).encode()
        ddl = re.sub(rb"(?m)^(  `[^`]+` [^\r\n]*?) CHARACTER SET (\w+) COLLATE (\2_\w+)",
                     rb"\1 COLLATE \3", content)
        return digest(columns + b"\n" + ddl)

    report = {}
    with connect("root", password) as db, db.cursor() as cursor:
        cursor.execute("SELECT VERSION()")
        report["mysql"] = cursor.fetchone()[0]
        check(report["mysql"].startswith("8.0."), "MySQL 8.0 required")
        for role, end in BASELINE.items():
            folder = PLATFORM / (role + "-service") / "src/main/resources/db/migration"
            files = sorted(folder.glob("V*.sql"))
            check(len(files) >= end and all(p.name.startswith(f"V{i:03}__") for i, p in enumerate(files, 1)),
                  "migration gap")
            source = role + "_source"
            cursor.execute(f"CREATE DATABASE {source} CHARACTER SET utf8mb4")
            cursor.execute(f"USE {source}")
            apply(cursor, files[:end])
            if role == "package":
                cursor.execute("INSERT INTO package_graph_reference VALUES "
                               "('ref','tenant','org','space','actor','svc','request','graph',%s,'mean',"
                               "1,'catalog','origin','validation','material','ACTIVE',CURRENT_TIMESTAMP(6))",
                               ("sha256:" + "a" * 64,))
            before = dump(source)
            original = snapshot(source, before)
            apply(cursor, files[end:])
            after = dump(source)
            cursor.execute("SELECT COUNT(*),SUM(engine='InnoDB') FROM information_schema.tables "
                           "WHERE table_schema=DATABASE()")
            tables, innodb = cursor.fetchone()
            check(tables > 0 and innodb == tables, "invalid storage engine")
            if role == "package":
                cursor.execute("SELECT reference_id,graph_id,material_use_id,state,purpose FROM package_graph_reference")
                reference, = cursor.fetchall()
                check(reference == ("ref", "graph", "material", "ACTIVE", "GRAPH"), "reference drift")
                report["reference"] = reference

            expected = snapshot(source, after)
            # 分别恢复两个时点到全新库。旧备份还必须可重新升级。
            for suffix, backup in (("rollback", before), ("restore", after)):
                target = role + "_" + suffix
                cursor.execute(f"CREATE DATABASE {target} CHARACTER SET utf8mb4")
                client("mysql", "--binary-mode", target, data=backup)
                check(snapshot(target, dump(target)) == (original if suffix == "rollback" else expected),
                      "restore mismatch: " + target)
                if suffix == "rollback":
                    cursor.execute(f"USE {target}")
                    apply(cursor, files[end:])
                    check(snapshot(target, dump(target)) == expected, "upgrade mismatch: " + target)
            report[role] = dict(baseline=end, upgrade=[path.name for path in files[end:]], tables=tables,
                                before=original, after=expected, restore=True, reapply=True)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mysql", type=lambda path: Path(path).resolve(), required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="mysql-upgrade-") as folder:
        env = Environment(Path(folder), args)
        try:
            evidence = rehearse(env)
        finally:
            env.close()
    print(json.dumps(evidence, indent=2))
