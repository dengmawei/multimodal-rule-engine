"""用新主题和独占库从工作台登记来源目录，关闭浏览器后另开连接核对行数。"""
import argparse
import json
from pathlib import Path
import subprocess
import tempfile

from pressure_browser import LocalEnvironment, ui
from acquisition import services
from fixture import check, digest
from messaging import start_broker, topic_instance
from storage import mysql
from confluent_kafka.admin import AdminClient, NewTopic


def exercise(env):
    db, asset = mysql(env, acquisition=True)
    endpoint, cluster = start_broker(env)
    topic = "catalog-" + env.id
    client = AdminClient({"bootstrap.servers": endpoint})
    client.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    check(client.list_topics(timeout=15).cluster_id == cluster, "cluster")
    instance = f"kafka.{cluster}.{topic_instance(env, topic)}"
    del client
    space = "space-" + digest(b"5:local3:lab")
    number, tokens = services(env, db, space, endpoint, topic)
    for role, expected in (("reader", [0, 0, 0]), ("writer", [1, 2, 4])):
        subprocess.run(["node", "tests/acceptance/catalog.mjs"], cwd=ui, check=True, timeout=120,
                       text=True, input=json.dumps({"number": number, "token": tokens[role], "role": role,
                           "instance": instance, "space": space, "output": str(env.tools.output)}))
        with asset() as connection, connection.cursor() as cursor:
            counts = []
            for table in ("asset_stream_revision", "acquisition_device", "acquisition_point"):
                cursor.execute(f"SELECT COUNT(*) FROM {table}")
                counts.append(cursor.fetchone()[0])
            print(role, counts, env.facts["mysql"]["version"])
            check(counts == expected, "unexpected directory counts")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in ("mysql", "kafka", "nacos", "nginx", "loopback", "output"):
        parser.add_argument("--" + name, type=lambda p: Path(p).resolve(), required=True)
    parser.set_defaults(graph_minio=None)
    tools = parser.parse_args()
    tools.output.mkdir()
    with tempfile.TemporaryDirectory(dir=tools.output) as root:
        environment = LocalEnvironment(Path(root), tools)
        environment.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
        try:
            exercise(environment)
        finally:
            environment.close()
