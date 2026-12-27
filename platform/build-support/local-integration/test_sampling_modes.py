"""只验证入口开关，不代替服务启动及交付核账。"""
import hashlib
import json
from types import SimpleNamespace
import unittest

from sampling_services import modes, reviewed_graph


class SamplingModes(unittest.TestCase):
    def test_reviewed_bytes_and_changes(self):
        edit = dict(graphJson=json.dumps(dict(nodes=[dict(configJson='{"b":1, "a":2}')])),
                    title="meter", editorStateJson="{}")
        saved = dict(edit, graphId="graph", revision="1",
                     graphJson=json.dumps(dict(nodes=[dict(configJson='{"a":2,"b":1}')])))
        self.assertEqual("sha256:" + hashlib.sha256(saved["graphJson"].encode()).hexdigest(),
                         reviewed_graph(saved, edit, "graph"))
        for changed in [dict(graphId="other"), dict(revision="2"), dict(editorStateJson='{"extra":true}'),
                        dict(graphJson=json.dumps(dict(nodes=[dict(configJson='{"a":2,"b":true}')]))),
                        dict(graphJson=json.dumps(dict(nodes=[dict(configJson='{"a":2,"b":3}')])))]:
            with self.assertRaises(AssertionError):
                reviewed_graph(saved | changed, edit, "graph")

    def test_existing_callers(self):
        self.assertEqual((False, False), modes(SimpleNamespace()))
        self.assertEqual((False, False), modes(SimpleNamespace(managed=False)))
        self.assertEqual((True, False), modes(SimpleNamespace(managed=True)))

    def test_only_explicit_channel_activates_delivery(self):
        self.assertEqual((True, False), modes(SimpleNamespace(managed=True, channel=False)))
        self.assertEqual((True, False), modes(SimpleNamespace(managed=True, channel="false")))
        self.assertEqual((True, True), modes(SimpleNamespace(managed=False, channel=True)))


if __name__ == "__main__":
    unittest.main()
