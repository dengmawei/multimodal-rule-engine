"""只用仓库 Git 对象与合成行。离线反例不代表数据库已执行 DDL 或恢复。"""
from collections import Counter
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, call, patch

import pymysql

import rehearse
import alarm_delivery as alarm
from samples import legacy, PENDING, RowMismatch


def copy_cursor(alarms, *, attempts=None, leases=None):
    cursor = Mock()
    cursor.fetchall.side_effect = [
        *((row,) for _, _, row in legacy("control")),
        (PENDING["control"][1],) if attempts is None else attempts,
        (alarm.LEASE,) if leases is None else leases, (alarm.AUDIT,), tuple(alarms)]
    return cursor


def with_field(rows, index, field, value):
    altered = list(rows)
    row = list(rows[index])
    row[field] = value
    altered[index] = tuple(row)
    return tuple(altered)


class AlarmEvidenceSnapshotTest(unittest.TestCase):
    def test_snapshot_rehearsal_uses_separate_backups_and_latest_expectations(self):
        old, held, confirmed = alarm.SNAPSHOTS
        cursor = Mock(rowcount=1)
        replies = []
        for rows in (old, (), held, held, (), confirmed, confirmed):
            replies.extend(copy_cursor(rows).fetchall.side_effect)
            if rows:
                replies.append(tuple((row[1], row[-1].encode("utf-8").hex().upper()) for row in rows))
        cursor.fetchall.side_effect = replies
        backups = Mock()
        empty = (b"empty", "base")
        reserved = (b"held", "v3")
        complete = (b"confirmed", "v4")
        backups.capture.side_effect = [reserved, reserved, complete, complete]
        with patch.object(alarm, "check_snapshot", wraps=alarm.check_snapshot) as compare:
            reports = alarm.exercise_snapshots(cursor, backups, empty)
        self.assertEqual([call(old, held), call(held, confirmed)],
                         [item for item in compare.call_args_list if item.args[0] != item.args[1]])
        self.assertEqual([("v3", 3, 1, "RESERVE"), ("v4", 4, 2, "CONFIRM")],
                         [(r["backup"], r["revision"], r["lf"], r["previousMissing"]) for r in reports])
        self.assertEqual([
            call(cursor, "control_alarm_revision_3", empty),
            call(cursor, "control_alarm_revision_3_copy", reserved),
            call(cursor, "control_alarm_revision_4", empty),
            call(cursor, "control_alarm_revision_4_copy", complete),
        ], backups.restore.call_args_list)

    def test_compact_lines_preserve_payload_and_escaped_lf(self):
        old, held, confirmed = alarm.SNAPSHOTS
        self.assertEqual(alarm.ROWS, old)
        self.assertNotIn("evidenceFormat", old[0][-1])
        payload = '{"event":"超限","raw":"0.1234567890123456789"}'
        reserve = r'{"kind":"RESERVE","cluster":"中文\n集群","attempt":"sample-1"}'
        confirm = r'{"kind":"CONFIRM","cluster":"中文\n集群","attempt":"sample-1"}'
        for revision, rows in enumerate((old, held, confirmed), 2):
            with self.subTest(revision=revision):
                alarm.check_snapshot(rows, rows)
                self.assertEqual(revision, rows[2][5])
                self.assertEqual(revision + 4, rows[0][5])
                self.assertEqual(old[1::2], rows[1::2])
                expected = "\n".join((payload, reserve, confirm)[:revision - 1]).encode("utf-8")
                self.assertEqual(expected, rows[2][-1].encode("utf-8"))
                self.assertEqual(revision - 2, expected.count(b"\x0a"))
                self.assertEqual(revision - 2, expected.count(b"\\n"))
                if revision > 2:
                    self.assertEqual("alarm-lines-v1", json.loads(rows[0][-1])["prefix"]["evidenceFormat"])
                    for line in rows[2][-1].split("\n")[1:]:
                        self.assertEqual("中文\n集群", json.loads(line)["cluster"])

    def test_complete_stale_copy_has_the_same_keys_but_lacks_the_last_action(self):
        for prior, latest, action in zip(alarm.SNAPSHOTS, alarm.SNAPSHOTS[1:], ("RESERVE", "CONFIRM")):
            with self.subTest(action=action):
                # 旧副本可按旧时点完整读回，包括原意向、租约和审计。
                restored = alarm.verify_copy(copy_cursor(prior), alarms=prior)
                alarm.check_snapshot(restored, prior)
                self.assertEqual(4, len(restored))
                self.assertEqual([r[:5] + r[6:9] for r in latest], [r[:5] + r[6:9] for r in restored])
                with self.assertRaisesRegex(RowMismatch, "^missing " + action + "$"):
                    alarm.check_snapshot(restored, latest)
                with self.assertRaisesRegex(AssertionError, "alarm damaged snapshot"):
                    alarm.check_snapshot(with_field(restored, 0, 5, latest[0][5]), latest)

    def test_missing_marker_or_truncated_evidence_is_not_a_complete_older_copy(self):
        for latest in alarm.SNAPSHOTS[1:]:
            header = json.loads(latest[0][-1])
            del header["prefix"]["evidenceFormat"]
            for invalid in (json.dumps(header, separators=(",", ":")),
                            latest[0][-1].replace("alarm-lines-v1", "unknown")):
                with self.assertRaisesRegex(AssertionError, "alarm header format"):
                    alarm.check_snapshot(with_field(latest, 0, -1, invalid), latest)
            body = latest[2][-1]
            for invalid in (body[:-1], body.rsplit("\n", 1)[0], body + "\n", body.replace("\n", "\r\n"),
                            body.replace("\\n", "\n"), body.replace("中文", "中又"), body + " "):
                with self.assertRaisesRegex(AssertionError, "alarm body bytes"):
                    alarm.check_snapshot(with_field(latest, 2, -1, invalid), latest)

    def test_changed_identity_or_missing_row_cannot_pass_as_stale_evidence(self):
        _, held, confirmed = alarm.SNAPSHOTS
        with self.assertRaisesRegex(AssertionError, "alarm row count"):
            alarm.check_snapshot(held[:-1], confirmed)
        for column in (0, 1, 2, 3, 4, 6, 7, 8):
            with self.assertRaisesRegex(AssertionError, "alarm identity"):
                alarm.check_snapshot(with_field(held, 2, column, None), confirmed)

    def test_storage_hex_is_checked_even_when_decoded_rows_match(self):
        for rows in alarm.SNAPSHOTS:
            raw = tuple((entry[1], entry[-1].encode("utf-8").hex().upper()) for entry in rows)
            cursor = copy_cursor(rows)
            cursor.fetchall.side_effect = [*cursor.fetchall.side_effect, raw]
            self.assertEqual(rows, alarm.read_snapshot(cursor, rows))
            cursor = copy_cursor(rows)
            cursor.fetchall.side_effect = [*cursor.fetchall.side_effect, with_field(raw, 2, 1, raw[2][1][:-2])]
            with self.assertRaisesRegex(AssertionError, "alarm stored bytes"):
                alarm.read_snapshot(cursor, rows)


