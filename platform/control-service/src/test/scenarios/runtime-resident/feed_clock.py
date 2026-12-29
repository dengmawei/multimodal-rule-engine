"""独立于服务和 Kafka 的冻结计划时钟。"""
import time


def stamp():
    return [time.time_ns() // 1_000_000, time.monotonic_ns()]


def verify(origin, previous, now):
    if any(a < b for a, b in zip(now, previous, strict=True)):
        raise ValueError("clock reversed")
    if abs((now[0] - origin[0]) * 1_000_000 - (now[1] - origin[1])) > 100_000_000:
        raise ValueError("clock drift")


def wait_until(facts, previous, row):
    origin = facts["originClock"]
    while True:
        now = stamp()
        try:
            verify(origin, previous, now)
        except ValueError as error:
            facts["feedRejected"] = dict(index=row["index"], previous=previous, now=now, reason=str(error))
            raise
        remaining = max(row["tick"] - now[1], (row["due"] - now[0]) * 1_000_000)
        if remaining <= 0:
            row.update(sentMillis=now[0], sentNs=now[1])
            return now
        previous = now
        time.sleep(min(remaining / 1e9, .25))


def check_send(origin, previous, row, delay, append):
    now = [row["sentMillis"], row["sentNs"]]
    verify(origin, previous, now)
    if not (origin[0] + delay == row["due"] <= now[0] <= append
            and origin[1] + delay * 1_000_000 == row["tick"] <= now[1]):
        raise ValueError("schedule or append mismatch")
    return now
