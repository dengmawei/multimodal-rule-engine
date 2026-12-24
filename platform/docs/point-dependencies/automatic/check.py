"""离线比较两个容量互换的实测目录。只核对已保存记录，不启动或替代联验。"""
import json
from pathlib import Path
import sys
import unittest


def load(directory, name):
    return json.loads((directory / name).read_bytes())


def stable(data):
    if isinstance(data, list):
        return [stable(row) for row in data]
    if isinstance(data, dict):
        return {k: stable(v) for k, v in data.items() if k != "observedAt"}
    return data


def compare(left, right):
    check = unittest.TestCase()
    results = []
    for directory, slots in ((left, [1, 2]), (right, [2, 1])):
        report = load(directory, "workers.json")
        page = load(directory, "browser.json")
        a, b, first, old, switch, late, resumed, replay = report["journal"]["decisions"]
        check.assertEqual([a["slots"], b["slots"]], slots)
        check.assertEqual([a["worker"], b["worker"]], ["pressure-1", "pressure-2"])
        check.assertNotEqual(a["session"], b["session"])
        winner, standby = sorted([a, b], key=lambda item: -item["slots"])
        check.assertEqual([first["worker"], old["worker"], switch["from"]], [winner["worker"]] * 3)
        check.assertEqual(report["fault"]["pid"], report[winner["worker"]]["pid"])
        check.assertEqual([resumed["worker"], switch["to"]], [standby["worker"]] * 2)
        check.assertEqual([first["epoch"], old["epoch"], resumed["epoch"]], [1, 1, 2])
        check.assertGreater(switch["pausedPolls"], 0)
        check.assertEqual([late["before"], late["submit"], late["after"]],
                          ["UNKNOWN", "PARTITION_FENCED", "NOT_COMMITTED"])
        for field in ("position", "input", "delta", "restoredThrough"):
            check.assertEqual(old[field], resumed[field])
        check.assertEqual([resumed["position"], resumed["restoredThrough"]], [1, 1])
        check.assertEqual([replay["epoch"], replay["commitSeq"], replay["nextPosition"]], [2, 2, 2])
        commits = report["journal"]["committed"]
        check.assertEqual([x["fields"]["value"] for x in commits], [.70, .65])
        activity = page["assets"]["detail"]["activity"]
        check.assertEqual("sha256:" + activity["eventId"], commits[-1]["updateId"])
        check.assertEqual([activity["value"], activity["position"], activity["epoch"]], ["0.65", "2", "2"])
        check.assertIsNone(page["viewer"]["detail"]["activity"])
        check.assertEqual(report["projection"]["late"], "STALE_POINT_WINDOW")
        results.append((report["plan"], commits, stable(page)))
        print(report["round"], switch["from"], "->", switch["to"], late["after"])
    check.assertEqual(*results)
    print("PASS")


if __name__ == "__main__":
    here = Path(__file__).resolve().parent
    folders = list(map(Path, sys.argv[1:])) or [here / "12", here / "21"]
    compare(*folders)
