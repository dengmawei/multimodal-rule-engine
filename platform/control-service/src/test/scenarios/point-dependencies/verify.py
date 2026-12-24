"""只在全新回环 MySQL 验证已有预留的升级与控制侧冻结计划，不接受现有库地址。"""
import argparse
from pathlib import Path
import os
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
PLATFORM = HERE.parents[4]
sys.path.insert(0, str(PLATFORM / "build-support/local-integration"))
from fixture import Environment, HOST, check, properties, secret
from storage import start_mysql


def exercise(env):
    libs = list((PLATFORM / "asset-service/target").glob("asset-service-*.jar"))
    libs += list((PLATFORM / "execution-plan/target").glob("execution-plan-*.jar"))
    libs += [PLATFORM / "control-service/target/classes", env.tools.libraries.resolve() / "*"]
    path = os.pathsep.join(map(str, libs))
    port, root_password, connect = start_mysql(env)
    database = "point_probe_" + env.id
    password = secret()
    with connect("root", root_password) as db, db.cursor() as cursor:
        cursor.execute("SELECT VERSION()")
        version = cursor.fetchone()[0]
        check(version.startswith("8.0."), version)
        cursor.execute(f"CREATE DATABASE {database} CHARACTER SET utf8mb4")
        cursor.execute(f"USE {database}")
        for file in sorted((PLATFORM / "asset-service/src/main/resources/db/migration").glob("V*.sql")):
            if file.name == "V009__point_dependency_change.sql":
                cursor.execute("INSERT INTO asset_point_production (space_id, request_id, phase, plan_body) "
                               "VALUES ('legacy','prior','RESERVED',%s)", (LEGACY,))
            cursor.execute(file.read_text(encoding="utf-8-sig"))
            while cursor.nextset():
                pass
        cursor.execute("SELECT phase, plan_body, previous_request_id, frozen_plan_digest "
                       "FROM asset_point_production WHERE space_id='legacy' AND request_id='prior'")
        check(cursor.fetchone() == ("RESERVED", LEGACY, None, None), "migration changed existing request")
        print("PASS", version, "V008 -> V009 original reservation intact", flush=True)
        cursor.execute(f"CREATE USER 'asset'@'{HOST}' IDENTIFIED BY %s", (password,))
        cursor.execute(f"GRANT SELECT,INSERT,UPDATE ON {database}.* TO 'asset'@'{HOST}'")
    config = properties(env.root / "probe.properties", {
        "jdbc.url": f"jdbc:mysql://{HOST}:{port}/{database}?characterEncoding=UTF-8&allowPublicKeyRetrieval=true",
        "jdbc.username": "asset", "jdbc.password": password})
    subprocess.run([*env.java, "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-cp", path,
                    str(HERE / "DependencyProbe.java"), str(config), str(PLATFORM)],
                   env=env.env, cwd=env.root, check=True, timeout=150)


LEGACY = ('{"graphId":"old","graphRevision":"1","directoryRevision":"4","writes":[{'
          '"point":{"assetId":"P1","businessPointId":"dp"},"pointCode":"dp","type":"FLOAT64","unit":"MPa",'
          '"create":true,"nodeId":"result","field":"value","bindingRevision":"1","inputs":['
          '{"point":{"assetId":"P1","businessPointId":"in"},"kind":"TRIGGER","role":"inlet"}]}]}')

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--mysql", required=True, type=Path)
    parser.add_argument("--libraries", required=True, type=Path)
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="point-dependencies-") as root:
        environment = Environment(Path(root), args)
        try:
            exercise(environment)
        finally:
            environment.close()
