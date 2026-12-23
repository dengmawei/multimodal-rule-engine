"""隔离回环对端和全新 MySQL。只在临时资产库核对版本、身份与实际新增。"""
import argparse
import collections
import contextlib
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
from confluent_kafka import Producer
from confluent_kafka.admin import AdminClient, NewTopic

from asset_bindings import asset_libraries
from fixture import Environment, PLATFORM, check, properties
from messaging import start_broker, topic_instance
from source_catalog_peer import server
from storage import mysql


def discovery(env, settings, samples):
    endpoint, cluster = start_broker(env)
    topic = "gewu-catalog-" + env.id
    client = {"bootstrap.servers": endpoint}
    admin = AdminClient(client)
    check(admin.list_topics(timeout=20).cluster_id == cluster, "unexpected cluster")
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    instance = f"kafka.{cluster}.{topic_instance(env, topic)}"
    producer = Producer(client)
    raw = (samples / "local/message.json").read_bytes()
    positions = []
    for payload in (raw, raw, raw.replace(b"D001", b"D002"), b"{}"):
        producer.produce(topic, payload, partition=0,
                         callback=lambda error, msg: positions.append(-1 if error else msg.offset()))
    check(producer.flush(20) == 0 and positions == [0, 1, 2, 3], "Kafka sample offsets")
    settings.update(endpoint=endpoint, topic=topic, instance=instance)
    env.record("broker", topic=topic, instance=instance, offsets=positions)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--mysql", required=True, type=Path)
    parser.add_argument("--kafka", type=Path, help="可选，本机 Kafka 4.1.2 依赖目录")
    args = parser.parse_args()
    args.mysql = args.mysql.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="catalog-sync-") as root, contextlib.ExitStack() as stack:
        env = Environment(Path(root), args)
        stack.callback(env.close)
        credentials, connect = mysql(env, acquisition=True)
        libs = asset_libraries(env)
        token = secrets.token_hex(24)
        settings = dict(credentials["asset"], token=token)
        calls = collections.Counter()
        for mode in ("complete", "duplicate", "gap", "unavailable", "empty"):
            peer = stack.enter_context(server(token, scenario=mode))
            handler = peer.RequestHandlerClass
            def record(self, mode=mode, original=handler.parse_request):
                ok = original(self)
                calls[mode, self.command] += 1
                return ok
            handler.parse_request = record
            threading.Thread(target=peer.serve_forever, daemon=True).start()
            stack.callback(peer.shutdown)
            settings[mode] = f"http://127.0.0.1:{peer.server_port}"
        samples = PLATFORM / "contract-json/src/test/resources/source-catalog/v1"
        if args.kafka:
            args.kafka = args.kafka.resolve(strict=True)
            discovery(env, settings, samples)
        config = properties(env.root / "catalog.properties", settings)
        cp = os.pathsep.join([str(PLATFORM / "control-service/target/classes"), str(libs / "*")])
        probe = Path(__file__).with_name("CatalogSyncProbe.java")
        for stage in ("sync", "recover"):
            subprocess.run(env.java + ["-cp", cp, str(probe), str(config), str(samples), stage],
                           env=env.env, cwd=env.root, check=True, timeout=90)
            with connect() as db, db.cursor() as cur:
                cur.execute("SELECT snapshot_version, import_method, confirmed FROM asset_source_preview "
                            "ORDER BY snapshot_version")
                versions = (("4", "CSV", 1), ("8", "HTTP", 1))
                if args.kafka:
                    versions += (("9", "DISCOVERY", 1),)
                check(cur.fetchall() == versions, "confirmed versions")
                cur.execute("SELECT COUNT(*) FROM asset_source_point")
                check(cur.fetchone() == (14 if args.kafka else 10,), "identity history")
                cur.execute("SELECT point_id FROM acquisition_point")
                expected = {f"{prefix}-D00{n}-{code}" for prefix, count in (("local", 2), ("http", 3))
                            for n in range(1, count + 1) for code in ("inlet", "outlet")}
                if args.kafka:
                    expected.update(f"sample-D00{n}-{code}" for n in (1, 2) for code in ("inlet", "outlet"))
                check(sorted(row[0] for row in cur.fetchall()) == sorted(expected), "registration IDs")
        check(calls == {(m, "GET"): n for m, n in (("complete", 9), ("duplicate", 4), ("gap", 2),
                                                    ("unavailable", 3), ("empty", 1))}, "GET only and bounded retries")
        print("PASS", calls, len(expected), "confirmed IDs with retained identities")


if __name__ == "__main__":
    main()
