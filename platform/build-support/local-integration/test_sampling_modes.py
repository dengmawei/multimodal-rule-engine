"""只验证入口开关，不代替服务启动及交付核账。"""
from types import SimpleNamespace
import unittest

from sampling_services import modes


class SamplingModes(unittest.TestCase):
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
