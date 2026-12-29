"""纯离线。构造时刻由夹具指定，不启动服务、浏览器或负载。"""

import json
import subprocess
import sys
import tempfile
import unittest
from copy import deepcopy
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from ledger import reconcile
from proxy_evidence import HEADER, Trace, describe, instrument, join, key

HERE = Path(__file__).resolve().parent


class LedgerTest(unittest.TestCase):
    def setUp(self):
        self.plan, self.raw = [
            json.loads((HERE / "fixtures" / (name + ".json")).read_bytes())
            for name in ("expected", "observed")
        ]

    def test_watermarks(self):
        # 第一批 B 在截止前已经生效但尚未确认。第二批 A 的提交不在截止内。
        self.raw["operations"].reverse()
        result = reconcile(self.plan, self.raw)
        a, b = result["cutoff"]["targets"]
        self.assertEqual(result["cutoff"]["received"], 4)
        self.assertEqual([r["commits"] for r in result["cutoff"]["stages"]], [2, 1])
        self.assertEqual((a["expected"], a["notCommitted"], a["confirmed"]), (2, 1, 1))
        self.assertEqual(
            (b["sent"], b["applied"], b["confirmed"], b["unknown"], b["backlog"]), (1, 1, 0, 1, 1)
        )
        self.assertEqual(
            [(r["confirmed"], r["backlog"]) for r in result["drained"]["targets"]], [(2, 0), (1, 0)]
        )
        self.plan["cutoff"] = 37
        a, b = reconcile(self.plan, self.raw)["cutoff"]["targets"]
        self.assertEqual((a["confirmed"], b["inFlight"], b["unknown"]), (1, 1, 0))

    def test_missing_duplicate(self):
        for table in ("input", "stages", "effects", "operations", "receiver"):
            for operation in ("omit", "repeat", "replace"):
                with self.subTest(table=table, change=operation):
                    raw = deepcopy(self.raw)
                    rows = raw[table]
                    if operation == "omit":
                        rows.pop()
                    elif operation == "repeat":
                        rows.append(rows[0])
                    else:
                        rows[-1] = rows[0]
                    with self.assertRaises(ValueError):
                        reconcile(self.plan, raw)

    def test_crossed_identity_and_clocks(self):
        for table, pos, change in (
            ("input", 1, {"batch": "second"}),
            ("input", 1, {"digest": "f" * 64}),
            ("input", 0, {"run": "foreign"}),
            ("input", 1, {"received": 21}),
            ("stages", 1, {"inputs": [[0, 11]]}),
            ("stages", 2, {"sequence": 7}),
            ("stages", 2, {"committed": 12}),
            ("stages", 1, {"committed": 19}),
            ("stages", 1, {"parents": [["calculate", 0, 5]]}),
            ("stages", 3, {"outputs": ["r1"]}),
            ("effects", 0, {"attempt": "original1"}),
            ("effects", 1, {"effect": "e0"}),
            ("effects", 1, {"binding": "2"}),
            ("effects", 2, {"batch": "first"}),
            ("operations", 3, {"kind": "SEND"}),
            ("operations", 3, {"attempt": "original2"}),
            ("operations", 3, {"at": 39}),
            ("operations", 3, {"seq": 3}),
            ("operations", 1, {"result": "CONFIRMED"}),
            ("operations", 3, {"receipt": "ack0"}),
            ("receiver", 1, {"digest": "f" * 64}),
            ("receiver", 1, {"target": "A"}),
            ("receiver", 1, {"attempt": "original0"}),
            ("receiver", 1, {"applied": 132}),
        ):
            with self.subTest(table=table, change=change):
                bad = deepcopy(self.raw)
                bad[table][pos].update(change)
                with self.assertRaises(ValueError):
                    reconcile(self.plan, bad)
        for field in self.raw["scope"]:
            bad = deepcopy(self.raw)
            bad["scope"][field] = "other"
            with self.assertRaisesRegex(ValueError, "scope"):
                reconcile(self.plan, bad)
        self.raw["drain"] = 129
        with self.assertRaisesRegex(ValueError, "clock"):
            reconcile(self.plan, self.raw)

    def test_batch_overlap(self):
        for data in (self.raw, self.plan):
            data["batches"][1]["first"] = 10
        with self.assertRaisesRegex(ValueError, "overlap"):
            reconcile(self.plan, self.raw)


