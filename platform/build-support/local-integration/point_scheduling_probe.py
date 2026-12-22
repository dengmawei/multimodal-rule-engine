"""在同一协调器上复放两种调度器，保留两个回环 HTTP 目标的请求记录。"""
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

PLATFORM = Path(__file__).resolve().parents[2]
BASE = "c212a9482c0f002c477b5296e0e5bbd645b948e6"
SOURCE = "platform/control-service/src/main/java/io/gewu/platform/control/application/PointDelivery.java"


def probe():
    report = PLATFORM / "control-service/target/surefire-reports/TEST-io.gewu.platform.control.application.PointRuleTest.xml"
    cp = ET.parse(report).find(".//property[@name='surefire.test.class.path']").attrib["value"]
    old = subprocess.check_output(["git", "show", BASE + ":" + SOURCE], cwd=PLATFORM).decode()
    with tempfile.TemporaryDirectory(prefix="point-schedule-") as folder:
        root = Path(folder)
        args = root / "probe.args"
        args.write_text('-cp "' + cp.replace(chr(92), "/") + ';' + root.as_posix() + '"', encoding="utf-8")
        baseline = root / "BaselineDelivery.java"
        baseline.write_text(old.replace("PointDelivery", "BaselineDelivery"), encoding="utf-8")
        subprocess.run(["javac", "-encoding", "UTF-8", "@" + str(args), "-d", root, baseline,
                        Path(__file__).with_name("PointSchedulingProbe.java")], check=True)
        subprocess.run(["java", "@" + str(args), "io.gewu.platform.control.application.PointSchedulingProbe"],
                       check=True, timeout=100)


if __name__ == "__main__":
    probe()
