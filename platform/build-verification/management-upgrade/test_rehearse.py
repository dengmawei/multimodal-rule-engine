"""纯离线反例，验证错误分类与旧脚本校验，不替代真实恢复。"""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import pymysql

import rehearse
from samples import RowMismatch, verify


class RehearsalTest(unittest.TestCase):
    def test_baseline_and_sequence(self):
        for role in rehearse.BOUNDARIES:
            rehearse.migrations(role)
        with tempfile.TemporaryDirectory() as root, patch.object(rehearse, "PLATFORM", Path(root)):
            folder = Path(root) / "workbench-service/src/main/resources/db/migration"
            folder.mkdir(parents=True)
            for number in range(1, 9):
                path = folder / f"V{number:03}__changed.sql"
                path.write_text("-- changed", encoding="utf-8")
            with self.assertRaisesRegex(AssertionError, "historical migration drift"):
                rehearse.migrations("workbench")
            path.rename(folder / "V009__gap.sql")
            with self.assertRaisesRegex(AssertionError, "migration sequence"):
                rehearse.migrations("workbench")

    def test_equal_row_count_with_changed_precision_is_rejected(self):
        rows = [row for _, _, row in rehearse.legacy("workbench")]
        changed = list(rows[1])
        changed[3] = changed[3].replace("0.1234567890123456789", "0.12345678901234568")
        cursor = Mock()
        cursor.fetchall.side_effect = [(rows[0],), (tuple(changed),), (rows[2],)]
        with self.assertRaisesRegex(RowMismatch, "rule_graph_snapshot"):
            verify(cursor, "workbench", upgraded=False)

    def test_empty_archive_response_does_not_prove_active_holds(self):
        cursor = Mock(description=None)
        cursor.nextset.return_value = None
        with self.assertRaisesRegex(AssertionError, "archive guard"):
            rehearse.check_protection(cursor, "asset")

    def test_unrelated_duplicate_or_connection_error_is_not_an_expected_refusal(self):
        cursor = Mock()
        cursor.execute.side_effect = pymysql.IntegrityError(1062, "duplicate PRIMARY")
        with self.assertRaises(pymysql.IntegrityError):
            rehearse.check_protection(cursor, "workbench")
        with patch.object(rehearse, "apply", side_effect=pymysql.OperationalError(2013, "lost connection")):
            with self.assertRaises(pymysql.OperationalError):
                rehearse.replay(cursor, "control", ["migration"])


if __name__ == "__main__":
    unittest.main()
