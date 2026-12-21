"""在本轮独占的回环 Redis、KRaft 和 HTTP 回执目标上复跑机组分区恢复。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from fixture import Environment, HOST, PLATFORM, check, digest, port, properties, request, secret, write
from messaging import start_broker
from partition_commit import run


def compile_probe(env):
    # 只在联验进程组装双方 classpath，生产服务不互相依赖。
    run("worker-service", "worker.ingress.PointCommitTest", "point-updates.json", os.environ)
    run("control-service", "control.application.PartitionCoordinatorTest", "dependency-tree.txt", os.environ)
    report = PLATFORM / "worker-service/target/surefire-reports/TEST-io.gewu.platform.worker.ingress.PointCommitTest.xml"
    paths = ET.parse(report).find(".//property[@name='surefire.test.class.path']").attrib["value"]
    cp = os.pathsep.join([paths, str(PLATFORM / "control-service/target/classes"), str(env.root)])
    args = write(env.root / "classes.args", '-cp "' + cp.replace("\\", "/") + '"')
    target = PLATFORM / "build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java"
    subprocess.run(["javac", "-encoding", "UTF-8", "@" + str(args), "-d", env.root,
                    Path(__file__).with_name("PointRecoveryProbe.java"),
                    Path(__file__).with_name("PointObservation.java"), target], check=True)
    return args


def start_target(env, lose_on_delivery=0):
    token, number = secret(), port()
    store = env.root / "target"
    store.mkdir()
    config = properties(env.root / "target.properties", {
        "store": store.as_posix(), "target-id": "A", "token": token, "lose-on-delivery": lose_on_delivery, "port": number})
    env.start("target", env.java + ["-cp", env.root, "io.gewu.platform.verification.ReceiptTargetProcess", config],
              number)
    return number, token


def verify_effect(env, number, token, evidence, retry=True):
    store = env.root / "target"
    effect = evidence["effectId"]
    path = "/effects/" + effect
    payload = evidence["payload"].encode()
    sha = "sha256:" + digest(payload)
    check(sha == evidence["payloadDigest"] and json.loads(payload) == {"groupId": "G1", "meanC": 35}, "payload")
    headers = {"Authorization": "Bearer " + token, "X-Gewu-Target-Id": "A",
               "X-Gewu-Effect-Digest": sha, "X-Gewu-Attempt-Id": evidence["attemptId"]}
    receipt = json.loads(request(number, path, headers=headers))
    check(receipt["effectId"] == effect and receipt["targetId"] == "A"
          and receipt["payloadDigest"] == sha and receipt["receiptId"] == evidence["receiptId"], "receipt")
    puts = (store / "put-requests.log").read_text().splitlines()
    check([line.split()[0] for line in puts] == evidence["orderedEffects"]
          and puts[-1] == effect + " " + evidence["attemptId"], "unexpected delivery order or duplicate")
    if retry:
        check(json.loads(request(number, path, "PUT", payload, headers)) == receipt, "duplicate receipt")
    check(json.loads(request(number, path, headers=headers)) == receipt, "lookup")
    check((store / "applied.log").read_text().splitlines() == evidence["orderedEffects"]
          and evidence["orderedEffects"].count(effect) == 1
          and (store / (effect + ".effect")).read_bytes() == payload, "expected one durable effect")
    evidence.update(receipt=receipt, applied=(store / "applied.log").read_text().splitlines(), putsBeforeRetry=puts)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kafka", type=Path, required=True)
    parser.add_argument("--redis", type=Path, required=True)
    args = parser.parse_args()
    args.kafka, args.redis = args.kafka.resolve(), args.redis.resolve()
    check((args.kafka / "kafka_2.13-4.1.2.jar").is_file() and args.redis.is_file(), "missing executable or libs")
    with tempfile.TemporaryDirectory(prefix="point-recovery-") as folder:
        env = Environment(Path(folder), args)
        try:
            cp = compile_probe(env)
            endpoint, cluster = start_broker(env)
            number, password = port(), secret()
            config = write(env.root / "redis.conf", f"""bind {HOST}
port {number}
save ""
appendonly no
requirepass {password}
""")
            env.start("redis", [args.redis, config.name], number)
            target, token = start_target(env)
            variables = env.env | {"COMMIT_KAFKA_PORT": endpoint.split(":")[1], "COMMIT_CLUSTER_ID": cluster,
                                   "RECEIPT_PORT": str(target), "RECEIPT_TOKEN": token,
                                   "PROJECTION_REDIS_PORT": str(number), "PROJECTION_REDIS_PASSWORD": password}
            for step in ("seed", "restart"):
                subprocess.run(env.java + ["@" + str(cp), "io.gewu.platform.worker.ingress.PointRecoveryProbe",
                                           step, folder], cwd=PLATFORM, env=variables, check=True, timeout=180)
            evidence = json.loads((env.root / "projection.json").read_text(encoding="utf-8"))
            verify_effect(env, target, token, evidence)
            result = PLATFORM / "worker-service/target/point-recovery.json"
            result.write_bytes((json.dumps(evidence, indent=2, ensure_ascii=False) + "\n").encode("utf-8"))
            print(result)
        finally:
            env.close()


if __name__ == "__main__":
    main()
