"""告警责任迁移专项。只访问本轮临时库，不执行生产接管或旧审计补发。"""
import json
from pathlib import Path
import re
import subprocess

import pymysql

from fixture import PLATFORM, check, digest
from samples import DIGEST, PENDING, STAMP, RowMismatch, insert, verify
from upgrade_rehearsal import apply

REVISION = "793247cd75d05b3360a53e9be65941b13e35232a"
MIGRATION = "V048__managed_alarm_delivery.sql"
SHA256 = "09a3bbddffe0fbff70ae1a5f3b7beae9aa3c90111d637d5f4494d0a45bd6987b"
PREFIX_SHA256 = "88d09194f853fb11fec07d743b6a73d7497d2385635ff095edb27e65dc5507be"
FOLDER = "platform/control-service/src/main/resources/db/migration"


def git(*args):
    return subprocess.check_output(["git", *args], cwd=PLATFORM.parent, stderr=subprocess.DEVNULL, timeout=30)


def control_paths(files, *, stage=None):
    """固定提交和本地合入分别核验。已跟踪的末版被删时禁止静默退回上一版。"""
    original = git("ls-tree", "-r", "HEAD", "--", FOLDER).splitlines()
    tracked = [item.split(b"\t", 1)[1].decode() for item in original]
    names = [p.name for p in files]
    check(47 <= len(tracked) <= len(files) <= 48
          and tracked == [FOLDER + "/" + name for name in names[:len(tracked)]],
          "control migration count")
    prefix = b"".join((p.name + "\0" + p.read_text(encoding="utf-8") + "\0").encode() for p in files[:47])
    check(digest(prefix) == PREFIX_SHA256, "control V001-V047 drift")
    if len(files) == 48:
        check(names[-1] == MIGRATION and digest(files[-1].read_text(encoding="utf-8").encode()) == SHA256,
              "local V048 drift")

    if stage is None:
        return files

    # git show 直接读取指定对象，不切换工作树。旧脚本逐个比较 Git 对象清单，另有本地文本摘要。
    pinned = git("ls-tree", "-r", REVISION, "--", FOLDER).splitlines()
    check(len(pinned) == 48 and pinned[:47] == original[:47]
          and pinned[-1].endswith(("\t" + FOLDER + "/" + MIGRATION).encode()), "pinned control history")
    raw = git("show", REVISION + ":" + FOLDER + "/" + MIGRATION)
    check(digest(raw) == SHA256, "pinned V048 drift")
    target = Path(stage) / MIGRATION
    with target.open("xb") as output:
        output.write(raw)
    return [*files[:47], target]


TABLE = "managed_alarm_delivery"
LEASE = (DIGEST, 7, '{"epoch":"7","holder":"worker","origin":"旧租约"}')
AUDIT = ("space", "rule", "run", "decision", "v1", '{"mode":"AUDIT","result":"accepted"}', STAMP)
FRAME = "sha256:" + "c" * 64
BUSINESS = "sha256:" + "d" * 64
ENVELOPE = "sha256:" + "e" * 64
# 排除记录占物理位置 1，正式顺序从 1 开始。候选尚未占用业务号、信封或正式顺序。
ROWS = (
    (DIGEST, 0, None, None, "HEAD", 6, None, None, None, '{"tail":3,"committed":1}'),
    (DIGEST, 1, "sha256:" + "f" * 64, 0, "EXCLUDED", 2, None, None, None, '{"reason":"excluded"}'),
    (DIGEST, 2, FRAME, 0, "COMMITTED", 2, 1, BUSINESS, ENVELOPE, '{"event":"超限","raw":"0.1234567890123456789"}'),
    (DIGEST, 3, PENDING["control"][1][4], 0, "CANDIDATE", 1, None, None, None, '{"pending":true}'),
)


