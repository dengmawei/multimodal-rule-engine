"""一次性库合成数据。按首次可写的迁移版本插入，升级后仍用原列、原值逐行核对。"""
import json
from datetime import datetime

from fixture import PLATFORM, check

STAMP = datetime(2026, 1, 1, microsecond=123456)
DIGEST = "sha256:" + "a" * 64


def legacy(role):
    if role == "package":
        # 在 V021 前写入，升级不能把旧图误认为计划，也不能重新激活已释放引用。
        for state in ("ACTIVE", "RELEASED"):
            yield 20, "package_graph_reference", (
                "ref-" + state, "tenant", "org", "space", "actor", "service", "request-" + state,
                "temperature", DIGEST, "mean", 1, "catalog", "origin", "validation",
                "material-" + state, state, STAMP)

    if role == "workbench":
        draft = json.loads((PLATFORM / "contract-json/src/test/resources/workbench/v1/draft.json")
                           .read_text(encoding="utf-8"))
        for field in ("graphJson", "editorStateJson"):
            check("0.1234567890123456789" in draft[field], "missing precision sentinel")
        yield 6, "rule_graph", (draft["graphId"], "tenant", "org", "space", draft["revision"], STAMP)
        yield 6, "rule_graph_snapshot", (
            draft["graphId"], draft["revision"], draft["title"], draft["graphJson"],
            draft["editorStateJson"], json.dumps(draft["analysis"]), "PARTIAL", STAMP)
        yield 7, "rule_scenario_command", (
            "op", "tenant", "org", "space", "actor", "service", "SAVE", "request", DIGEST, None, STAMP)

    if role == "control":
        yield 44, "point_partition_entry", ("op", 1, '{"position":"12","pending":["A"]}')
        yield 45, "sampling_rule_control", ("space", "temperature", "sampling", 3, '{"revision":"7"}')
        yield 45, "sampling_rule_command", (
            "space", "request", "actor", '{"action":"START"}', None, '{"epoch":"4"}',
            '{"owner":"sampling"}', STAMP.replace(microsecond=123000), None)

    if role == "asset":
        yield 3, "asset_directory", ("legacy", '{"templates":{},"assets":{},"groups":{}}')
        for source, unit in (("file", "℃"), ("api", "℉")):
            yield 5, "asset_source_point", (
                "space", source, "pump", "temp", "data.temp", "DOUBLE", unit, "泵", "温度")
        yield 8, "asset_point_production", (
            "space", "request", "RESERVED", '{"revision":"9007199254740993"}')


# 模拟切换后的新增责任。旧备份不含这些行，不允许将恢复旧库宣称为无损接管。
PENDING = {
    "package": ("package_graph_reference", (
        "plan", "tenant", "org", "space", "actor", "service", "plan-request", "temperature", DIGEST,
        "mean", 1, "catalog", "origin", "validation", "plan-material", "ACTIVE", STAMP, "PLAN")),
    "control": ("managed_compute_attempt", (
        1, "space", "run", DIGEST, "sha256:" + "b" * 64, "UNKNOWN", '{"partition":"1"}')),
    "workbench": ("rule_isolated_trial", (
        "tenant", "org", "space", "actor", "request", "00000000-0000-4000-8000-000000000001",
        '{"status":"已隔离"}', STAMP)),
    "asset": ("asset_resource_hold", (
        1, "space", "temperature", "7", "window", "GROUP", "group", "run",
        "PRODUCTION_CALENDAR", "calendar", "1", None, None, None, 0)),
}


def insert(cursor, table, row):
    cursor.execute(f"INSERT INTO {table} VALUES ({','.join(['%s'] * len(row))})", row)
    check(cursor.rowcount == 1, "missing sample: " + table)


class RowMismatch(AssertionError):
    """只报告不符的表，避免向日志输出备份原文。"""


def verify(cursor, role, *, upgraded, pending=False):
    # 按完整行比较，含默认新增列、时间精度、空值和未解析的原始 JSON。
    expected = {}
    for _, table, row in legacy(role):
        if table == "package_graph_reference":
            row += ("GRAPH",)
        if table == "asset_directory":
            row += (0, None, 0)
        if table == "asset_point_production":
            row += (None, None)
        expected.setdefault(table, []).append(row)
    table, row = PENDING[role]
    if upgraded:
        expected.setdefault(table, [])
    if pending:
        expected[table].append(row)

    for table, rows in expected.items():
        cursor.execute(f"SELECT * FROM {table}")
        if sorted(cursor.fetchall()) != sorted(rows):
            raise RowMismatch(table)
