"""仅创建本机临时 MySQL，基线版本生成合成数据，所有变更只在独立副本执行。"""
import argparse
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
LAB = HERE.parents[1] / "build-support/local-integration"
sys.path.insert(0, str(LAB))
from fixture import Environment, HOST, PLATFORM, check, properties, secret
from multi_role_snapshot import verify_digest
from storage import start_mysql

BASE = "7664da56f1246830e239f63b919f144f192426d2"
TABLES = ("asset_stream_revision", "acquisition_device", "acquisition_point",
          "asset_binding_snapshot", "asset_snapshot_reference", "asset_directory")


def compile_tools(env, libraries):
    # 旧版类和 XML 放在独立 classpath 首位，重跑同一份编辑与快照调用。
    raw = subprocess.check_output(["git", "archive", "--format=zip", BASE, "platform/asset-service/src/main"],
                                  cwd=PLATFORM.parent)
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        archive.extractall(env.root)
    legacy = env.root / "platform/asset-service/src/main"
    current = env.root / "current"
    old = env.root / "legacy"

    def compile_to(out, files):
        subprocess.run(["javac", "-encoding", "UTF-8", "-parameters", "-cp", str(libraries / "*"),
                        "-d", str(out), *map(str, files)], env=env.env, cwd=env.root, check=True, timeout=120)

    compile_to(old, (legacy / "java").rglob("*.java"))
    compile_to(current, [LAB / "MultiRolePersistence.java", HERE / "CatalogProbe.java",
                         HERE / "CatalogMigration.java", HERE / "AssetModelProbe.java",
                         HERE / "PointCommitProbe.java"])

    def run(name, *args, baseline=False, reject=None):
        paths = [current, libraries / "*"]
        if baseline:
            paths = [old, legacy / "resources", *paths]
        # 每步启动短生命周期 JVM，限制并行编译开销，保留驱动的 TLS 协商与全部断言。
        result = subprocess.run(env.java + ["-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                                           "-cp", os.pathsep.join(map(str, paths)), name, *map(str, args)],
                                env=env.env, cwd=env.root, timeout=150, stderr=subprocess.PIPE)
        error = result.stderr.decode("utf-8", errors="replace")
        if reject:
            check(result.returncode != 0 and reject in error, f"expected {reject}, got {error}")
            print("rejected", reject, flush=True)
        else:
            check(result.returncode == 0, error)

    return run


def rehearse(env, run):
    port, password, connect = start_mysql(env)
    schemas = ["asset_seed_" + env.id, "asset_copy_" + env.id]
    auth = secret()
    ddl = sorted((HERE.parent / "src/main/resources/db/migration").glob("V*.sql"))
    check(all(path.name.startswith(f"V{i:03}__") for i, path in enumerate(ddl, 1))
          and [path.name for path in ddl[3:6]] == [
              "V004__normalize_asset_directory.sql", "V005__source_catalog_sync.sql", "V006__asset_model.sql"],
          "DDL sequence")
    samples = PLATFORM / "contract-json/src/test/resources/asset-snapshot/v2"
    digests = [verify_digest(samples / f"snapshot-{i}.json") for i in (3, 4)]

    with connect("root", password) as db, db.cursor() as cur:
        def apply(path):
            cur.execute(path.read_text(encoding="utf-8-sig"))
            while cur.nextset():
                pass

        def scalar(sql):
            cur.execute(sql)
            return cur.fetchone()[0]

        def records(table):
            cur.execute("SELECT * FROM " + table)
            return sorted(cur.fetchall())

        def snapshot():
            return {name: records(name) for name in TABLES[:-1]}

        def upgrade_schema():
            # 空库和旧库副本使用同一顺序，校验两套功能表都存在，防止同号脚本被遗漏。
            for path in ddl[3:]:
                apply(path)
            cur.execute("SELECT table_name, engine FROM information_schema.tables WHERE table_schema=DATABASE()")
            tables = dict(cur.fetchall())
            expected = set(TABLES) | {
                "asset_template", "asset_template_point", "asset_instance", "asset_business_point",
                "asset_point_binding", "asset_group", "asset_group_member", "asset_group_snapshot",
                "asset_source_preview", "asset_source_point", "asset_template_release",
                "asset_attribute_definition", "asset_attribute_confirmation", "asset_relation",
                "asset_point_production", "asset_point_activity", "asset_resource_version",
                "asset_calendar_segment", "asset_calendar_default", "asset_resource_hold"}
            check(tables == dict.fromkeys(expected, "InnoDB"), f"schema mismatch: {tables}")
            print("schema", len(ddl), "migrations", len(tables), "InnoDB tables", flush=True)

        version = scalar("SELECT VERSION()")
        check(version.startswith("8.0."), version)
        # 仅限本轮创建的回环实例，为负载较高时的首次 TLS 握手留出时间。
        cur.execute("SET GLOBAL connect_timeout = 60")
        print("baseline", BASE, "MySQL", version, "loopback port", port, flush=True)
        cur.execute(f"CREATE USER 'asset'@'{HOST}' IDENTIFIED BY %s", (auth,))
        for index, schema in enumerate(schemas):
            cur.execute(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4")
            cur.execute(f"USE {schema}")
            for path in ddl[:3]:
                apply(path)
            cur.execute(f"GRANT SELECT,INSERT,UPDATE ON {schema}.* TO 'asset'@'{HOST}'")
            config = properties(env.root / (schema + ".properties"), {
                "jdbc.url": f"jdbc:mysql://{HOST}:{port}/{schema}?characterEncoding=UTF-8&allowPublicKeyRetrieval=true",
                "jdbc.username": "asset", "jdbc.password": auth})
            if env.tools.fresh:
                upgrade_schema()
                run("MultiRolePersistence", config, PLATFORM, "freeze", *digests)
                run("CatalogProbe", config, "seed")
                run("CatalogMigration", "verify", config)
                check(scalar("SELECT COUNT(*) FROM asset_group_snapshot") == 1, "v1 selector")
                check(scalar("SELECT COUNT(*) FROM asset_binding_snapshot") == 4, "both formats")
                # 仅在临时空库注入故障。追加实体、推进修订之后使终态更新失败，逐表核对回滚。
                revision = scalar("SELECT edit_count FROM asset_directory WHERE space_id='plant-a'")
                history = snapshot()
                run("AssetModelProbe", config, "reserve", revision)
                held = {name: records(name) for name in (
                    "asset_directory", "asset_instance", "asset_group", "asset_business_point",
                    "asset_point_production", "asset_point_activity")}
                cur.execute("""CREATE TRIGGER reject_binding BEFORE UPDATE ON asset_point_production
                               FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='INJECTED_BINDING_FAILURE'""")
                run("AssetModelProbe", config, "commit", revision, reject="INJECTED_BINDING_FAILURE")
                cur.execute("DROP TRIGGER reject_binding")
                check(held == {name: records(name) for name in held}, "partial point commit")
                run("CatalogMigration", "rollback", config, reject="MODEL_MIGRATION_REQUIRED")
                run("AssetModelProbe", config, "commit", revision)
                committed = {name: records(name) for name in held}
                check(len(committed["asset_business_point"]) == len(held["asset_business_point"]) + 1,
                      "mixed binding point count")
                run("AssetModelProbe", config, "recover", revision)
                run("CatalogMigration", "rollback", config, reject="MODEL_MIGRATION_REQUIRED")
                check(committed == {name: records(name) for name in held}, "query changed binding")
                check(history == snapshot(), "point commit changed historical references")
                print("PASS atomic rollback, restart, owner lookup and old reference protection", flush=True)
                run("MultiRolePersistence", config, PLATFORM, "recover", *digests)
                print("PASS fresh v1 selector and v2 recovery", flush=True)
                run("AssetModelProbe", config, PLATFORM)
                run("CatalogMigration", "rollback", config, reject="MODEL_MIGRATION_REQUIRED")
                return
            if index == 0:
                run("MultiRolePersistence", config, PLATFORM, "freeze", *digests, baseline=True)
                run("CatalogProbe", config, "seed", baseline=True)
                seed = {name: records(name) for name in TABLES}
            else:
                for name, rows in seed.items():
                    placeholders = ",".join(["%s"] * len(rows[0]))
                    cur.executemany(f"INSERT INTO {name} VALUES ({placeholders})", rows)
                    check(rows == records(name), "copy " + name)

        before = snapshot()
        print("copied", {name: len(rows) for name, rows in seed.items()}, flush=True)
        upgrade_schema()
        maintenance_auth = secret()
        cur.execute(f"CREATE USER 'asset_maintenance'@'{HOST}' IDENTIFIED BY %s", (maintenance_auth,))
        cur.execute(f"GRANT SELECT,INSERT,UPDATE,DELETE ON {schema}.* TO 'asset_maintenance'@'{HOST}'")
        migration = properties(env.root / "maintenance.properties", {
            "jdbc.url": f"jdbc:mysql://{HOST}:{port}/{schema}?characterEncoding=UTF-8&allowPublicKeyRetrieval=true",
            "jdbc.username": "asset_maintenance", "jdbc.password": maintenance_auth})
        run("CatalogProbe", config, "blocked")

        def migrate(op, reject=None):
            run("CatalogMigration", op, migration, reject=reject)
            check(before == snapshot(), "history or acquisition changed")

        def original():
            cur.execute("SELECT space_id,directory_body FROM asset_directory ORDER BY space_id")
            check(list(cur.fetchall()) == seed["asset_directory"], "old body changed")

        cur.execute("UPDATE asset_snapshot_reference SET revision='99' WHERE released=0")
        run("CatalogMigration", "upgrade", migration, reject="HOLDER_CONFLICT")
        cur.execute("UPDATE asset_snapshot_reference SET revision='3' WHERE released=0")
        check(before == snapshot(), "owner round trip")
        bad = json.loads(seed["asset_directory"][0][1])
        bad["assets"]["P001"]["points"][0]["binding"]["stream"]["spaceId"] = "plant-z"
        cur.execute("UPDATE asset_directory SET directory_body=%s WHERE space_id='plant-a'", (json.dumps(bad),))
        migrate("upgrade", "BINDING_SPACE_CONFLICT")
        cur.execute("UPDATE asset_directory SET directory_body=%s WHERE space_id='plant-a'",
                    (seed["asset_directory"][0][1],))
        cur.execute("INSERT INTO asset_template VALUES ('plant-z','pump','occupied','1')")
        migrate("upgrade", "TARGET_OCCUPIED")
        check(scalar("SELECT SUM(normalized) FROM asset_directory") == 0, "partial activation")
        check(records("asset_template") == [("plant-z", "pump", "occupied", "1")], "overwritten")
        cur.execute("DELETE FROM asset_template WHERE space_id='plant-z' AND template_id='pump'")
        migrate("upgrade")
        migrate("upgrade")
        migrate("verify")
        original()
        migrate("rollback")
        original()
        run("CatalogProbe", config, "blocked")
        migrate("upgrade")

        cur.execute("UPDATE asset_directory SET directory_body=CONCAT(directory_body,' ') WHERE space_id='plant-z'")
        migrate("rollback", "LEGACY_WRITE_CONFLICT")
        check(scalar("SELECT SUM(normalized) FROM asset_directory") == 2, "partial rollback")
        cur.execute("UPDATE asset_directory SET directory_body=%s WHERE space_id='plant-z'",
                    (seed["asset_directory"][1][1],))
        run("CatalogProbe", config, "edit")
        original()
        migrate("verify")
        migrate("rollback")
        body = json.loads(scalar("SELECT directory_body FROM asset_directory WHERE space_id='plant-a'"))
        check(len(body["assets"]) == 103 and body["assets"]["P001"]["points"][0]["binding"]["bindingRevision"] == "2",
              "reverse edit")
        run("CatalogProbe", config, "rollback", baseline=True)
        check(before == snapshot(), "old reader changed history")
        migrate("upgrade")
        run("MultiRolePersistence", config, PLATFORM, "recover", *digests)
        after = snapshot()
        owners = "asset_snapshot_reference"
        check(after.pop(owners) == sorted([(*row[:-1], 1) for row in before.pop(owners)]), "release state")
        check(after == before, "immutable records")
        run("CatalogProbe", config, "large")
        run("CatalogMigration", "rollback", migration, reject="ROLLBACK_DIRECTORY_LIMIT")
        check(scalar("SELECT SUM(normalized) FROM asset_directory") == 3, "large partial rollback")
        check(scalar("SELECT COUNT(*) FROM asset_business_point WHERE space_id='plant-zz'") == 3202,
              "large point loss")
        run("CatalogMigration", "verify", migration)
        print("PASS copy upgrade retry verify rollback legacy edit re-upgrade recovery", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--mysql", required=True, type=Path)
    parser.add_argument("--fresh", action="store_true", help="单独验证新版空库编辑与冻结，不执行旧库迁移")
    parser.add_argument("--libraries", required=True, type=Path, help="本次打包的控制服务 BOOT-INF/lib 解压目录")
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="asset-catalog-copy-") as root:
        env = Environment(Path(root), args)
        try:
            rehearse(env, compile_tools(env, args.libraries.resolve(strict=True)))
        finally:
            env.close()


if __name__ == "__main__":
    main()
