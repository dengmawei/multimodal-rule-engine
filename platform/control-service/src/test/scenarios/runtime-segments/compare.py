"""两个独立隔离运行逐笔对账。原报时钟相同，追加与接管时钟各自取证。"""
import argparse
from base64 import b64decode
from collections import Counter
from datetime import datetime
import json
from pathlib import Path

from audit import reconcile, require


def instant(value):
    return round(datetime.fromisoformat(value).timestamp() * 1000)


def check_clocks(path):
    report = json.loads(path.read_bytes())
    raw = json.loads(path.with_suffix(".private.json").read_bytes())
    data = reconcile(report, raw)
    valid = data["approval"]["validMillis"]
    samples, events, initial = [], [], []
    for _, _, _, _, body in raw["records"]:
        row = json.loads(body)
        if not row.get("batch"):
            continue
        stage = row["writer"]["partition"]["stageId"]["value"]
        for step in row["batch"]["steps"]:
            if stage == "channel-ingress":
                message, = step["downstream"]
                frame = json.loads(b64decode(message["payload"], validate=True))
                reading = json.loads(frame["readingJson"])
                index = len(samples)
                offset, sample, append, digest = data["source"][index]
                take = data["ingress"][index][1]
                require(reading["timeSource"] == "SAMPLE" and int(reading["validForMillis"]) == valid
                        and int(reading["report"]["timestampMillis"]) == sample
                        and reading["report"]["payloadDigest"] == digest
                        and int(reading["firstReceivedAtMillis"]) == append
                        and int(reading["takenAtMillis"]) == take == frame["recordedAtMillis"]
                        and take >= append >= sample, "sample or append clock changed")
                samples.append((offset, sample, append - sample, take - sample))
            if stage == "channel-subscription":
                event = json.loads(b64decode(step["source"], validate=True))
                if step["kind"] == "INPUT":
                    events.append(event)
                else:
                    initial.append(event["initial"]["state"])

    require(len(samples) == len(data["ingress"]), "missing readings")
    require(len(events) == len(data["subscribed"]), "subscription mismatch")
    point_lag = []
    if events:
        require(initial == ["MISSING"] * len(data["timings"]), "changed cut")
        for item, event in zip((v for v in data["delivery"] if v[1] == "dp"), events, strict=True):
            index, sample, _, _ = samples[item[0]]
            require(instant(event["effectiveAt"]) == sample == instant(event["sampleTime"])
                    and instant(event["expiresAt"]) == sample + valid
                    and event["invalidReason"] is None and event["value"] is not None
                    and index + 1 == event["position"], "point event mismatch")
            point_lag.append(item[9] - sample)
    withheld = [r[2] for r in data["frames"] if not r[5]]
    require(withheld == ([] if events else [0]), "waiting or empty output changed")
    age = {}
    for name, lags in (("append", [s[2] for s in samples]), ("take", [s[3] for s in samples]),
                       ("pointConfirmation", point_lag)):
        if lags:
            age[name] = dict(minMillis=min(lags), maxMillis=max(lags),
                             atOrBeyondValidity=sum(t >= valid for t in lags))
    # 确认时间来自交付日志，不等于 HTTP 的发起时间或外部效果生效时间。
    durations = {"take": [s[3] - s[2] for s in samples]}
    for row in data["delivery"]:
        index, target = row[:2]
        durations.setdefault(target, []).append(row[9] - data["source"][index][2])
    delay = {name: dict(minMillis=min(times), maxMillis=max(times), count=len(times),
                        withinSecond=sum(t <= 1000 for t in times)) for name, times in durations.items()}
    require(all(row["minMillis"] >= 0 for row in delay.values()), "negative duration")
    return report, data, dict(round=data["round"], validMillis=valid, age=age, fromAppend=delay, noResult=withheld,
                              subscriptionInitial=initial, subscribedValues=len(events),
                              targets=dict(Counter(v[1] for v in data["delivery"])))


def compare(before, after):
    original, base, first = check_clocks(before)
    repeated, actual, second = check_clocks(after)
    require(repeated["replayOf"] == original["round"] and original["round"] != repeated["round"]
            and base["sourceInstance"] != actual["sourceInstance"] and base["run"] != actual["run"]
            and base["installed"] == actual["installed"], "unexpected scope or package")
    require([(v[0], v[1], v[3]) for v in base["source"]] == [(v[0], v[1], v[3]) for v in actual["source"]]
            and base["expected"] == actual["expected"] and first["validMillis"] == second["validMillis"],
            "different input")
    require(sorted((r[:3], len(r[5])) for r in base["frames"])
            == sorted((r[:3], len(r[5])) for r in actual["frames"]), "different stages")
    for target in first["targets"].keys() | second["targets"].keys():
        require([r[0] for r in base["delivery"] if r[1] == target]
                == [r[0] for r in actual["delivery"] if r[1] == target], "target order changed")
    require([r[:2] + r[-1:] for r in base["ranges"]] == [r[:2] + r[-1:] for r in actual["ranges"]],
            "different segment boundaries")
    for old, new in zip(base["timings"], actual["timings"], strict=True):
        for op in ("delivery", "register", "settle", "original", "latest"):
            key = op + "Calls"
            require(old[1].get(key, 0) == new[1].get(key, 0), "different callback count " + op)
    return dict(before=first, after=second)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("baseline", type=Path)
    parser.add_argument("replay", type=Path)
    args = parser.parse_args()
    print(json.dumps(compare(args.baseline, args.replay), indent=2))
