"""按原输入规则独立复核逐键身份、顺序、候选计数与调度队列。"""
import csv
import re
from collections import defaultdict
from pathlib import Path
import sys


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read(root, stem):
    with (root / f"partition-{stem}.csv").open(encoding="utf-8", newline="") as f:
        for row in csv.DictReader(f):
            yield (int(row["case"]), int(row["partitions"])), row


def verify_selected(log):
    """从复跑命令核对实际逐类报告，避免多模块构建缺测仍然成功。"""
    doc = Path(__file__).with_name("README.md").read_text(encoding="utf-8")
    commands = re.findall(r"'-Dtest=([^']+)'", doc)
    require(len(commands) == 1, "expected one test selection")
    expected = commands[0].split(",")
    require(len(expected) == len(set(expected)) == 17, "invalid test selection")
    data = log.read_bytes()
    text = data.decode("utf-16" if data.startswith(b"\xff\xfe") else "utf-8", errors="replace")
    require("[INFO] BUILD SUCCESS" in text, "unsuccessful build")
    results = re.findall(
        r"Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+), [^\r\n]* -- in ([\w.]+)",
        text,
    )
    actual = [name.split(".")[-1] for *_, name in results]
    require(sorted(actual) == sorted(expected), f"mismatched test classes: {actual}")
    for count, failures, errors, skipped, name in results:
        require(int(count) > 0 and failures == errors == skipped == "0", name)
    total = sum(int(row[0]) for row in results)
    require(total >= 67, "incomplete test run")
    print("classes", len(actual), "tests", total, "failures 0 errors 0 skipped 0")


def verify(root):
    series = defaultdict(list)
    lanes = defaultdict(list)
    for layout, row in read(root, "order"):
        series[layout].append(row)
    for layout, row in read(root, "queues"):
        lanes[layout].append(row)

    layouts = {(hot, n) for hot in (0, 40, 100) for n in (1, 2, 4, 8)}
    require(set(series) == set(lanes) == layouts, "incomplete layouts")
    references = {}
    for hot, n in sorted(layouts):
        label = f"hot={hot} partitions={n}"
        rows = series[hot, n]
        require(sorted(int(r["position"]) for r in rows) == list(range(160)), label + " offsets")
        require(len({r["trigger"] for r in rows}) == 160, label + " triggers")
        by_key = defaultdict(list)
        for row in rows:
            p = int(row["position"])
            k = p % 16 if hot == 0 else 0 if (p % 10) * 10 < hot else 1 + (p // 10 + p % 10) % 15
            require(row["key"] == f"P{k}", label + " key")
            entries = by_key[k]
            require(not entries or entries[-1][0] < p, label + " order")
            require(int(row["count"]) == len(entries) + 1, label + " count")
            entries.append((p, row["trigger"]))
        require(by_key == references.setdefault(hot, by_key), label + " baseline")

        q = lanes[hot, n]
        require(len(q) == n and {r["lane"] for r in q} == {f"p{i}" for i in range(n)}, label + " lanes")
        queued = [int(r["queued"]) for r in q]
        require(sum(queued) == 160 and all(r["remaining"] == "0" for r in q), label + " backlog")
        for lane in q:
            size, rounds, batch = (int(lane[f]) for f in ("queued", "rounds", "maxBatch"))
            require(0 <= batch <= 8 and rounds <= size <= batch * rounds, label + " batches")
            require((size > 0) == (int(lane["bytes"]) > 0), label + " bytes")
        print(label, "keys", len(by_key), "queued", queued, "remaining 0")


if __name__ == "__main__":
    require(len(sys.argv) in (1, 3), "supply both the CSV directory and the Maven log")
    root = Path(sys.argv[1]) if len(sys.argv) == 3 else Path(__file__).parent
    verify_selected(Path(sys.argv[2]) if len(sys.argv) == 3 else root / "selected.txt")
    verify(root)
