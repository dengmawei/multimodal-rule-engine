"""离线按到达顺序复算泵业务样本。只读原始输入，最后才对照独立保存的逐笔预期。"""
import argparse
import csv
from decimal import Decimal
from itertools import zip_longest
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
SAMPLES = HERE / "pump-samples/v1"
TEMPERATURE = HERE.parents[1] / "build-verification/src/test/resources/group-temperature/v1"
EXPECTED = HERE.parents[1] / "docs/pump-samples/v1"
TTL_MS = 15_000


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_csv(path):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream))


def temperature_step(position, raw, devices, latest, seen):
    """同一位置只贡献一次，恰好到期的成员阻止本次输出，保留本次新读数供补齐。"""
    now = raw["timestamp"]
    if position in seen:
        return "REPLAY", ""
    seen.add(position)
    latest[devices[raw["deviceId"]]] = now, raw["properties"]["de"]

    if len(latest) < len(devices):
        return "MISSING", ""
    if any(not 0 <= now - at < TTL_MS for at, _ in latest.values()):
        return "EXPIRED", ""
    return "READY", sum(value for _, value in latest.values()) / len(latest)


def temperatures(scripts):
    assets = json.loads((TEMPERATURE / "assets.json").read_bytes())
    devices = {row["deviceId"]: pump for pump, row in assets["pumps"].items()}
    positions = json.loads((TEMPERATURE / "scenarios.json").read_bytes())["positionByLine"]
    messages = (TEMPERATURE / "readings.jsonl").read_bytes().splitlines()
    readings = dict(zip(positions, map(json.loads, messages), strict=True))
    steps = [["case", "step", "position", "state", "P101_ageMs", "P102_ageMs", "meanC"]]
    effects = [["step", "kind", "recipient", "resultNo", "position", "meanC"]]

    for case, actions in scripts.items():
        latest, seen, results = {}, set(), []
        targets = ["A"]
        # 游标记已消费的结果数。断线保留游标，首次加入只看此后的新结果。
        cursors = {"resident": 0, "restored": 0}
        offline = set()

        def consume(name, step):
            for index in range(cursors[name], len(results)):
                effects.append([step, "subscription", name, index + 1, *results[index]])
            cursors[name] = len(results)

        for step, action in enumerate(actions, 1):
            (op, item), = action.items()
            if op == "enableTarget":
                require(item not in targets, "目标重复启用")
                targets.append(item)
            elif op == "disconnect":
                require(item in cursors and item not in offline, "没有活跃订阅")
                offline.add(item)
            elif op == "subscribe":
                require(item not in cursors, "已有游标不能重置")
                cursors[item] = len(results)
            elif op == "resume":
                require(item in offline, "没有待恢复订阅")
                offline.remove(item)
                consume(item, step)
            else:
                require(op == "read", f"未知动作 {op}")
                raw = readings[item]
                now = raw["timestamp"]
                state, mean = temperature_step(item, raw, devices, latest, seen)
                ages = [now - latest[p][0] if p in latest else "" for p in ("P101", "P102")]
                steps.append([case, step, item, state, *ages, mean])
                if case != "timeline" or state != "READY":
                    continue

                results.append((item, mean))
                for target in targets:
                    effects.append([step, "target", target, len(results), item, mean])
                for name in cursors:
                    if name not in offline:
                        consume(name, step)
    return steps, effects


def pump_range(first, last):
    return [f"P{i:03}" for i in range(int(first[1:]), int(last[1:]) + 1)]


