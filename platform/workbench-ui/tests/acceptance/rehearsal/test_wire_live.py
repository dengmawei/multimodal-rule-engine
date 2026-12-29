"""受控的服务回包、交付回调和虚拟时钟。全程不启动进程、不访问 Kafka、不实际等待。"""

import json
import sys
import unittest
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import Mock, patch

import same_source
import wire_live
from test_four_points import ANCHOR, register


def materials(mode):
    # 预期报文和绑定来自之前的独立手写双模式夹具，按首次建模的实际修订对照。
    origin = {
        "topic": "pumps-one",
        "clusterId": "test",
        "topicId": "one",
        "sourceInstanceId": "kafka.test.one",
        "partitions": [0, 1],
    }
    pin = {
        "spaceId": "space-lab",
        "sourceInstanceId": origin["sourceInstanceId"],
        "snapshotDigest": "a" * 64,
        "parserRevision": "1" if mode == "local" else "2",
    }
    reg = register(pin, "local" if mode == "local" else "external")
    snapshot = reg["snapshot"]
    snapshot["ref"].update(revision="1", spaceId="space-lab")
    stream = reg["stream"]
    stream["ref"].update(streamId="pump-four-points", streamRevision="1")
    content = snapshot["content"]
    content["streams"] = [stream]
    template = [
        {"templatePointId": "pump." + r, "name": r, "pointCode": r, "type": "FLOAT64", "unit": u}
        for r, u in zip(["inlet", "outlet", "temp", "power"], ["MPa", "MPa", "℃", "kW"], strict=True)
    ]
    assets = []
    for member, points in content["bindings"].items():
        rows = []
        for spec in template:
            item = points[spec["pointCode"]]
            item["stream"] = stream["ref"]
            item["point"]["bindingRevision"] = "1"
            source = item["point"].copy()
            business = source.pop("businessPointId")
            rows.append(spec | {"businessPointId": business, "binding": source | {"stream": stream["ref"]}})
        assets.append({"assetId": member, "revision": "5", "templateId": "pump", "points": rows})
    directory = {
        "spaceId": "space-lab",
        "directoryRevision": "12",
        "writable": False,
        "assets": assets,
        "inheritedRevisions": {"P101": "1", "P102": "1"},
        "templates": [{"templateId": "pump", "revision": "1", "points": template}],
        "groups": [{"groupId": "G1", "revision": "1", "members": ["P101", "P102"]}],
    }
    catalog = {
        "stream": stream,
        "nextAfter": None,
        "points": [p | {"deviceId": d["deviceId"]} for d in reg["devices"] for p in d["points"]],
    }
    return {
        "/acquisition/source": origin,
        "/acquisition/catalog": catalog,
        "/assets": directory,
        "/assets/groups/G1/model-snapshot": snapshot,
    }


