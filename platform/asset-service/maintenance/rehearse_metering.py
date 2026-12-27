"""全新回环 MySQL 上走旧版建档、资源发布、跨 JVM 续段、停写回退与原件恢复。"""
import argparse
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "build-support/local-integration"))
from fixture import Environment, HOST, PLATFORM, check, properties, secret
from storage import start_mysql

BASE = "04bd3a4ceb4551ecc1b81d8780301d3c348f6c0f"
TABLES = ["asset_resource_version", "asset_calendar_segment", "asset_calendar_default", "asset_resource_hold"]


def rehearse(env):
    libs = env.tools.libraries.resolve(strict=True) / "*"
    raw = subprocess.check_output(["git", "archive", "--format=zip", BASE, "platform/asset-service/src/main"],
                                  cwd=PLATFORM.parent)
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        archive.extractall(env.root)
    base = env.root / "platform/asset-service/src/main"
    legacy = env.root / "legacy"
    current = env.root / "current"
    for output, files in [(legacy, (base / "java").rglob("*.java")),
                          (current, [HERE / "MeteringProbe.java", HERE / "CatalogMigration.java"])]:
        subprocess.run(["javac", "-encoding", "UTF-8", "-parameters", "-cp", str(libs),
                        "-d", str(output), *map(str, files)], env=env.env, cwd=env.root, check=True, timeout=150)

    port, password, connect = start_mysql(env)
    schema = "asset_metering_" + env.id
    auth = secret()
    config = properties(env.root / "asset.properties", {
        "jdbc.url": f"jdbc:mysql://{HOST}:{port}/{schema}?characterEncoding=UTF-8&allowPublicKeyRetrieval=true",
        "jdbc.username": "asset", "jdbc.password": auth})

    def run(action, old=False, reject=None):
        paths = [current, libs]
        if old:
            paths = [legacy, base / "resources", *paths]
        args = ["MeteringProbe", config, PLATFORM, action]
        if action == "rollback":
            args = ["CatalogMigration", action, config]
        result = subprocess.run(env.java + ["-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                                           "-cp", os.pathsep.join(map(str, paths)), *args],
                                env=env.env, cwd=env.root, timeout=150, stderr=subprocess.PIPE)
        error = result.stderr.decode("utf-8", errors="replace")
        if reject:
            check(result.returncode != 0 and reject in error, f"expected {reject}, got {error}")
            print("rejected", reject)
        else:
            check(result.returncode == 0, error)

    with connect("root", password) as db, db.cursor() as cur:
        def apply(path):
            cur.execute(path.read_text(encoding="utf-8-sig"))
            while cur.nextset():
                pass

        def scalar(sql):
            cur.execute(sql)
            return cur.fetchone()[0]

        def snapshot(tables):
            result = {}
            for table in tables:
                cur.execute("SELECT * FROM " + table)
                result[table] = sorted(cur.fetchall())
            return result

        version = scalar("SELECT VERSION()")
        check(version.startswith("8.0."), version)
        # 与旧目录演练一致，仅为本轮临时实例的独立 JVM 首次 TLS 握手留出时间。
        cur.execute("SET GLOBAL connect_timeout = 60")
        check(scalar("SELECT @@GLOBAL.connect_timeout") == 60, "local handshake timeout")
        print("MySQL", version, "base", BASE, flush=True)
        cur.execute(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4")
        cur.execute(f"USE {schema}")
        cur.execute(f"CREATE USER 'asset'@'{HOST}' IDENTIFIED BY %s", (auth,))
        cur.execute(f"GRANT SELECT,INSERT,UPDATE ON {schema}.* TO 'asset'@'{HOST}'")
        ddl = sorted((HERE.parent / "src/main/resources/db/migration").glob("V*.sql"))
        check(ddl[9].name == "V010__metering_resources.sql", "missing migration")
        for path in ddl[:9]:
            apply(path)
        run("seed", old=True)
        cur.execute("SHOW TABLES")
        original = [row[0] for row in cur.fetchall()]
        before = snapshot(original)
        apply(ddl[9])
        check(snapshot(original) == before, "existing rows changed")
        check(scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                     "AND engine='InnoDB'") == len(original) + 4, "engine or table count")
        cur.execute("""CREATE TRIGGER reject_tail BEFORE INSERT ON asset_calendar_segment
                       FOR EACH ROW BEGIN IF NEW.segment_index = 1 THEN
                       SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='INJECTED_TAIL_FAILURE'; END IF; END""")
        run("annual", reject="INJECTED_TAIL_FAILURE")
        check(snapshot(original) == before and not any(snapshot(TABLES).values()), "partial write")
        cur.execute("DROP TRIGGER reject_tail")
        run("publish")
        held = snapshot(TABLES)
        apply(HERE / "archive-metering.sql")
        check(snapshot(TABLES) == held, "active holds not protected")
        print("PASS rollback refused with active holds", flush=True)
        run("rollback", reject="MODEL_MIGRATION_REQUIRED")
        run("resume")
        cur.execute("UPDATE asset_calendar_segment SET segment_body=REPLACE(segment_body, 'part1', 'part9') "
                    "WHERE calendar_id='annual' AND segment_index=1")
        check(cur.rowcount == 1, "tail fault")
        run("damaged")
        cur.execute("UPDATE asset_calendar_segment SET segment_body=REPLACE(segment_body, 'part9', 'part1') "
                    "WHERE calendar_id='annual' AND segment_index=1")
        run("release")
        check(scalar("SELECT COUNT(*) FROM asset_resource_hold WHERE released=FALSE") == 0, "still held")
        saved = snapshot(original + TABLES)
        print("archiving", {name: len(saved[name]) for name in TABLES}, flush=True)
        apply(HERE / "archive-metering.sql")
        cur.execute("SHOW TABLES")
        check({row[0] for row in cur.fetchall()} == set(original + ["archived_" + t for t in TABLES]),
              "rollback table mismatch")
        run("legacy", old=True)
        apply(HERE / "restore-metering.sql")
        check(snapshot(original + TABLES) == saved, "archive round trip changed data")
        run("restored")
        print("PASS migration rollback recovery", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--mysql", required=True, type=Path)
    parser.add_argument("--libraries", required=True, type=Path)
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="asset-metering-") as root:
        env = Environment(Path(root), args)
        try:
            rehearse(env)
        finally:
            env.close()
