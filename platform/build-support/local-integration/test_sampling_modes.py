"""只验证入口开关，不代替服务启动及交付核账。"""
import hashlib
import json
from types import SimpleNamespace
import unittest

from sampling_services import modes, reviewed_graph, interrupted_parent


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

    def test_interrupted_parent_requires_the_original_revision_without_old_curves(self):
        plan = dict(operationId="op", graphId="graph", graphRevision="1", version="V1", planFingerprint="p")
        row = dict(plan, runScope="op", instance="RUNNING", controlRevision="2", calculation="INTERRUPTED",
                   cause="MANAGED_INTERRUPTED", managedRevision="2", actions=["STOP"], frames=[], history=[])
        page = dict(spaceId="s", fresh=True, items=[row])
        self.assertEqual(row, interrupted_parent(page, "s", plan, "2"))
        for change in (dict(planFingerprint="other"), dict(managedRevision="1"), dict(actions=["RESUME"]),
                       dict(frames=[1]), dict(stageCurve={"old": True}), dict(calculation="WAITING")):
            with self.assertRaises(AssertionError):
                interrupted_parent(dict(page, items=[row | change]), "s", plan, "2")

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
