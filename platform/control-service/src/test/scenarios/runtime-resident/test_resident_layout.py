"""从签发头和审批独立计算入口，不允许按待查日志修正分区。"""
import json
import unittest

from audit_resident import check_layout, gaps


class LayoutTest(unittest.TestCase):
    def check(self, pressure, parts, writers=None):
        size = 5 if pressure else 4
        approval = dict(runId="r", spaceId="s", subscriber="observer" if pressure else None)
        if not pressure:
            approval["validitySourceKey"] = "a" * 64
        data = dict(approval=approval, runtimePlan=dict(stages=[
            dict(stageId=str(i), partitions=1) for i in range(size)]),
            signed=dict(atDecision=dict(origins=[
                dict(stage=str(i), partition="p0") for i in (writers or range(size))])))
        names = ("points", "subscription", "ingress") if pressure else ("ingress", "validity")
        records = []
        for name, part in zip(names, parts):
            scope = dict(stageId=dict(value="channel-" + name), partitionId=dict(value="p0"),
                         spaceId=dict(value="s"), runScope=dict(value="observer" if name == "subscription" else "r"))
            head = dict(partition=scope, commitSeq=0, nextPosition=0, frameDigest=dict(value="origin"))
            row = dict(format="worker-partition-v1", writer=dict(partition=scope), head=head)
            records.append([part, 0, None, 0, json.dumps(row)])
        return check_layout(data, dict(records=records))[0]

    def test_signed_layout(self):
        self.assertEqual(12, self.check(True, [10, 11, 12])["channel-ingress"])
        self.assertEqual(9, self.check(False, [8, 9])["channel-validity"])
        for pressure, parts in [(True, [12, 11, 10]), (True, [11, 10, 12]), (False, [9, 8]), (False, [8])]:
            with self.assertRaises(ValueError):
                self.check(pressure, parts)
        with self.assertRaises(ValueError):
            self.check(False, [8, 9], [0, 1, 2, 2])

    def test_expired_subset_stays_unsettled(self):
        rows = [dict(index=i, delay=3 if i == 0 else None) for i in range(67)]
        rows[1]["expiredOriginal"] = {}
        self.assertEqual(dict(total=67, confirmed=1, unsettled=2, notTaken=64, expiredNotApplied=[1]),
                         gaps(rows, {i: dict(take=5) if i < 3 else {} for i in range(67)}))
