"""只用冻结 v2 原报和手算表模拟取证边界，不连接任何目标或消息服务。"""

import json
import unittest
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory

from same_source import (
    HERE,
    ROUNDS,
    feed,
    plan,
    reconcile,
    reference,
    scope_key,
    sha,
    verify,
)


def digest(value):
    return sha(str(value).encode())


def documents(mode):
    # 仅在测试内构造受控正例。行取自冻结手算表，触发次序按原案例分别指定。
    actions, records, _ = feed(mode)
    table = reference.read_csv(reference.EXPECTED / "two-minutes.csv")
    source = {
        "spaceId": "lab",
        "clusterId": "test",
        "topic": "pumps",
        "topicId": "one",
        "partition": 1,
        "sourceInstanceId": "kafka.test.one",
        "batch": "shared",
        "parserRevision": "1",
        "snapshotDigest": digest("snapshot"),
        "startOffset": 9,
        "endOffsetExclusive": 109,
    }
    issuers = {k: "issuer-" + k for k in ("progress", "timer", "coverage", "expire")}
    manifest = {"mode": mode, "source": source, "issuers": issuers, "graphs": {}}
    producer, readback, controls = ({"source": deepcopy(source), "rows": []} for _ in range(3))
    readback.update(end=109, isolation="read_committed")
    docs = {"manifest": manifest, "producer": producer, "readback": readback, "controls": controls}
    inputs, key, cursor = [], scope_key(source), 9
    for action in actions:
        kind, order = action["action"], action["order"]
        if kind == "sample":
            i = len(producer["rows"])
            raw = records[i]
            # 逻辑分区 0/2 和位置 1/801 起，与实际分区 1 的稀疏位置分开。
            offset = 10 + i * 2
            ack = {
                "order": order,
                "id": action["id"],
                "position": list(action["position"]),
                "offset": offset,
                "sha256": sha(raw),
            }
            producer["rows"].append(ack)
            readback["rows"].append({"offset": offset, "raw": raw.decode()})
            cursor = offset + 1
            item = ack | {
                "action": "sample",
                "at": action["at"],
                "bucket": "interval" if i < 48 else "boundary",
            }
        else:
            item = action | {"nextOffset": cursor, "proof": digest(order), "issuer": issuers[kind]}
            controls["rows"].append(item)
        inputs.append(item | {"sourceKey": key})

    by_id = {a["id"]: a["order"] for a in inputs if a["action"] == "sample"}
    sequences = {
        "PRESSURE": ({"pressure"}, set()),
        "REALTIME": ({"realtime", "expiry"}, {57}),
        "WINDOW": ({"held"}, {25, 53}),
        "ALARM": ({"realtime", "candidate", "alarm", "trigger", "recover", "closing"}, {25, 27, 46, 53}),
        "ENERGY": ({"energy"}, {26, 54}),
    }
    for phase_no, phase in enumerate(ROUNDS, 1):
        workers, targets = {}, {}
        docs[phase + "/workers"], docs[phase + "/targets"] = workers, targets
        for n, (name, (metrics, marks)) in enumerate(sequences.items()):
            graph = {
                "graphId": "graph-" + name,
                "graphRevision": str(n + 1),
                "version": "V1",
                "planFingerprint": "sha256:" + digest(name),
                "endpoint": "sink-" + name,
                "bindingRevision": "7",
            }
            manifest["graphs"][name] = graph
            run = phase + "-" + name
            scope = graph | {"runId": run, "sourceKey": key, "phase": phase, "branch": name}
            start = phase_no * 1000000 + (n * 10000 if phase == "solo" else n)
            commits = {
                a["order"]: {
                    "head": digest((run, a["order"])),
                    "observedMs": start + a["order"] * 10,
                    "input": deepcopy(a),
                    "rows": [],
                }
                for a in inputs
                if a["action"] == "sample" or a["order"] in marks
            }
            sends = []
            for row in table:
                metric = row["metric"]
                if metric not in metrics:
                    continue
                at = row["at"]
                if metric in ("realtime", "pressure"):
                    order = by_id[row["result"]]
                else:
                    order = {
                        "expiry": 57,
                        "held": 25 if at == "60" else 53,
                        "energy": 26 if at == "60" else 54,
                        "candidate": 2 if at == "0" else 35,
                        "alarm": 27 if at == "60" else 46,
                        "trigger": 53,
                        "recover": 53,
                        "closing": 53,
                    }[metric]
                commits[order]["rows"].append(deepcopy(row))
                if row["status"] == "FINAL" and (
                    metric in {"pressure", "energy", "alarm"}
                    or metric == "held"
                    and row["object"] == "U01"
                    or metric == "realtime"
                    and name == "REALTIME"
                ):
                    ident = run + "-" + str(len(sends))
                    sends.append(
                        {
                            "row": deepcopy(row),
                            "effect": "e-" + ident,
                            "attempt": "a-" + ident,
                            "payloadSha256": digest(row),
                        }
                    )
            prefix = list(commits.values())
            epochs = [{"epoch": 7, "instance": "worker-1", "resume": None, "commits": prefix}]
            if phase == "restart":
                # 在 75 秒两台泵之间重启，原位重读 s31 后从 s32 恢复。
                prior = commits[34]
                split = prefix.index(prior) + 1
                epochs[0]["commits"] = prefix[:split]
                resume = {
                    "head": prior["head"],
                    "replay": deepcopy(prior["input"]),
                    "nextOffset": prior["input"]["offset"] + 1,
                    "afterReplay": prior["head"],
                    "outputs": [],
                }
                epochs.append(
                    {"epoch": 8, "instance": "worker-2", "resume": resume, "commits": prefix[split:]}
                )
            workers[name] = {"scope": scope, "epochs": epochs, "sends": sends}
            targets[name] = {"scope": deepcopy(scope), "applied": deepcopy(sends)}
    return docs


