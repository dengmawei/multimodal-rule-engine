"""用受控登记、独立手写信封映射和原 CSV 造错。所有材料在内存或一次性目录。"""

import json
import subprocess
import sys
import unittest
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory

import four_points
from same_source import HERE, ROUNDS, reconcile, scope_key, sha, verify_wire, wire_plan
from test_same_source import documents

# 冻结案例 2026-12-27 10:00:00 +08:00。禁止在编码阶段按运行时刻重新定锚。
ANCHOR = 1798336800000


def register(source, mode):
    source.update(
        wireFormat="device-properties-v1",
        anchorMs=ANCHOR,
        streamId="pumps",
        streamRevision="3",
        groupId="G1",
        groupRevision="5",
        snapshotDigest="sha256:" + source["snapshotDigest"],
    )
    ref = {
        k: source[k] for k in ("spaceId", "sourceInstanceId", "streamId", "streamRevision", "parserRevision")
    }
    fields, templates = [], {}
    devices, bindings = [], {}
    roles = {"inlet": "inlet", "outlet": "outlet", "temperature": "temp", "power": "power"}
    paths = ("inlet", "outlet", "temp", "power") if mode == "local" else ("p_in", "p_out", "de", "kw")
    for code, unit, name in zip(roles.values(), ("MPa", "MPa", "℃", "kW"), paths, strict=True):
        spec = {"pointCode": code, "type": {"kind": "primitive", "data": "FLOAT64"}, "unit": unit}
        fields.append(spec | {"fieldPath": "properties." + name})
        templates[code] = spec | {"templatePointId": "pump." + code}
    stream = {"formatVersion": 1, "ref": ref, "fields": fields}
    for i in (1, 2):
        member = "P10" + str(i)
        device = ("D10" if mode == "local" else "gateway-") + str(i)
        points = []
        bindings[member] = {}
        for field in fields:
            code = field["pointCode"]
            point = {"fieldPath": field["fieldPath"], "acquisitionPointId": device + "." + code}
            points.append(point)
            bindings[member][code] = {
                "stream": deepcopy(ref),
                "point": point
                | {"businessPointId": member + "." + code, "bindingRevision": "2", "deviceId": device},
            }
        devices.append({"deviceId": device, "points": points})
    snapshot = {
        "formatVersion": 2,
        "ref": {
            "spaceId": "lab",
            "groupId": "G1",
            "revision": "5",
            "contentDigest": source["snapshotDigest"],
        },
        "content": {
            "streams": [deepcopy(stream)],
            "componentRoles": templates,
            "members": {m: {"memberRole": "pump", "attributes": {}} for m in bindings},
            "bindings": bindings,
            "attributeSpecs": {},
        },
    }
    result = {
        "unit": "U01",
        "topic": "pumps",
        "stream": stream,
        "devices": devices,
        "snapshot": snapshot,
        "roles": roles,
    }
    source["registrationSha256"] = four_points.registration_digest(result)
    return result


