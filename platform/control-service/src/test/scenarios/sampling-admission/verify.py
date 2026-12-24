"""只在新建回环 MySQL 执行本轮控制和资产迁移，启动独立探针后核对持久化决定。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

PLATFORM = Path(__file__).resolve().parents[5]
sys.path.insert(0, str(PLATFORM / "build-support/local-integration"))
from fixture import Environment, check, properties
from storage import mysql
import pymysql


def exercise(env):
    settings, _ = mysql(env, acquisition=True)
    for name in ("control", "asset"):
        properties(env.root / (name + ".properties"), settings[name])
    subprocess.run(["mvn.cmd", "-o", "-B", "-ntp", "-pl", "control-service", "-am", "test",
                    "-Dtest=SamplingAdmissionIT", "-Dsurefire.failIfNoSpecifiedTests=false"],
                   cwd=PLATFORM, env=dict(os.environ, SAMPLING_PROBE=str(env.root)), check=True, timeout=360)
    conn = settings["control"]
    port = int(conn["jdbc.url"].split(":")[3].split("/")[0])
    with pymysql.connect(host="127.0.0.1", port=port, database="gewucontrol",
                         user="control", password=conn["jdbc.password"]) as db, db.cursor() as cursor:
        cursor.execute("SELECT request_id, result_body, proof_body, settlement_body "
                       "FROM sampling_rule_command WHERE space_id='plant' ORDER BY request_id")
        rows = cursor.fetchall()
        check(len(rows) == 16, "command history missing")
        for key, body, proof, pending in rows:
            check(pending is None, "unsettled command " + key)
            receipt = json.loads(body)
            activated = receipt["phase"] == "CONFIRMED" and receipt["intent"]["action"] in ("START", "RESUME")
            check((proof is not None) == activated, "permit scope " + key)
            print(key, receipt["phase"], receipt.get("reason"), receipt.get("instance"), receipt.get("revision"))
            if proof:
                gate = json.loads(proof)
                print(json.dumps(gate, ensure_ascii=False))
        print("PASS sampling admission", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--mysql", required=True, type=Path)
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="sampling-admission-") as root:
        environment = Environment(Path(root), args)
        try:
            exercise(environment)
        finally:
            environment.close()