def evidence_samples():
    """在读库前独立构造三个时点的不可变预期。只模拟正文分段和格式标记，不生成业务证明。"""
    snapshots = [ROWS]
    body = ROWS[2][-1]
    for revision, kind in ((3, "RESERVE"), (4, "CONFIRM")):
        # JSON 字段内的换行必须转义，两个紧凑段之间才是真正的 LF。保留首段的高精度原文。
        action = json.dumps({"kind": kind, "cluster": "中文\n集群", "attempt": "sample-1"},
                            ensure_ascii=False, separators=(",", ":"))
        body += "\n" + action
        header = json.dumps({"prefix": {"entries": 3, "committed": 1, "evidenceFormat": "alarm-lines-v1"}},
                            separators=(",", ":"))
        head = (*ROWS[0][:5], ROWS[0][5] + revision - 2, *ROWS[0][6:9], header)
        detail = (*ROWS[2][:5], revision, *ROWS[2][6:9], body)
        snapshots.append((head, ROWS[1], detail, ROWS[3]))
    return tuple(snapshots)


SNAPSHOTS = evidence_samples()


def check_snapshot(rows, expected):
    """先定位原行，再核实样本完整性。只有完整旧快照才允许归类为少一次动作。"""
    check(len(rows) == len(expected), "alarm row count")
    for row, original in zip(rows, expected):
        check(row[:5] == original[:5] and row[6:9] == original[6:9], "alarm identity")
    revision = rows[2][5]
    check(revision in (2, 3, 4), "alarm revision")
    original = SNAPSHOTS[revision - 2]
    check(rows[0][-1] == original[0][-1], "alarm header format")
    check(rows[2][-1] == original[2][-1], "alarm body bytes")
    check(rows == original, "alarm damaged snapshot")
    if revision + 1 == expected[2][5]:
        raise RowMismatch("missing RESERVE" if revision == 2 else "missing CONFIRM")
    check(rows == expected, "alarm snapshot differs")


def verify_copy(cursor, *, alarms=None):
    # 先核实三类历史原件，缺少计算意向或租约不能冒充告警责任缺失。
    verify(cursor, "control", upgraded=True, pending=True)
    for table, expected in (("managed_delivery_lease", (LEASE,)), ("managed_run_decision", (AUDIT,))):
        cursor.execute(f"SELECT * FROM {table}")
        if tuple(cursor.fetchall()) != expected:
            raise RowMismatch(table)
    if alarms is not None:
        cursor.execute("SELECT * FROM managed_alarm_delivery ORDER BY partition_digest, entry_no")
        rows = tuple(cursor.fetchall())
        if rows != alarms:
            raise RowMismatch(TABLE)
        return rows


def read_snapshot(cursor, expected):
    rows = verify_copy(cursor, alarms=expected)
    check_snapshot(rows, expected)
    # 独立核对存储字节，防止字符集转换或 JSON 重编码掩盖换行和转义差异。
    cursor.execute("SELECT entry_no, CONVERT(HEX(entry_body) USING ascii) FROM managed_alarm_delivery "
                   "ORDER BY partition_digest, entry_no")
    raw = tuple((row[1], row[-1].encode("utf-8").hex().upper()) for row in expected)
    check(tuple(cursor.fetchall()) == raw, "alarm stored bytes")
    return rows


def exercise_snapshots(cursor, backups, empty):
    # 当前库为已经恢复且跑过约束反例的修订 2 副本。每个时点从同一 V048 空账另建，不修改旧副本。
    prior = read_snapshot(cursor, ROWS)
    results = []
    for expected, action in zip(SNAPSHOTS[1:], ("RESERVE", "CONFIRM")):
        revision = expected[2][5]
        source = f"control_alarm_revision_{revision}"
        backups.restore(cursor, source, empty)
        verify_copy(cursor, alarms=())
        for row in expected:
            insert(cursor, TABLE, row)
        read_snapshot(cursor, expected)
        retained = backups.capture(cursor, source)
        backups.restore(cursor, source + "_copy", retained)
        restored = read_snapshot(cursor, expected)
        check(backups.capture(cursor, source)[1] == retained[1], "alarm snapshot original modified")

        # 前一份完整备份按其自身摘要恢复成功，仍须对照独立留存的最新预期检查证据尾部。
        try:
            check_snapshot(prior, expected)
        except RowMismatch as error:
            if error.args != ("missing " + action,):
                raise
        else:
            raise AssertionError("obsolete alarm snapshot accepted")
        results.append(dict(revision=revision, backup=retained[1], body=digest(restored[2][-1].encode("utf-8")),
                            lf=restored[2][-1].count("\n"), previousMissing=action))
        prior = restored
    return results