def evidence(mode):
    data = documents(mode)
    source = data["manifest"]["source"]
    source["referenceSha256"] = sha(b"".join(r["raw"].encode() for r in data["readback"]["rows"]))
    data["registration"] = register(source, mode)
    key = scope_key(source)
    for section in ("producer", "readback", "controls"):
        data[section]["source"] = deepcopy(source)
    rows = {}
    for ack, record in zip(data["producer"]["rows"], data["readback"]["rows"], strict=True):
        sample = json.loads(record["raw"])
        i = sample["object"][-1]
        device = "D10" + i if mode == "local" else "gateway-" + i
        t = float(sample["fields"]["temperature"])
        props = (
            {"inlet": 0.5, "outlet": 1.2, "temp": t, "power": 60.0}
            if mode == "local"
            else {"p_in": 0.5, "p_out": 1.2, "de": t, "kw": 60.0}
        )
        ts = ANCHOR + sample["sample"] * 1000
        body = json.dumps({"deviceId": device, "timestamp": ts, "properties": props}, separators=(",", ":"))
        ack.update(
            v2Sha256=ack["sha256"],
            sha256=sha(body.encode()),
            object=sample["object"],
            sampleDevice=sample["device"],
            deviceId=device,
            sampleMs=ts,
            appendMs=ts + int(i),
        )
        record.update(raw=body, appendMs=ts + int(i), timestampType="LogAppendTime")
        rows[ack["order"]] = ack
    for mark in data["controls"]["rows"]:
        mark["atMs"] = ANCHOR + mark["at"] * 1000
        rows[mark["order"]] = mark
    for phase in ROUNDS:
        for name, stream in data[phase + "/workers"].items():
            stream["scope"]["sourceKey"] = key
            data[phase + "/targets"][name]["scope"]["sourceKey"] = key
            for epoch in stream["epochs"]:
                for c in epoch["commits"]:
                    entry = c["input"]
                    entry.update(rows[entry["order"]], sourceKey=key)
                    c["observedMs"] += ANCHOR + 120000
                if epoch["resume"]:
                    replay = epoch["resume"]["replay"]
                    replay.update(rows[replay["order"]], sourceKey=key)
    return data


