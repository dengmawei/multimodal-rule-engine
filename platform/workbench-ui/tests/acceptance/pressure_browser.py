"""每种来源独占 Kafka 集群和主题。v1 与 v2 在同一来源内分区取样，分别核对回执。"""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import tempfile

import psutil
from confluent_kafka import Producer
from confluent_kafka.admin import AdminClient, NewTopic

ui = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ui.parent / "build-support/local-integration"))
from acquisition import services
from fixture import Environment, HOST, check, digest
from messaging import start_broker, topic_instance
from storage import mysql


class LocalEnvironment(Environment):
    def start(self, name, command, *args, **kwargs):
        if name == "nacos":
            command = [command[0], "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED",
                       f"-javaagent:{self.tools.loopback}", *command[1:]]
        print("Starting", name, flush=True)
        child = super().start(name, command, *args, **kwargs)
        if name == "nacos":
            addresses = [s.laddr.ip for s in psutil.Process(child.pid).net_connections("tcp")
                         if s.status == "LISTEN"]
            check(addresses and all(ip == HOST for ip in addresses), "nonlocal registry listener")
        return child


def exercise(env, mode):
    db, _ = mysql(env, acquisition=True)
    endpoint, cluster = start_broker(env)
    topic = "pressure-" + env.id
    settings = {"bootstrap.servers": endpoint}
    admin = AdminClient(settings)
    admin.create_topics([NewTopic(topic, 2, 1)])[topic].result(30)
    instance = f"kafka.{cluster}.{topic_instance(env, topic)}"
    fixtures = ui.parent / "contract-json/src/test/resources/source-catalog"
    samples = fixtures / "v1" / mode
    layout = "single" if mode == "local" else "multi"
    custom = fixtures / "v2" / layout
    rows = (samples / "records.jsonl").read_bytes().splitlines()
    writer = Producer(settings)
    positions = []
    for index in (0, 3):
        writer.produce(topic, json.loads(rows[index])["payload"].encode(), partition=0,
                       on_delivery=lambda e, m: positions.append(None if e else (m.partition(), m.offset())))
    check(writer.flush(15) == 0 and positions == [(0, 0), (0, 1)], "Kafka receipts")
    positions.clear()
    for name in ("message.json", "missing.json"):
        writer.produce(topic, (custom / name).read_bytes().strip(), partition=1,
                       on_delivery=lambda e, m: positions.append(None if e else (m.partition(), m.offset())))
    check(writer.flush(15) == 0 and positions == [(1, 0), (1, 1)], "layout receipts")
    del writer, admin

    space = "space-" + digest(b"5:local3:lab")
    number, tokens = services(env, db, space, endpoint, topic)
    for name, folder in ((mode, samples), (layout, custom)):
        stream = json.loads((folder / "stream.json").read_bytes())
        stream["ref"].update(spaceId=space, sourceInstanceId=instance)
        subprocess.run(["node", "tests/acceptance/pressure.mjs"], cwd=ui, check=True, timeout=120,
                       text=True, input=json.dumps({"number": number, "token": tokens["reader"], "mode": name,
                           "stream": stream, "output": str(env.tools.output)}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in ("mysql", "kafka", "nacos", "nginx", "loopback", "output"):
        parser.add_argument("--" + name, type=lambda p: Path(p).resolve(), required=True)
    parser.set_defaults(graph_minio=None)
    parser.add_argument("--mode", choices=["local", "hybrid"])
    tools = parser.parse_args()
    tools.output.mkdir()
    for mode in ([tools.mode] if tools.mode else ["local", "hybrid"]):
        with tempfile.TemporaryDirectory(dir=tools.output) as root:
            env = LocalEnvironment(Path(root), tools)
            env.java.extend(["-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3"])
            try:
                exercise(env, mode)
            finally:
                env.close()
