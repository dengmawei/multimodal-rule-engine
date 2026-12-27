package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;
import tools.jackson.databind.json.JsonMapper;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 独立包只收本入口及其依赖。规划子进程和隔离回调都从本次 ZIP 读取，禁止回退到测试类路径。 */
final class Packages {
  static final String EVENT = "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE";
  static final String CLOCK = "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE";
  static final Set<String> CAPS = Set.of(EVENT, CLOCK, "PORT_DISCOVERY_V1", "KEYED_STATE_V1");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path OUTPUT = Path.of("target/packages");

  record Material(Manifest manifest, PackageDigest digest, byte[] jar) {
    PlanningWire.Response plan(Path root, PlanningWire.Request request) throws Exception {
      Path dir = Files.createTempDirectory(root, "plan");
      Files.write(dir.resolve("plugin.jar"), jar);
      var process = PlanningProcess.currentExplodedOrPlainJars();
      var staged = new VerificationRequest(request.attemptId(), new Identity("test"), digest,
          process.sdkDigest(), PackageDigest.ofBytes("wp01-entry-1".getBytes(UTF_8)),
          manifest.backend().plannerClass(), manifest.backend().factoryClass(),
          List.of(new VerificationRequest.Jar("plugin.jar", PackageDigest.ofBytes(jar), jar.length)));
      return process.run(dir, staged, request, Duration.ofSeconds(20));
    }


    PluginClassLoader load(Path root) throws IOException {
      Path file = Files.write(Files.createTempFile(root, "entry", ".jar"), jar);
      return new PluginClassLoader(new URL[]{file.toUri().toURL()});
    }

    OperatorFactory factory(PluginClassLoader loader) throws Exception {
      var cls = loader.loadClass(manifest.backend().factoryClass());
      assertSame(loader, cls.getClassLoader());
      return (OperatorFactory) cls.getConstructor().newInstance();
    }
  }

  static Material archive(boolean group) throws IOException {
    WindowPlan entry = group ? new SameWindow() : new WindowStatistics();
    String id = group ? "same-window" : "window-statistics";
    String name = group ? "同窗关联" : "窗口统计";
    String summary = group ? "按冻结成员、同一窗口和共同截至关联，按合格成员等权平均。"
        : "按对象统计有效样本或前值保持时间均值，默认只输出完整观测窗的终值。";
    return archive(entry, id, name, summary, false);
  }

  static Material readings() throws IOException {
    return archive(new WindowReading(), "window-reading", "每泵温度读数", "读取带原有效截止的摄氏温度。", true);
  }

  private static Material archive(PortDescriber entry, String id, String name, String summary, boolean source)
      throws IOException {
    String type = "gewu.industrial." + id;
    var manifest = JSON.createObjectNode().put("packageFormatVersion", "1.1-candidate")
        .put("packageId", id).put("packageVersion", "1.0.0").put("operatorType", type)
        .put("displayName", name).put("description", summary)
        .put("definition", "definition.json").put("configSchema", "schemas/config.schema.json");
    manifest.putObject("compatibility").put("backendSdkMajor", 1).put("frontendBridgeMajor", 1)
        .put("javaRelease", 17).put("contractProfile", "wp01-candidate-1");
    var provided = manifest.putArray("providedCapabilities").add("PORT_DISCOVERY_V1");
    var required = manifest.putArray("requiredCapabilities");
    if (!source) {
      provided.add(EVENT).add(CLOCK);
      required.add("KEYED_STATE_V1");
    }
    manifest.putObject("backend").put("mode", "java-plugin").put("entryJar", "backend/operator.jar")
        .put("plannerClass", entry.getClass().getName()).put("factoryClass", entry.getClass().getName());
    manifest.putObject("frontend").put("mode", "iframe").put("entry", "frontend/index.html")
        .put("previewContextProfile", "PACKAGE_PREVIEW_V1").putArray("requestedCapabilities").add("config.validate");
    var config = new ConfigurationJsonCodec().canonicalize(Files.readString(Path.of("package", id + ".example.json")));
    var ports = JSON.createArrayNode();
    for (var port : entry.describePorts(new ConfigView(config.value())).ports())
      ports.addObject().put("portId", port.portId()).put("direction", port.direction().name())
          .put("description", port.portId());
    manifest.putObject("annotations").put("gewu:applicability", summary)
        .put("gewu:ports", ports.toString()).put("gewu:example", config.json());

    var files = new TreeMap<String, byte[]>();
    files.put("manifest.json", manifest.toString().getBytes(UTF_8));
    files.put("definition.json", JSON.createObjectNode().put("operatorType", type).toString().getBytes(UTF_8));
    files.put("schemas/config.schema.json", normalized(Path.of("package", id + ".schema.json")));
    var frontend = Path.of("../group-temperature-alarm/frontend");
    var html = Files.readString(frontend.resolve("index.html")).replace("{title}", name)
        .replace("{summary}", summary).replace("{fields}", "").replace("{apply}", "");
    files.put("frontend/index.html", html.replace("\r\n", "\n").getBytes(UTF_8));
    for (String file : List.of("bridge.js", "config.css")) files.put("frontend/" + file, normalized(frontend.resolve(file)));

    var classes = Path.of("target/classes");
    var jar = new TreeMap<String, byte[]>();
    try (var paths = Files.walk(classes)) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        var fileName = path.getFileName().toString();
        var owner = fileName.split("[.$]")[0];
        if (fileName.endsWith(".class") && (Set.of("WindowPlan", "WindowSpec", entry.getClass().getSimpleName()).contains(owner)))
          jar.put(classes.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
      }
    }
    files.put("backend/operator.jar", zip(jar));
    Files.createDirectories(OUTPUT);
    var file = Files.write(OUTPUT.resolve(id + "-1.0.0.zip"), zip(files));
    var digest = PackageDigest.ofBytes(Files.readAllBytes(file));
    Files.writeString(OUTPUT.resolve(file.getFileName() + ".digest"), digest.value() + "\n");
    try (var archive = new ZipFile(file.toFile())) {
      var descriptor = new ManifestJsonCodec().read(new String(
          archive.getInputStream(archive.getEntry("manifest.json")).readAllBytes(), UTF_8));
      return new Material(descriptor, digest, archive.getInputStream(archive.getEntry("backend/operator.jar")).readAllBytes());
    }
  }

  private static byte[] normalized(Path path) throws IOException {
    return Files.readString(path).replace("\r\n", "\n").getBytes(UTF_8);
  }

  private static byte[] zip(Map<String, byte[]> files) throws IOException {
    var buffer = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(buffer)) {
      for (var file : files.entrySet()) {
        var entry = new ZipEntry(file.getKey());
        entry.setTimeLocal(LocalDateTime.of(2026, 1, 1, 0, 0));
        zip.putNextEntry(entry);
        zip.write(file.getValue());
        zip.closeEntry();
      }
    }
    return buffer.toByteArray();
  }
}