class Capture(unittest.TestCase):
    def test_wait_for_both_clocks(self):
        for early in ([995, 1_000_000_000], [1000, 995_000_000]):
            with (
                patch.object(wire_live, "stamp", side_effect=[early, [1000, 1_000_000_000]]),
                patch.object(wire_live.time, "sleep") as pause,
            ):
                wire_live.wait_until([0, 0], 1000)
                pause.assert_called_once_with(0.005)
        with patch.object(wire_live, "stamp", return_value=[899, 1_000_000_000]):
            with self.assertRaisesRegex(ValueError, "clock order or drift"):
                wire_live.wait_until([0, 0], 1000)

    def exercise(self, mode, error=None, realtime=None):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            env = SimpleNamespace(
                root=root, tools=SimpleNamespace(output=root, mode=mode), id="one", facts={}
            )
            output = root / "review/logs/review.log"
            output.parent.mkdir(parents=True)
            pages = [] if mode == "local" else [[1, 200], [2, 503], [2, 503], [1, 200], [2, 200], [3, 200]]
            data = materials(mode)
            peer = "/v1/spaces/space-lab/sources/kafka.test.one/catalog"
            output.write_text("".join(f"GET {peer} {status} {status}\n" for _, status in pages))

            def mapping(_control, _token, body):
                env.facts["catalog"] = {
                    "mode": mode,
                    "version": "7",
                    "sourceInstanceId": "kafka.test.one",
                    "devices": body["devices"],
                    "reads": pages,
                }
                return 123, body

            def call(number, role, url, body):
                self.assertEqual(number, 123)
                path = url.split("?")[0]
                resource = path.removeprefix("/api/control/spaces/space-lab")
                with output.open("a") as log:
                    log.write(("POST" if body else "GET") + f" {path} 200 200\n")
                if body is None:
                    self.assertEqual(role, "reader" if resource.startswith("/acquisition") else "viewer")
                    if resource.endswith("catalog"):
                        self.assertIn(
                            "streamRevision=1&parserRevision=" + ("1" if mode == "local" else "2"), url
                        )
                    if resource.endswith("model-snapshot"):
                        self.assertIn("revision=1&contentDigest=sha256%3A" + "a" * 64, url)
                    return deepcopy(data[resource])
                if resource == "/acquisition/registrations":
                    self.assertEqual(role, "writer")
                    return {k: body[k] for k in ("stream", "devices")}
                self.assertEqual(role, "assets")
                if resource.endswith("model-snapshots"):
                    return data["/assets/groups/G1/model-snapshot"]["ref"]
                if resource.endswith("bindings"):
                    self.assertEqual(
                        body["expectedRevision"],
                        str(
                            1
                            + ["inlet", "outlet", "temp", "power"].index(
                                body["businessPointId"].split(".")[1]
                            )
                        ),
                    )
                return {}

            env.register = mapping
            service = Mock()
            service.mysql.return_value = (None, None)
            service.start_broker.return_value = ("isolated", "test")
            service.topic_instance.return_value = "one"
            service.digest.return_value = "lab"
            service.identities.return_value = (None, {k: k for k in ("reader", "writer", "assets", "viewer")})
            service.call = call
            admin = service.AdminClient.return_value
            admin.create_topics.return_value = {"pumps-one": Mock()}
            admin.list_topics.return_value = SimpleNamespace(
                cluster_id="test", topics={"pumps-one": SimpleNamespace(partitions=[0, 1])}
            )

            # 不调用系统时钟。每次回调推进两毫秒，同秒的两条消息仍按原序写入。
            now = ANCHOR - 10000

            def sleep(delta):
                nonlocal now
                now += round(delta * 1000)

            def stamp():
                drift = 101 if error == "clock-drift" and now >= ANCHOR else 0
                return [now, (now - ANCHOR + 10000 + drift) * 1_000_000]

            self.records = []

            def message(pos, raw, ms):
                return SimpleNamespace(
                    topic=lambda: "pumps-one",
                    partition=lambda: 0,
                    offset=lambda: pos,
                    value=lambda: raw,
                    timestamp=lambda: (2, ms),
                    error=lambda: None,
                )

            def send(topic, raw, partition, on_delivery):
                nonlocal now
                self.assertEqual((topic, partition), ("pumps-one", 0))
                now += 2
                record = message(len(self.records), raw, now - 1)
                self.records.append(record)
                on_delivery(None, record)
                if error == "double":
                    on_delivery(None, record)

            writer = Mock(produce=send)
            writer.flush.return_value = 0

            def producer(_config):
                if error == "launch":
                    sleep(5)
                return writer

            def poll(_):
                i = reader.poll.call_count - 1
                if i < len(self.records):
                    return self.records[i]
                item = message(49 if error == "short" else 50, b"", now)
                item.error = lambda: SimpleNamespace(code=lambda: -1)
                return item

            reader = Mock()
            reader.poll.side_effect = poll
            reader.get_watermark_offsets.side_effect = [
                (0, 1 if error == "nonempty" else 0),
                (0, 0),
                *([(0, 1 if error == "drift" else 0), (0, 0)] if realtime else []),
                (0, 50),
                (0, 0),
            ]
            kafka = SimpleNamespace(
                TIMESTAMP_LOG_APPEND_TIME=2,
                KafkaError=SimpleNamespace(_PARTITION_EOF=-1),
                TopicPartition=Mock(),
                Consumer=Mock(return_value=reader),
            )
            modules = {
                "point_transfer": SimpleNamespace(Producer=producer),
                "confluent_kafka": kafka,
            }
            docs = {"capture": {"events": []}}
            with (
                patch.dict(sys.modules, modules),
                patch.object(
                    wire_live, "time", SimpleNamespace(monotonic_ns=lambda: stamp()[1], sleep=sleep)
                ),
                patch.object(wire_live, "stamp", stamp),
            ):
                if realtime:
                    result = realtime(env, service, docs, sleep, data)
                else:
                    result = wire_live.capture_source(env, service, {}, docs)
            self.assertEqual(kafka.Consumer.call_args_list[-2].args[0]["isolation.level"], "read_committed")
            self.assertTrue(result.report["captureConsistent"])
            self.assertFalse(result.report["markersVerified"] or result.report["graphsVerified"])
            read = same_source.reader(root)
            self.assertEqual(read("source-check"), same_source.verify_wire(read))
            return {name: read(name) for name in docs}

    def test_single_batch(self):
        for mode in ("local", "hybrid"):
            docs = self.exercise(mode)
            self.assertEqual(len(self.records), 50)
            self.assertEqual(
                [m.value().decode() for m in self.records], [r["raw"] for r in docs["readback"]["rows"]]
            )
            self.assertEqual(
                [e["send"][0] - ANCHOR for e in docs["capture"]["events"]],
                [i // 2 * 5000 + i % 2 * 2 for i in range(50)],
            )

    def test_stop_before_replay(self):
        for error, count in (("nonempty", 0), ("double", 1), ("short", 50)):
            with self.assertRaises(ValueError):
                self.exercise("local", error)
            self.assertEqual(len(self.records), count)

    def test_tamper(self):
        docs = self.exercise("hybrid")
        for change in (
            lambda c: c["empty"].update(topicId="other"),
            lambda c: c["final"].update(clusterId="other"),
            lambda c: c["final"]["watermarks"][1].__setitem__(1, 1),
            lambda c: c["mapping"].update(version="8"),
            lambda c: c["after"]["directory"].update(directoryRevision="13"),
            lambda c: c["before"]["catalog"]["points"].pop(),
            lambda c: c["ref"].update(revision="2"),
            lambda c: c["events"].pop(),
            lambda c: c["events"][0].update(partition=1),
            lambda c: c["events"][2].update(topic="other"),
            lambda c: c["events"][2]["send"].__setitem__(1, c["events"][2]["send"][1] - 1),
            lambda c: c["events"][1].update(raw=c["events"][0]["raw"]),
            lambda c: c["events"][0].update(timestampType="CreateTime"),
            lambda c: c["events"][4]["send"].__setitem__(1, 0),
            lambda c: c["events"][4]["send"].__setitem__(0, ANCHOR + 9000),
            lambda c: c["events"][4].update(ack=c["events"][4]["send"]),
            lambda c: c["proxy"].insert(8, c["proxy"][7]),
        ):
            damaged = deepcopy(docs)
            change(damaged["capture"])
            with self.assertRaises(ValueError):
                same_source.verify_wire(damaged.__getitem__)

    def test_consistently_wrong_binding(self):
        docs = self.exercise("local")
        for section in ("before", "after"):
            directory = docs["capture"][section]["directory"]
            directory["assets"][0]["points"][0]["binding"]["acquisitionPointId"] = "D102.inlet"
        with self.assertRaisesRegex(ValueError, "binding mismatch"):
            same_source.verify_wire(docs.__getitem__)

    def test_failed_round(self):
        with TemporaryDirectory() as folder:
            output = Path(folder) / "failed"
            with (
                patch.dict(sys.modules, {"live": None}),
                self.assertRaises(RuntimeError),
                wire_live.shared_source("local", output),
            ):
                self.fail("failed startup")
            self.assertEqual(
                json.loads((output / "failed.json").read_bytes()),
                {
                    "mode": "local",
                    "stage": "bootstrap",
                    "status": None,
                    "code": None,
                    "error": "ModuleNotFoundError",
                    "completed": False,
                },
            )
            with self.assertRaises(ValueError):
                same_source.reader(output)
            with self.assertRaises(FileExistsError), wire_live.shared_source("local", output):
                self.fail("reused output")


if __name__ == "__main__":
    unittest.main()
