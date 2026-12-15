package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 真实 Chrome 和独立 Nginx。每轮只保存脱敏阶段证据，凭据文件进程结束即删除。 */
final class TimeObservationBrowser implements AutoCloseable {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final String nginxBinary;
  private final Path root;
  private final Path evidence;
  private final Path prefix;
  private final Process nginx;
  private final String origin;
  private final Map<String, Object> access;
  private boolean sawUnconfirmed;

  TimeObservationBrowser(HttpClient http, Path root, Path evidence, String workbench, String packages, String control,
      B1InstallationScenario business, B1InstallationScenario peer, String observer) throws Exception {
    this(http, root, evidence, workbench, packages, control, business,
        Map.of("observerToken", observer, "peerSpace", peer.space(), "peerToken", peer.userToken()));
  }

  TimeObservationBrowser(HttpClient http, Path root, Path evidence, String workbench, String packages, String control,
      B1InstallationScenario business) throws Exception {
    this(http, root, evidence, workbench, packages, control, business, Map.of());
  }

  private TimeObservationBrowser(HttpClient http, Path root, Path evidence, String workbench, String packages, String control,
      B1InstallationScenario business, Map<String, Object> additionalAccess) throws Exception {
    this.root = root;
    this.evidence = evidence;
    nginxBinary = System.getProperty("t09.nginx");
    prefix = Files.createDirectory(root.resolve("observation-nginx"));
    int management = PreviewApplicationsIT.port();
    int plugin = PreviewApplicationsIT.port();
    assertNotEquals(management, plugin);
    origin = "http://localhost:" + management;
    nginx = new CatalogLifecycleNginxIT().startNginx(nginxBinary, prefix, management, plugin,
        URI.create(workbench).getPort(), URI.create(packages).getPort(), "http://127.0.0.1:" + plugin,
        URI.create(control).getPort());
    PreviewApplicationsIT.awaitHttp(http, origin, nginx);
    var accessSettings = new LinkedHashMap<String, Object>(additionalAccess);
    accessSettings.put("origin", origin);
    accessSettings.put("space", business.space());
    accessSettings.put("userToken", business.userToken());
    access = Map.copyOf(accessSettings);
  }

  JsonNode witness(String phase, Map<String, ?> values) throws Exception {
    var settings = new LinkedHashMap<String, Object>(access);
    settings.putAll(values);
    settings.put("phase", phase);
    var scenarioEvidence = evidence.resolve("view-" + phase + ".json");
    var failure = root.resolve("view-" + phase + "-private.log");
    settings.put("evidenceFile", scenarioEvidence.toString());
    settings.put("privateFailureFile", failure.toString());
    if ("completed".equals(phase)) settings.put("screenshot", evidence.resolve("time-run-report.png").toString());
    if (phase.startsWith("continuous-") || "industrial-template".equals(phase)) {
      settings.put("screenshot", evidence.resolve("view-" + phase + ".png").toString());
    }
    var config = Files.writeString(root.resolve("time-observation-private.json"), JSON.writeValueAsString(settings));
    var ui = Path.of(System.getProperty("t04.ui-root"));
    var process = new ProcessBuilder(System.getProperty("t07.node"), ui.resolve("tests/acceptance/time-run-nginx-runner.mjs").toString(),
        config.toString()).directory(ui.toFile()).redirectErrorStream(true)
        .redirectOutput(evidence.resolve("view-" + phase + "-runner.log").toFile()).start();
    try {
      assertTrue(process.waitFor(100, TimeUnit.SECONDS), "浏览器验收超时 " + phase);
      assertEquals(0, process.exitValue(), "浏览器验收失败 " + phase + "，见 " + failure);
      var result = JSON.readTree(Files.readString(scenarioEvidence));
      assertTrue(result.required("complete").asBoolean());
      return result;
    } finally {
      PreviewApplicationsIT.stop(process);
      Files.deleteIfExists(config);
    }
  }

  void witnessUnconfirmed(String operation) throws Exception {
    if (sawUnconfirmed) return;
    witness("awaiting-r", Map.of("operation", operation));
    sawUnconfirmed = true;
  }

  @Override public void close() throws Exception {
    CatalogLifecycleNginxIT.stopNginx(nginx, nginxBinary, prefix, root);
  }
}
