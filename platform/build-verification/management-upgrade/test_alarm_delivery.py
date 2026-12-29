"""只用仓库 Git 对象与合成行。离线反例不代表数据库已执行 DDL 或恢复。"""
from collections import Counter
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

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