class AlarmDeliveryTest(unittest.TestCase):
    def test_pinned_version_and_local_after_integration(self):
        with tempfile.TemporaryDirectory() as root:
            paths = rehearse.migrations("control", stage=Path(root))
            self.assertEqual(48, len(paths))
            self.assertEqual(Path(root) / alarm.MIGRATION, paths[-1])
            self.assertEqual(alarm.SHA256, rehearse.digest(paths[-1].read_bytes()))
            self.assertEqual(paths, alarm.control_paths(paths))

    def test_local_missing_modified_and_extra_versions(self):
        with tempfile.TemporaryDirectory() as root:
            paths = rehearse.migrations("control", stage=Path(root))
            tracked = "\n".join("100644 blob mock\t" + alarm.FOLDER + "/" + path.name for path in paths).encode()
            with patch.object(alarm, "git", return_value=tracked):
                with self.assertRaisesRegex(AssertionError, "control migration count"):
                    alarm.control_paths(paths[:-1])
                with self.assertRaisesRegex(AssertionError, "control migration count"):
                    alarm.control_paths([*paths, Path(root) / "V049__extra.sql"])
                changed = Path(root) / paths[-2].name
                changed.write_text("-- changed history", encoding="utf-8")
                with self.assertRaisesRegex(AssertionError, "V001-V047 drift"):
                    alarm.control_paths([*paths[:-2], changed, paths[-1]])
                paths[-1].write_text("-- changed migration", encoding="utf-8")
                with self.assertRaisesRegex(AssertionError, "local V048 drift"):
                    alarm.control_paths(paths)

    def test_changed_fixed_object_never_reaches_staging(self):
        git = alarm.git
        def corrupt(*args):
            return b"-- changed" if args[0] == "show" else git(*args)

        with tempfile.TemporaryDirectory() as root, patch.object(alarm, "git", side_effect=corrupt):
            with self.assertRaisesRegex(AssertionError, "pinned V048 drift"):
                rehearse.migrations("control", stage=Path(root))
            self.assertFalse((Path(root) / alarm.MIGRATION).exists())

    def test_only_alarm_responsibility_missing(self):
        alarm.verify_copy(copy_cursor([]), alarms=())
        self.assertEqual(alarm.TABLE, alarm.reject_stale_copy(copy_cursor([])))
        with self.assertRaisesRegex(RowMismatch, "managed_compute_attempt"):
            alarm.reject_stale_copy(copy_cursor([], attempts=()))
        with self.assertRaisesRegex(RowMismatch, "managed_delivery_lease"):
            alarm.reject_stale_copy(copy_cursor([], leases=()))
        with self.assertRaisesRegex(AssertionError, "accepted"):
            alarm.reject_stale_copy(copy_cursor(alarm.ROWS))

    def test_all_fields_and_no_audit_backfill(self):
        alarm.verify_copy(copy_cursor(alarm.ROWS), alarms=alarm.ROWS)
        with self.assertRaisesRegex(RowMismatch, alarm.TABLE):
            alarm.verify_copy(copy_cursor(alarm.ROWS), alarms=())
        for index, row in enumerate(alarm.ROWS):
            for column, value in enumerate(row):
                with self.subTest(index=index, column=column):
                    changed = list(row)
                    changed[column] = None if value is not None else 1
                    rows = list(alarm.ROWS)
                    rows[index] = tuple(changed)
                    with self.assertRaisesRegex(RowMismatch, alarm.TABLE):
                        alarm.verify_copy(copy_cursor(rows), alarms=alarm.ROWS)

    def test_only_precise_mysql_errors_accepted(self):
        probes = list(alarm.violations())
        self.assertEqual({1062: 4, 3819: 11}, Counter(code for code, _, _ in probes))
        cursor = Mock()
        cursor.execute.side_effect = [pymysql.MySQLError(code, key) for code, key, _ in probes]
        self.assertEqual({"uk_alarm_delivery_frame": 1, "uk_alarm_delivery_sequence": 1,
                          "uk_alarm_delivery_business": 1, "uk_alarm_delivery_envelope": 1,
                          "chk_alarm_delivery_slot": 5, "chk_alarm_delivery_order": 6},
                         alarm.check_constraints(cursor))
        for code, key in [(1062, "PRIMARY"), (1062, "uk_alarm_delivery_frame_extra"),
                          (3819, "uk_alarm_delivery_frame"), (2013, "lost connection")]:
            cursor.execute.side_effect = pymysql.MySQLError(code, key)
            with self.assertRaises(pymysql.MySQLError):
                alarm.check_constraints(cursor)
        cursor.execute.side_effect = None
        cursor.rowcount = 1
        with self.assertRaisesRegex(AssertionError, "expected rejection"):
            alarm.check_constraints(cursor)


if __name__ == "__main__":
    unittest.main()
