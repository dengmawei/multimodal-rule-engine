"""使用现有测试类路径和原始包，不改上游源码、POM 或上游编译输出。"""
from pathlib import Path
import os
import subprocess
import xml.etree.ElementTree as ET

service = Path(__file__).resolve().parents[4]
meter = service.parent / "operator-examples/meter-shift"
suite = service.parent / "worker-service/target/surefire-reports/TEST-io.gewu.platform.worker.ingress.PartitionExecutionTest.xml"
cp = ET.parse(suite).find("./properties/property[@name='java.class.path']").attrib["value"]
out = service / "target/report-transfer"
out.mkdir(exist_ok=True)
classpath = os.pathsep.join([str(out), str(service / "target/classes"), cp])
args = out / "classpath.args"
args.write_text('-cp "' + classpath.replace(chr(92), "/") + '"', encoding="utf-8")
sources = os.pathsep.join(["src/main/java", "src/test/java"])
subprocess.run(["javac", "-encoding", "UTF-8", "@" + str(args), "-d", out, "-sourcepath", sources,
                "verify/ReportAdmission.java", Path(__file__).with_name("ReportTransferProbe.java").resolve()],
               check=True, cwd=meter)
(meter / "target").mkdir(exist_ok=True)
subprocess.run(["java", "-Dfile.encoding=UTF-8", "@" + str(args),
                "io.gewu.examples.metershift.ReportTransferProbe"], check=True, cwd=meter)
