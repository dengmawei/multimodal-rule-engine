"""只读复算泵样本 v2，按业务键内顺序与手算表或外部实得 CSV 逐笔核对。"""
import argparse
import csv
import json
import sys
from collections import defaultdict
from decimal import Decimal
from itertools import zip_longest
from pathlib import Path

from scenarios import CALCULATE

ROOT = Path(__file__).resolve().parent
EXPECTED = ROOT.parents[3] / "docs/pump-samples/v2"
COLUMNS = "version case at object metric result revision start end target value unit status reason".split()
ASSETS = json.loads((ROOT / "assets.json").read_bytes())
CASES = sorted(path.stem for path in ROOT.glob("*.json") if path.stem != "assets")


def load(name):
    data = json.loads((ROOT / f"{name}.json").read_bytes())
    if data["version"] != ASSETS["version"] or name != data["case"]:
        raise ValueError(f"{name} 样本身份不符")
    return data


def replay(data, source):
    """案例独占一个来源流。原位置可重放，原文不能变，更换登记方式也要重新解析设备。"""
    origin = ASSETS["sources"][source]
    seen = {}
    ids = set()
    last = -1
    for i, item in enumerate(data["actions"], 1):
        if item["order"] != i or item["at"] < last:
            raise ValueError(f"接管顺序错误 {i}")
        last = item["at"]
        if "action" in item:
            yield item
            continue

        device, offset = item[source]
        position = (origin["origin"], data["case"], origin["partition"], offset)
        body = (device, item["sample"], item["id"], item["fields"])
        if item["sample"] > last or seen.get(position, body) != body:
            raise ValueError(f"采样时间或重放内容冲突 {position}")
        if position not in seen and item["id"] in ids:
            raise ValueError(f"采样身份冲突 {item['id']}")
        yield dict(order=i, at=last, sample=item["sample"], id=item["id"],
                   device=device, position=position, object=origin["bindings"][device],
                   fields=item["fields"], action="replay" if position in seen else "sample")
        seen[position] = body
        ids.add(item["id"])


def calculate(data, source):
    rows = []

    def emit(at, obj, metric, result, value, unit, reason, status="FINAL",
             span=None, target="business", revision=1):
        if value is not None and unit in ASSETS["units"].values():
            value = Decimal(value).quantize(Decimal(1).scaleb(-ASSETS["scale"]),
                                            rounding=ASSETS["rounding"])
        values = (data["version"], data["case"], at, obj, metric, result, revision,
                  *(span or ("", "")), target, value, unit, status, reason)
        rows.append(dict(zip(COLUMNS, ("" if x is None else str(x) for x in values), strict=True)))

    CALCULATE[data["kind"]](list(replay(data, source)), data["params"], ASSETS, emit)
    return rows


def read_csv(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames != COLUMNS:
            raise ValueError(f"{path} 表头不符 {reader.fieldnames}")
        rows = list(reader)
        if not rows or any(None in row or None in row.values() for row in rows):
            raise ValueError(f"{path} 空表或列数不符")
        return rows


def compare(expected, actual):
    """不同对象和目标可交错。键内不排序、不按结果去重，避免漏发和重发相互抵消。"""
    def group(rows):
        groups = defaultdict(list)
        for row in rows:
            groups[tuple(row[k] for k in ("case", "object", "metric", "target"))].append(row)
        return groups

    left, right = group(expected), group(actual)
    for key in dict.fromkeys([*left, *right]):
        for index, (want, got) in enumerate(zip_longest(left[key], right[key]), 1):
            if want == got:
                continue
            if want and got:
                diff = [f"{col}={want[col]!r} -> {got[col]!r}" for col in COLUMNS
                        if want[col] != got[col]]
            else:
                diff = ["缺笔" if want else "多笔"]
            raise ValueError(f"{'/'.join(key)} 第 {index} 笔 {(want or got)['result']} "
                             + ", ".join(diff))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", choices=CASES)
    parser.add_argument("--source", choices=ASSETS["sources"])
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--actual", type=Path, help="对照同格式外部结果")
    mode.add_argument("--replay", action="store_true", help="向标准输出导出单来源 JSONL")
    mode.add_argument("--csv", action="store_true", help="向标准输出导出复算结果")
    args = parser.parse_args()
    if args.replay and not (args.case and args.source):
        parser.error("--replay 需要 --case 和 --source")

    if not CASES or set(CASES) != {path.stem for path in EXPECTED.glob("*.csv")}:
        raise ValueError("冻结案例和预期表没有一一对应")
    total = []
    for case in [args.case] if args.case else CASES:
        data = load(case)
        if args.replay:
            for action in replay(data, args.source):
                print(json.dumps(dict(version=data["version"], case=case, **action), ensure_ascii=False))
            return

        expected = read_csv(EXPECTED / f"{case}.csv")
        for source in [args.source] if args.source else ASSETS["sources"]:
            rows = calculate(data, source)
            compare(expected, rows)
            if not args.csv:
                print(f"{case} {source} {len(rows)} OK")
        total.extend(rows)

    if args.actual:
        compare(total, read_csv(args.actual))
        print(f"actual {len(total)} OK")
    if args.csv:
        writer = csv.DictWriter(sys.stdout, fieldnames=COLUMNS, lineterminator="\n")
        writer.writeheader()
        writer.writerows(total)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, ValueError, OSError, csv.Error) as error:
        sys.exit(f"FAIL {error}")