class EvidenceTest(unittest.TestCase):
    def test_browser_host_correlation(self):
        with tempfile.TemporaryDirectory() as tmp:
            trace = Trace(tmp)
            subprocess.run(["node", HERE / "check-exchange.mjs", trace.folder], check=True)
            report = trace.finish(Path(tmp))
            (command,) = report["commands"]
            self.assertEqual(command["key"], key("/api/runs/private/commands", "opaque"))
            self.assertTrue(command["verifiedByLookup"])
            self.assertEqual(command["outcome"], "CONFIRMED")
            observations = {r["stage"]: r["outcome"] for r in report["exchanges"]}
            self.assertEqual(observations["transfer-race"], "UNKNOWN")
            self.assertEqual(observations["browser-plan-publish"], "PLAN_REJECTED")
            self.assertNotRegex(json.dumps(report), "sensitive|opaque|private|secret")

    def test_old_failures_remain_distinct(self):
        archive = HERE.parents[1] / "review/rehearsal"
        routes = (archive / "second-failure.txt").read_text().splitlines()
        self.assertTrue(any(line.endswith("/scenario-publication 409 409") for line in routes))
        self.assertEqual(describe(409, None, None)["outcome"], "UNKNOWN")
        self.assertEqual(describe(409, {"code": "RESULT_UNKNOWN"}, None)["outcome"], "UNKNOWN")
        aborted = json.loads((archive / "transfer-aborted.json").read_bytes())
        self.assertEqual(
            [r.split()[-2:] for r in aborted["routes"]], [["499", "-"], ["202", "202"], ["200", "200"]]
        )
        r = aborted["receipt"]
        intent = {k: r[k] for k in ("requestId", "action", "version", "operationId", "ownerEpoch")}
        self.assertEqual(
            describe(200, r, intent),
            {"outcome": "REJECTED", "http": 200, "code": "PREVIOUS_TARGET_UNSETTLED"},
        )
        for http, body in (
            (499, r),
            (200, r | {"requestId": "other"}),
            (404, {"code": "COMMAND_NOT_OBSERVED"}),
            (503, {}),
            (200, r | {"ownerEpoch": "99"}),
            (200, r | {"reason": None}),
        ):
            self.assertEqual(describe(http, body, intent)["outcome"], "UNKNOWN")

    @patch("proxy_evidence.time.time_ns", return_value=1000000000)
    def test_trace_no_reissue(self, _):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            t = Trace(root)
            path = "/api/runs/private/commands"
            intent = {"action": "ROLLBACK", "requestId": "opaque", "ownerEpoch": "3"}
            log = root / "gateway/logs"
            log.mkdir(parents=True)
            lines = []
            for method, status, payload in [
                ("POST", 499, None),
                ("GET", 202, intent | {"phase": "PENDING"}),
                ("GET", 200, intent | {"phase": "REJECTED", "reason": "PREVIOUS_TARGET_UNSETTLED"}),
                ("GET", 409, {"code": "SCENARIO_PUBLICATION_MISMATCH", "detail": "private credential"}),
            ]:
                url = (
                    "/api/private/scenario-publication?query=hidden"
                    if status == 409
                    else (path if method == "POST" else path + "/opaque")
                )
                with t.capture("fixture", method, url, intent if method == "POST" else None) as (
                    headers,
                    record,
                ):
                    if payload:
                        record(status, json.dumps(payload))
                    upstream = "-" if status == 499 else str(status)
                    lines.append(
                        headers[HEADER]
                        + " "
                        + "b" * 32
                        + f" 1.000 {method} {status} {upstream} 0.500 0.010 - 0.499"
                    )
            with (
                self.assertRaisesRegex(ValueError, "duplicate command"),
                t.capture("fixture", "POST", path, intent),
            ):
                self.fail()
            (log / "exchanges.log").write_text("\n".join(lines))
            report = t.finish(root)
            self.assertFalse(report["aligned"])
            (command,) = report["commands"]
            self.assertEqual(
                (command["submissions"], command["lookups"], command["outcome"]), (1, 2, "REJECTED")
            )
            self.assertTrue(command["verifiedByLookup"])
            rows = {r["proxy"][0]["status"]: r for r in report["exchanges"]}
            self.assertEqual(
                [rows[n]["outcome"] for n in (499, 202, 200, 409)],
                ["UNKNOWN", "PENDING", "REJECTED", "PLAN_REJECTED"],
            )
            self.assertEqual(rows[499]["key"], rows[200]["key"])
            self.assertNotEqual(rows[499]["key"], key("/other", "opaque"))
            self.assertIsNone(rows[499]["proxy"][0]["upstream"])
            self.assertNotRegex(json.dumps(report), "private|opaque|credential|hidden")
            self.assertEqual(describe(409, {"code": "raw\\nbody"}, None)["code"], None)

    def test_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "nginx.conf"
            file.write_text(
                "access_log logs/routes.log audit;\nproxy_next_upstream off;\nproxy_read_timeout 240s;"
            )
            instrument(file)
            text = file.read_text()
            self.assertIn("proxy_next_upstream off;", text)
            self.assertIn("proxy_read_timeout 240s;", text)
            self.assertNotRegex(text, r"\$args|\$request_body|\$http_authorization|\$request_uri")
            self.assertIn("$upstream_response_time", text)

    @patch("proxy_evidence.time.time_ns", return_value=1000000000)
    def test_gateway_is_independent_of_business(self, _):
        with tempfile.TemporaryDirectory() as tmp:
            trace = Trace(tmp)
            path = "/api/control/runs/test/commands"
            intent = {"requestId": "opaque", "action": "START"}
            lines = []
            for method in ("POST", "GET"):
                url = path if method == "POST" else path + "/opaque"
                with trace.capture("fixture", method, url, intent) as (extra, record):
                    record(200, json.dumps(intent | {"phase": "CONFIRMED"}))
                    lines.append(
                        extra[HEADER] + " " + "a" * 32 + f" 1.000 {method} 200 200 0.123 0.001 0.110 0.120"
                    )
            report = join(trace.folder, lines)
            self.assertTrue(report["aligned"] and report["settled"])
            for broken in (lines[:1], lines + lines[:1], [lines[0].replace("200 200", "200 502"), lines[1]]):
                self.assertFalse(join(trace.folder, broken)["aligned"])
            with trace.capture("fixture", "GET", url) as (extra, record):
                record(200, json.dumps(intent | {"phase": "REJECTED", "reason": "DENIED"}))
                lines.append(extra[HEADER] + " " + "c" * 32 + " 1.000 GET 200 200 0.100 0.001 0.050 0.070")
            conflict = join(trace.folder, lines)
            self.assertFalse(conflict["settled"])
            self.assertTrue(conflict["commands"][0]["conflict"])

    @patch("proxy_evidence.time.time_ns", return_value=1000000000)
    def test_sampling_malformed_response_preserved(self, _):
        import live

        with tempfile.TemporaryDirectory() as tmp:
            env = object.__new__(live.Rehearsal)
            env.trace = Trace(tmp)
            env.ports = {"nginx": 1234}
            env.tokens = {"reviewer": "private"}
            intent = {"action": "PUBLISH", "requestId": "publish", "graphRevision": "1"}
            path = "/api/control/spaces/lab/point-rules/id/commands"
            client = Mock()
            first, second = Mock(status=502), Mock(status=200)
            first.read.return_value = b"<html>redacted</html>"
            second.read.return_value = json.dumps(intent | {"phase": "CONFIRMED"}).encode()
            client.getresponse.side_effect = [first, second]
            with (
                patch.object(live.http.client, "HTTPConnection", return_value=client) as connect,
                self.assertRaises(json.JSONDecodeError),
            ):
                env.route(1234, "private", path, intent)
            self.assertEqual(
                [c.args[:2] for c in client.request.call_args_list],
                [("POST", path), ("GET", path + "/publish")],
            )
            self.assertEqual([c.kwargs["timeout"] for c in connect.call_args_list], [240, 240])
            report = env.trace.finish(Path(tmp))
            self.assertFalse(report["aligned"])
            self.assertEqual(report["commands"][0]["outcome"], "CONFIRMED")
            self.assertNotRegex(json.dumps(report), "private|redacted")

    @patch("proxy_evidence.time.time_ns", return_value=1000000000)
    def test_transfer_timeout_owned_by_original_driver(self, _):
        with patch.object(sys, "path", [str(HERE.parent / "proxy-review"), *sys.path]):
            import joint

        # 模拟旧驱动已在超时处理内发起查询。适配层不得再发第二次提交或改写等待期限。
        intent = {"requestId": "opaque", "action": "ROLLBACK", "ownerEpoch": "2"}
        path = "/api/control/spaces/lab/runs/run/commands"

        def exercise(env, output):
            with self.assertRaises(TimeoutError):
                joint.point_transfer.request(1234, path, "POST", json.dumps(intent).encode())
            joint.point_transfer.request(1234, path + "/opaque")

        with tempfile.TemporaryDirectory() as tmp:
            trace = Trace(tmp)
            with (
                patch.object(joint.point_transfer, "verify_transfer", exercise),
                patch.object(
                    joint,
                    "request",
                    side_effect=[
                        TimeoutError(),
                        json.dumps(
                            intent | {"phase": "REJECTED", "reason": "PREVIOUS_TARGET_UNSETTLED"}
                        ).encode(),
                    ],
                ) as request,
            ):
                joint.traced_transfer(SimpleNamespace(start=Mock()), tmp, trace)
            self.assertEqual([c.args[2] for c in request.call_args_list], ["POST", "GET"])
            self.assertTrue(all(HEADER in c.args[4] for c in request.call_args_list))
            self.assertEqual(trace.finish(Path(tmp))["commands"][0]["outcome"], "REJECTED")


if __name__ == "__main__":
    unittest.main()