def confirm(rows, scope):
    """先核对固定缺口，再对副本补绑。只有显式确认且与对象清单一致的范围才可重放。"""
    pumps = {row["pump"]: row.copy() for row in rows}
    require(len(rows) == len(pumps) == 100, "泵重复或缺失")
    missing = [(p, field) for p, row in pumps.items() if not row["direct"]
               for field in ("inlet", "outlet") if not row[field]]
    require(missing == [("P061", "outlet")], "初始缺绑不符")
    repair = scope["repair"]
    require((repair["pump"], repair["field"]) == missing[0], "补绑对象不符")
    pumps["P061"]["outlet"] = repair["point"]

    producers = [p for bounds in scope["confirmedProducerRanges"] for p in pump_range(*bounds)]
    groups = {g: pump_range(*bounds) for g, bounds in scope["confirmedConsumers"].items()}
    require(sorted(producers) == sorted(pumps.keys() - {"P062"}), "压差生产范围不符")
    require(groups == {"G1": pump_range("P001", "P060"), "G2": pump_range("P061", "P100")},
            "机组成员范围不符")

    points = {}
    for pump, row in pumps.items():
        require(pump in groups.get(row["group"], []), f"{pump} 机组不符")
        device = "D" + pump[1:]
        # 本样本的配对依据是同号设备。即使数量正确、两泵数值相同也要识别串绑。
        required_fields = {"direct"} if pump == "P062" else {"inlet", "outlet"}
        for field in ("inlet", "outlet", "direct"):
            needed = field in required_fields
            suffix = "delta" if field == "direct" else field
            require(row[field] == (f"{device}.{suffix}" if needed else ""), f"{pump}.{field} 串泵或缺绑")
            if needed:
                points[row[field]] = (pump, field)
        points[device + ".power"] = (pump, "power")
        require(Decimal(row["ratedKw"]) > 0, f"{pump} 额定功率无效")
    return pumps, points, groups


def calculate(case, arrivals, catalog):
    pumps, points, groups = catalog
    seen, latest, contributions = {}, {}, {}
    for step, row in enumerate(arrivals, 1):
        pos, point = row["position"], row["point"]
        pump, field = points[point]
        require((case == "load") == (field == "power"), "输入量纲不符")
        time, value = int(row["timeMs"]), Decimal(row["value"])
        prefix = [case, step, pos, pump, field]
        if pos in seen:
            require(seen[pos] == row, f"{case} 位置 {pos} 重读内容改变")
            yield [*prefix, "REPLAY", "", "", "", "", ""]
            continue
        seen[pos] = row
        if point in latest and time < latest[point][0]:
            yield [*prefix, "LATE", "", "", "", "", ""]
            continue

        latest[point] = time, value
        if field == "power":
            percent = value * 100 / Decimal(pumps[pump]["ratedKw"])
            yield [*prefix, "LOAD", "", percent, "", "", ""]
            continue

        if field == "direct":
            delta = value
        else:
            inlet, outlet = (latest.get(pumps[pump][key]) for key in ("inlet", "outlet"))
            if inlet is None or outlet is None:
                yield [*prefix, "MISSING", "", "", "", "", ""]
                continue
            delta = outlet[1] - inlet[1]

        # 每台泵只占一个席位。小样本只取前两台，百泵按已确认的完整成员集合等齐。
        group = pumps[pump]["group"]
        members = groups[group] if case == "hundred" else ["P001", "P002"]
        require(pump in members, "泵不在消费范围")
        contributions[pump] = delta
        values = [contributions[p] for p in members if p in contributions]
        ready = len(values) == len(members)
        mean = sum(values) / len(members) if ready else ""
        yield [*prefix, "READY" if ready else "WAIT", delta, "", group, f"{len(values)}/{len(members)}", mean]


def replay():
    catalog = confirm(read_csv(SAMPLES / "pumps.csv"), json.loads((SAMPLES / "scope.json").read_bytes()))
    steps, effects = temperatures(json.loads((SAMPLES / "temperature.json").read_bytes()))
    calculations = [["case", "step", "position", "pump", "field", "state", "deltaMPa", "loadPct",
                     "group", "members", "meanMPa"]]
    for case in ("pressure", "load", "hundred"):
        calculations.extend(calculate(case, read_csv(SAMPLES / f"{case}.csv"), catalog))
    return {"temperature.csv": steps, "effects.csv": effects, "calculations.csv": calculations}


def compare(name, reference, actual):
    for line, (expected, observed) in enumerate(zip_longest(reference, actual), 1):
        require(expected == observed, f"{name} 第 {line} 行，期望 {expected}，读到 {observed}")


def verify(folder, tables):
    for name, rows in tables.items():
        with (folder / name).open(encoding="utf-8", newline="") as stream:
            compare(name, ([str(cell) for cell in row] for row in rows), csv.reader(stream))
        print(f"{folder.name}/{name} 逐行一致，{len(rows) - 1} 条")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--observed", type=Path, help="额外对照同格式的观测目录")
    args = parser.parse_args()
    tables = replay()
    verify(EXPECTED, tables)
    if args.observed:
        verify(args.observed, tables)
