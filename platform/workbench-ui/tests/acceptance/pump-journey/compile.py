"""在 platform 下运行，只编译联验探针。依赖前一步 Maven 的测试类和本机类路径。"""
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[4]
src = Path(__file__).resolve().parent
out = root / "target" / "journey-classes"
out.mkdir(parents=True, exist_ok=True)
paths = [str(out), str(root / "asset-service/target/classes")]


def classpath(module, case):
    report, = (module / "target/surefire-reports").glob("TEST-*." + case + ".xml")
    suite = ET.parse(report)
    if int(suite.getroot().get("tests")) < 1 or any(suite.findall(".//" + tag) for tag in ("error", "failure", "skipped")):
        raise RuntimeError(f"需先运行通过 {case}")
    cp = suite.find(".//property[@name='java.class.path']").get("value")
    return cp.split(os.pathsep)


for module, case in [("field-calculation", "FieldPipelineIT"), ("member-aggregation", "MemberPipelineIT")]:
    paths.extend(classpath(root / "operator-examples" / module, case))

# SchedulerKafka 依赖 Worker 的测试工具等待主题分区就绪。仅补齐实际解析的两项测试依赖，不替换算子包类路径。
worker = classpath(root / "worker-service", "HttpDeliveryTest")
for artifact in ("awaitility", "hamcrest"):
    jar, = (entry for entry in worker if Path(entry).name.startswith(artifact + "-") and entry.endswith(".jar"))
    paths.append(jar)

cp = os.pathsep.join(dict.fromkeys(paths)).replace("\\", "/")
args = out / "classpath.args"
args.write_text(f'-cp "{cp}"\n', encoding="utf-8")
# 其他 Maven 测试配置可能清理 field-pipeline 的专用测试类，探针独立编译所用夹具。
fixture = root / "operator-examples/field-calculation/src/test/java/io/gewu/platform/worker/host/FieldPipelineFixture.java"
subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "@" + str(args),
                "-d", out, fixture, src / "PumpOperators.java", src / "PumpJourney.java",
                src / "PressureSubscriptions.java"], check=True)
