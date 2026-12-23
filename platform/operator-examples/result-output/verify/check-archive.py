"""从同一工作区的包服务专项测试复用依赖。仅运行本地自建包的静态与规划检查。"""
import subprocess
from pathlib import Path
from xml.etree import ElementTree

root = Path(__file__).resolve().parents[3]
module = root / "operator-examples/result-output"
reports = root / "package-service/target/surefire-reports"
report = reports / "TEST-io.gewu.platform.packages.validation.ControlledEntryValidationTest.xml"
suite = ElementTree.parse(report)
classpath = suite.find(".//property[@name='surefire.test.class.path']").attrib["value"]
args = module / "target/planning.args"
args.write_text('-classpath "' + classpath.replace("\\", "/") + '"', encoding="utf-8")
subprocess.run(["java", "-Dfile.encoding=UTF-8", "@" + str(args),
                str(module / "verify/OutputArchiveCheck.java")], cwd=root, check=True)