class FourPoints(unittest.TestCase):
    def test_independent_wire_and_three_rounds(self):
        for mode in ("local", "external"):
            data = evidence(mode)
            export = wire_plan(data.__getitem__)
            actions = export["actions"]
            samples = [a for a in actions if a["action"] == "sample"]
            controls = [a for a in actions if a["action"] != "sample"]
            self.assertEqual([a["raw"] for a in samples], [r["raw"] for r in data["readback"]["rows"]])
            self.assertEqual([a["order"] for a in controls], [25, 26, 27, 46, 53, 54, 57])
            self.assertTrue(all(a["issued"] is False and "proof" not in a for a in controls))
            self.assertEqual([s["id"] for s in samples[30:32]], ["s31", "s32"])
            self.assertTrue(all(s["sampleMs"] == ANCHOR + 75000 for s in samples[30:32]))
            self.assertEqual(len({s["sha256"] for s in samples}), 50)
            self.assertTrue(all("offset" not in s and "appendMs" not in s for s in samples))
            wire = verify_wire(data.__getitem__)
            self.assertEqual(wire["wireSha256"], export["wireSha256"])
            self.assertEqual(
                wire["wireSha256"],
                {
                    "local": "1a15c0ce5f8fc202aababfeb8b682b263459fe2adda5502fbfefba64127784c7",
                    "external": "1d2a7b40b19a788404be9d21b067701da3aaf4b3f9caea0ac039c2c69212a0da",
                }[mode],
            )
            self.assertFalse(wire["markersVerified"] or wire["graphsVerified"])
            self.assertEqual((len(wire["interval"]), len(wire["boundary"])), (48, 2))
            self.assertEqual(
                (wire["interval"][0]["position"][-1], wire["interval"][0]["offset"]),
                (1 if mode == "local" else 801, 10),
            )
            report = reconcile(data.__getitem__)
            self.assertEqual(report["sourceKey"], export["sourceKey"])
            self.assertFalse(report["markersVerified"])
            self.assertIn("issuerAuthority", report["unverified"])

    def test_registration_and_anchor(self):
        data = evidence("external")

        def invalid(change):
            doc = deepcopy(data)
            src, reg = doc["manifest"]["source"], doc["registration"]
            change(src, reg, reg["snapshot"]["content"])
            # 即使重新固定文档摘要，内部字段冲突仍须检出。
            src["registrationSha256"] = four_points.registration_digest(reg)
            with self.assertRaises((KeyError, ValueError)):
                wire_plan(doc.__getitem__)

        for change in (
            lambda s, r, c: s.pop("anchorMs"),
            lambda s, r, c: s.update(referenceSha256="0" * 64),
            lambda s, r, c: s.update(anchorMs=ANCHOR // 1000),
            lambda s, r, c: r["roles"].pop("temperature"),
            lambda s, r, c: s.update(parserRevision="other"),
            lambda s, r, c: s.update(groupId="other"),
            lambda s, r, c: r.update(unit="other"),
            lambda s, r, c: c["members"]["P101"].update(memberRole="valve"),
            lambda s, r, c: r["devices"][0]["points"].pop(),
            lambda s, r, c: r["devices"][0]["points"][0].update(acquisitionPointId="foreign"),
            lambda s, r, c: c["bindings"]["P101"]["temp"]["point"].update(deviceId="gateway-2"),
            lambda s, r, c: c["bindings"]["P101"]["power"]["point"].update(fieldPath="properties.de"),
            lambda s, r, c: c["componentRoles"]["power"].update(unit="kWh"),
            lambda s, r, c: c["componentRoles"]["temp"].update(type={"kind": "primitive", "data": "STRING"}),
            lambda s, r, c: c["bindings"]["P102"].pop("power"),
            lambda s, r, c: c["bindings"]["P102"]["inlet"]["stream"].update(streamRevision="4"),
        ):
            invalid(change)
        data["registration"]["devices"].reverse()
        with self.assertRaisesRegex(ValueError, "registration changed"):
            wire_plan(data.__getitem__)

    def test_physical_corruption(self):
        data = evidence("local")
        for change in (
            lambda p, r: p[0].update(id="s2"),
            lambda p, r: p[0].update(position=p[1]["position"]),
            lambda p, r: p[0].update(v2Sha256=p[1]["v2Sha256"]),
            lambda p, r: p[0].update(sha256=p[1]["sha256"]),
            lambda p, r: p[0].update(offset=r[1]["offset"]),
            lambda p, r: p[0].update(appendMs=ANCHOR),
            lambda p, r: r[1].update(raw=r[0]["raw"]),
            lambda p, r: r[2].update(raw=r[0]["raw"]),
            lambda p, r: r[0].update(raw=r[0]["raw"].replace("0.5", "0.50")),
            lambda p, r: r[0].update(timestampType="CreateTime"),
            lambda p, r: r[0].update(appendMs=ANCHOR - 1),
            lambda p, r: r[1].update(offset=r[0]["offset"]),
            lambda p, r: r.__setitem__(slice(0, 2), [r[1], r[0]]),
            lambda p, r: (p.extend(p[:]), r.extend(r[:])),
            lambda p, r: r.pop(),
        ):
            doc = deepcopy(data)
            change(doc["producer"]["rows"], doc["readback"]["rows"])
            with self.assertRaises(ValueError):
                verify_wire(doc.__getitem__)

    def test_no_baseline_or_control_substitution(self):
        data = evidence("local")
        for change in (
            lambda d: d["controls"].update(verified=True),
            lambda d: d["joint/workers"]["ALARM"]["epochs"][0]["commits"][0].update(observedMs=ANCHOR),
            lambda d: d["controls"]["rows"][0].update(issued=False),
            lambda d: d["controls"]["rows"][0].update(atMs=ANCHOR + 60001),
            lambda d: d["manifest"]["source"].pop("wireFormat"),
            lambda d: d["joint/workers"]["ALARM"]["epochs"][0]["commits"][0]["input"].update(appendMs=1),
            lambda d: d["producer"]["rows"][0].update(deviceId="D1"),
        ):
            doc = deepcopy(data)
            change(doc)
            with self.assertRaises(ValueError):
                reconcile(doc.__getitem__)
        with self.assertRaises(ValueError):
            verify_wire(documents("local").__getitem__)

    def test_cli(self):
        data = evidence("external")
        with TemporaryDirectory() as folder:
            root = Path(folder)
            for name in ("manifest", "registration", "producer", "readback"):
                (root / (name + ".json")).write_bytes(json.dumps(data[name]).encode())
            for flag in ("--encode", "--check-wire"):
                output = root / (flag + ".json")
                subprocess.run(
                    [sys.executable, "-B", HERE / "same_source.py", flag, root, "--output", output],
                    check=True,
                )
                self.assertFalse(json.loads(output.read_bytes())["markersVerified"])


if __name__ == "__main__":
    unittest.main()