def reject_stale_copy(cursor):
    try:
        verify_copy(cursor, alarms=ROWS)
    except RowMismatch as error:
        if error.args != (TABLE,):
            raise
        return TABLE
    raise AssertionError("missing alarm responsibility accepted")


def violations():
    # 每个反例仅触发一个约束。正式行使用同帧不同序位，避免原帧重复掩盖其他唯一键失效。
    business, envelope = "sha256:" + "1" * 64, "sha256:" + "2" * 64
    valid = (DIGEST, 4, FRAME, 1, "COMMITTED", 1, 2, business, envelope, "{}")
    for name, column, duplicate in (("frame", 3, 0), ("sequence", 6, 1),
                                    ("business", 7, BUSINESS), ("envelope", 8, ENVELOPE)):
        row = list(valid)
        row[column] = duplicate
        yield 1062, "uk_alarm_delivery_" + name, tuple(row)
    for column, invalid in ((4, "INVALID"), (4, "HEAD"), (5, 0), (3, -1), (2, None)):
        row = [DIGEST, 4, FRAME, 1, "CANDIDATE", 1, None, None, None, "{}"]
        row[column] = invalid
        yield 3819, "chk_alarm_delivery_slot", tuple(row)
    for column, invalid in ((4, "CANDIDATE"), (4, "EXCLUDED"), (6, 0), (6, None), (7, None), (8, None)):
        row = list(valid)
        row[column] = invalid
        yield 3819, "chk_alarm_delivery_order", tuple(row)


def check_constraints(cursor):
    rejected = {}
    for code, key, row in violations():
        try:
            insert(cursor, TABLE, row)
        except pymysql.MySQLError as error:
            if error.args[0] != code or not re.search(r"\b" + key + r"\b", str(error.args[1])):
                raise
            rejected[key] = rejected.get(key, 0) + 1
        else:
            raise AssertionError("expected rejection: " + key)
    return rejected


def table_count(cursor, expected):
    cursor.execute("SELECT COUNT(*), SUM(engine='InnoDB') FROM information_schema.tables "
                   "WHERE table_schema=DATABASE()")
    check(cursor.fetchone() == (expected, expected), "control table or engine mismatch")


def exercise(cursor, backups, source, migration):
    """由旧样本升级后的 V047 单独分支，原库留给从 M2 直接升级的通用检查。"""
    table_count(cursor, 79)
    seeded = "control_attempts"
    backups.restore(cursor, seeded, backups.capture(cursor, source))
    insert(cursor, *PENDING["control"])
    insert(cursor, "managed_delivery_lease", LEASE)
    insert(cursor, "managed_run_decision", AUDIT)
    verify_copy(cursor)
    before = backups.capture(cursor, seeded)

    def upgrade(schema):
        apply(cursor, [migration])
        table_count(cursor, 80)
        verify_copy(cursor, alarms=())
        return backups.capture(cursor, schema)

    empty_backup = upgrade(seeded)
    empty = empty_backup[1]
    for row in ROWS:
        insert(cursor, TABLE, row)
    verify_copy(cursor, alarms=ROWS)
    retained = backups.capture(cursor, seeded)
    check(retained[1] != empty, "alarm rows missing from dump")

    preserved = "control_alarm_retained"
    backups.restore(cursor, preserved, retained)
    verify_copy(cursor, alarms=ROWS)
    rejected = check_constraints(cursor)
    verify_copy(cursor, alarms=ROWS)
    restored = backups.capture(cursor, preserved)[1]
    check(restored == retained[1], "constraint probes modified copy")
    evidence = exercise_snapshots(cursor, backups, empty_backup)

    # 从带意向、租约和旧审计的同一备份重升。结构和旧数据一致，唯独没有切版后的告警责任。
    stale = "control_alarm_stale"
    backups.restore(cursor, stale, before)
    verify_copy(cursor)
    repeated = upgrade(stale)[1]
    check(repeated == empty, "alarm upgrade drift")
    missing = reject_stale_copy(cursor)
    check(backups.capture(cursor, seeded)[1] == retained[1], "alarm original modified")
    cursor.execute(f"USE {source}")
    return dict(v047=before[1], v048=empty, repeatFromBackup=repeated, retained=retained[1], restored=restored,
                states=[row[4] for row in ROWS], rejected=rejected, staleBackupRejectedFor=missing,
                evidenceSnapshots=evidence)
