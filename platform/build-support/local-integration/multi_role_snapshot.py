"""本机临时 MySQL，两个独立 JVM 核对冻结、失败重试和历史持有。"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

from asset_bindings import asset_libraries
from fixture import Environment, PLATFORM, check, properties
from storage import mysql


def verify_digest(path):
    snapshot = json.loads(path.read_text(encoding="utf-8"))
    ref = snapshot["ref"]
    content = snapshot["content"]
    payload = ["asset-binding-snapshot-v2", [2, "plant-a", "G1", ref["revision"], content]]
    encoded = json.dumps(payload, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
    digest = "sha256:" + hashlib.sha256(encoded).hexdigest()
    check(ref["contentDigest"] == digest, "independent digest " + path.name)
    return digest


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--mysql", required=True, type=Path, help="本机 MySQL 8.0 mysqld.exe 绝对路径")
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    samples = PLATFORM / "contract-json/src/test/resources/asset-snapshot/v2"
    digests = [verify_digest(samples / f"snapshot-{revision}.json") for revision in (3, 4)]

    with tempfile.TemporaryDirectory(prefix="asset-snapshot-") as root:
        env = Environment(Path(root), args)
        try:
            libs = asset_libraries(env)
            credentials, _ = mysql(env, acquisition=True)
            config = properties(env.root / "asset.properties", credentials["asset"])
            source = Path(__file__).with_name("MultiRolePersistence.java")
            for mode in ("freeze", "recover"):
                subprocess.run(env.java + ["-cp", str(libs / "*"), str(source), str(config),
                                           str(PLATFORM), mode, *digests],
                               env=env.env, cwd=env.root, check=True, timeout=60)
                env.record(mode, digests=digests)
        finally:
            env.close()


if __name__ == "__main__":
    main()