class SameSource(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.docs = documents("local")

    def rejects(self, change):
        copy = deepcopy(self.docs)
        change(copy)
        with self.assertRaises(ValueError):
            reconcile(copy.__getitem__)

    def test_both_catalogs_and_rounds(self):
        for mode in ("local", "external"):
            frozen = plan(mode)
            old = json.loads((HERE.parents[1] / "review/rehearsal/source" / (mode + ".json")).read_bytes())
            self.assertEqual(frozen["sha256"], old["sha256"])
            self.assertEqual(
                (len(frozen["interval"]), frozen["boundary"], frozen["oracleRows"]), (48, ["s49", "s50"], 116)
            )
            self.assertIsNone(old["worker"])
            with TemporaryDirectory() as folder:
                for name, doc in documents(mode).items():
                    path = Path(folder) / (name + ".json")
                    path.parent.mkdir(exist_ok=True)
                    path.write_text(json.dumps(doc), encoding="utf8")
                summary = verify(Path(folder))
                self.assertEqual(
                    summary["matchedEffects"],
                    {
                        phase: {"PRESSURE": 48, "REALTIME": 47, "WINDOW": 2, "ALARM": 2, "ENERGY": 4}
                        for phase in ROUNDS
                    },
                )
                self.assertIn("liveTargets", summary["unverified"])
                path.unlink()
                with self.assertRaises(FileNotFoundError):
                    verify(Path(folder))

    def test_source_and_clocks(self):
        for change in (
            lambda d: d["readback"]["source"].update(topicId="other"),
            lambda d: d["readback"]["rows"][5].update(raw=d["readback"]["rows"][4]["raw"]),
            lambda d: d["producer"]["rows"][0].update(offset=1),
            lambda d: d["producer"]["rows"][0]["position"].__setitem__(3, 801),
            lambda d: d["producer"]["rows"][2].update(sha256=digest("fake")),
            lambda d: d["producer"].update(rows=d["producer"]["rows"] * 5),
            lambda d: d["controls"]["rows"][0].update(nextOffset=61),
            lambda d: d["controls"]["rows"][1].update(issuer="issuer-progress"),
            lambda d: d["controls"]["rows"].pop(),
            lambda d: d["controls"]["rows"].reverse(),
            lambda d: d["controls"]["rows"][1].update(proof=d["controls"]["rows"][0]["proof"]),
        ):
            self.rejects(change)

    def test_no_five_separate_feeds_or_serial_substitution(self):
        def independent(d):
            for name, s in d["joint/workers"].items():
                key = scope_key(d["manifest"]["source"] | {"batch": name})
                s["scope"]["sourceKey"] = d["joint/targets"][name]["scope"]["sourceKey"] = key
                for c in s["epochs"][0]["commits"]:
                    c["input"]["sourceKey"] = key

        self.rejects(independent)
        # 上一图的区间已结束，但其边界接管还未完成，仍不能算独跑。
        self.rejects(
            lambda d: d["solo/workers"]["PRESSURE"]["epochs"][0]["commits"][-1].update(observedMs=1010010)
        )
        for phase, step in (("joint", 10000), ("solo", 0)):

            def replace(d, phase=phase, step=step):
                for i, s in enumerate(d[phase + "/workers"].values()):
                    for j, c in enumerate(s["epochs"][0]["commits"]):
                        c["observedMs"] = 10 + step * i + j

            self.rejects(replace)
        self.rejects(lambda d: d["manifest"]["graphs"]["ENERGY"].update(graphId="graph-WINDOW"))
        self.rejects(lambda d: d["joint/workers"]["WINDOW"]["scope"].update(graphRevision="other"))

    def test_branch_gaps_duplicates_and_order(self):
        for branch in self.docs["joint/workers"]:
            for change in (
                lambda c: c.pop(8),
                lambda c: c.__setitem__(8, deepcopy(c[7])),
                lambda c: next(x["input"] for x in c if x["input"].get("id") == "s49").update(
                    bucket="interval"
                ),
                lambda c: c[3]["input"].update(sourceKey=digest("other")),
                lambda c: c[1]["input"].update(sha256=digest("other")),
                lambda c: c.__setitem__(slice(0, 2), [c[1], c[0]]),
            ):
                self.rejects(lambda d, b=branch, f=change: f(d["joint/workers"][b]["epochs"][0]["commits"]))
        self.rejects(
            lambda d: d["joint/workers"]["ALARM"]["epochs"][0]["commits"][24]["input"].update(order=27)
        )

    def test_business_rows_and_targets(self):
        for branch, order, value in (
            ("PRESSURE", 1, "0.71"),
            ("REALTIME", 34, "79.00"),
            ("ALARM", 34, "79.00"),
            ("WINDOW", 53, "82.00"),
            ("ALARM", 27, "recover"),
            ("ALARM", 46, "trigger"),
            ("ENERGY", 54, "2.00"),
        ):

            def wrong(d, branch=branch, order=order, value=value):
                c = next(
                    c
                    for c in d["joint/workers"][branch]["epochs"][0]["commits"]
                    if c["input"]["order"] == order
                )
                c["rows"][0]["value"] = value

            self.rejects(wrong)
        for change in (
            lambda d: d["solo/targets"]["ALARM"]["applied"].pop(),
            lambda d: d["restart/targets"]["ENERGY"]["applied"].append(
                d["restart/targets"]["ENERGY"]["applied"][0]
            ),
            lambda d: d["joint/targets"]["REALTIME"]["applied"].reverse(),
            lambda d: d["joint/targets"]["WINDOW"]["applied"][1].update(attempt="other"),
            lambda d: d["joint/workers"]["PRESSURE"]["sends"][0].update(payloadSha256=digest("wrong")),
        ):
            self.rejects(change)

    def test_equal_counts_cannot_hide_missing_pump_or_shifted_boundaries(self):
        def substitute(d):
            # 两泵值完全相同，仍须逐泵逐分钟核实，不能用四笔 1 kWh 代替。
            target = d["joint/targets"]["ENERGY"]["applied"]
            target[2]["row"] = deepcopy(target[0]["row"])
            d["joint/workers"]["ENERGY"]["sends"] = deepcopy(target)

        def swap(d):
            commits = d["joint/workers"]["ALARM"]["epochs"][0]["commits"]
            left, right = [c for c in commits if c["input"]["order"] in (34, 35)]
            left["rows"], right["rows"] = right["rows"], left["rows"]

        def shifted(d):
            c = d["restart/workers"]["WINDOW"]["epochs"][1]["commits"]
            at_end = next(entry for entry in c if entry["input"]["order"] == 53)
            at_end["rows"][0].update(start="61", end="121")

        for change in (substitute, swap, shifted):
            self.rejects(change)

    def test_restart_must_prove_same_position_and_no_new_effect(self):
        for change in (
            lambda e: e.update(instance="worker-1"),
            lambda e: e.update(epoch=7),
            lambda e: e["resume"].update(afterReplay=digest("other")),
            lambda e: e["resume"].update(nextOffset=0),
            lambda e: e["resume"]["replay"].update(id="s32"),
            lambda e: e["resume"].update(outputs=["duplicate"]),
            lambda e: e["commits"].pop(0),
        ):
            self.rejects(lambda d, f=change: f(d["restart/workers"]["REALTIME"]["epochs"][1]))


if __name__ == "__main__":
    unittest.main()
