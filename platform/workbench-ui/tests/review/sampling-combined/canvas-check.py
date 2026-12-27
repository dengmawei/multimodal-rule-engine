"""复用当前工作区的 Surefire 依赖与服务类，仅在临时目录编译原画布联验夹具。"""
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ui = Path(__file__).resolve().parents[3]
service = ui.parent / "workbench-service"
tests = ui / "tests/acceptance/isolated-trial"
package = "io.gewu.platform.workbench.preview.trial"
source = service / "src/test/java" / package.replace(".", "/") / "WindowFormTrialIT.java"
report, = (service / "target/surefire-reports").glob("TEST-*.SamplingPublicationTest.xml")
cp = ET.parse(report).find("./properties/property[@name='java.class.path']").get("value")
engine, = [p for p in cp.split(os.pathsep) if Path(p).name.startswith("junit-platform-engine-")]
launcher = Path(engine.replace("junit-platform-engine", "junit-platform-launcher"))
if not launcher.is_file() or not (service / "target/test-classes").samefile(cp.split(os.pathsep)[0]):
    raise RuntimeError("需要本工作区本轮打包的测试类与同版 JUnit Launcher")

lab = Path(tempfile.mkdtemp(prefix="canvas-", dir=ui / "node_modules"))
print(lab.name, flush=True)
# 与 canvas.ps1 一致，只开放原测试类的两个包内夹具。生产类与断言均沿用本次构建。
fixture = source.read_text(encoding="utf8")
for signature in ("private static final class Host", "private static TrialCatalog.Bundle bundle"):
    if fixture.count(signature) != 1:
        raise RuntimeError("上游夹具已变化")
    fixture = fixture.replace(signature, signature.removeprefix("private "))
(lab / source.name).write_text(fixture, encoding="utf8")
(lab / "Check.java").write_text("""
import org.junit.platform.launcher.core.*;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

public class Check {
  public static void main(String[] args) {
    var listener = new SummaryGeneratingListener();
    var request = LauncherDiscoveryRequestBuilder.request().selectors(selectClass(args[0])).build();
    LauncherFactory.create().execute(request, listener);
    var summary = listener.getSummary();
    var out = new java.io.PrintWriter(System.out, true);
    summary.printTo(out);
    summary.printFailuresTo(out);
    if (summary.getTestsFoundCount() != 3 || summary.getTestsSucceededCount() != 3
        || summary.getTotalFailureCount() != 0) System.exit(1);
  }
}
""", encoding="utf8")
classes = os.pathsep.join([str(lab), cp, str(launcher)])
subprocess.run(["javac", "-encoding", "UTF-8", "-cp", classes, "-d", lab, lab / source.name,
                tests / "CanvasTrialIT.java", lab / "Check.java"], cwd=service, check=True)
env = dict(os.environ, TRIAL_UI=str(ui), TRIAL_PANELS="true", CANVAS_RUN=str(lab),
           TRIAL_NGINX=str(Path(os.environ["NGINX"]).resolve(strict=True)))
subprocess.run(["java", "-Dscenario.archives=true", "-cp", classes, "Check", package + ".CanvasTrialIT"],
               cwd=service, env=env, check=True)
subprocess.run(["node", tests / "verify-canvas.mjs", lab, "--panels"], cwd=ui, check=True)
