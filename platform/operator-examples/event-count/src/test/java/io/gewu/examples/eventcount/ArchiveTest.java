package io.gewu.examples.eventcount;

import io.gewu.examples.alarmmapping.AlarmEventMapping;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 规划子进程和隔离回调都从本次 ZIP 读取，禁止回退到测试类路径。 */
class ArchiveTest {
  @TempDir Path root;
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path OUTPUT = Path.of("target/packages");

  private record Material(Manifest manifest, PackageDigest digest, byte[] jar) {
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

    ResolvedNode resolve(Path root, String json, boolean negative) throws Exception {
      var config = new ConfigurationJsonCodec().canonicalize(json);
      var context = new ResolveContext(Samples.NODE, new Revision("1"), Map.of(), EventCount.CAPS);
      var request = PlanningWire.Request.discover(new Identity("discover"), digest, manifest.operatorType(),
          config, context, null);
      var discovery = plan(root, request);
      assertEquals("OK", discovery.code());
      var inputs = Samples.inputs(Samples.input());
      var result = plan(root, request.resolve(new Identity("resolve"), discovery.ports(), inputs));
      assertEquals("OK", result.code(), result.diagnostics().toString());
      assertEquals(digest, result.resolved().packageDigest());
      assertEquals(context.availableCapabilities(), result.resolved().requiredCapabilities());
      assertEquals(Set.of("PORT_DISCOVERY_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP"),
          manifest.providedCapabilities());
      assertEquals(Set.of("KEYED_STATE_V1"), manifest.requiredCapabilities());
      assertNull(SamplingChecks.nodeMismatch(manifest, result.resolved(), context.availableCapabilities()));

      if (negative) {
        var missing = new ResolveContext(context.nodeId(), context.contextRevision(), Map.of(),
            Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "EVENT_TIME_TIMER_V1", "BOUNDED_MAP_STATE_V1"));
        var rejected = plan(root, PlanningWire.Request.discover(new Identity("missing"), digest, manifest.operatorType(),
            config, missing, null).resolve(new Identity("reject"), discovery.ports(), inputs));
        assertEquals("MANAGED_COMBINATION_MISSING", rejected.code());
        assertNull(rejected.resolved());
      }
      return result.resolved();
    }

    PluginClassLoader load(Path root) throws IOException {
      Path file = Files.write(Files.createTempFile(root, "entry", ".jar"), jar);
      return new PluginClassLoader(new URL[]{file.toUri().toURL()});
    }

    OperatorFactory factory(PluginClassLoader loader) throws Exception {
      var entry = loader.loadClass(manifest.backend().factoryClass());
      assertSame(loader, entry.getClassLoader());
      return (OperatorFactory) entry.getConstructor().newInstance();
    }
  }

  @Test void planAndReplayExactPackage() throws Exception {
    var material = archive(new EventCount(), EventCount.PROFILE, "event-count", Samples.TYPE, "精确事件计数",
        "按冻结分组与生效时间统计追加动作和不同对象。等待可信进度，只发布终版，超限停止。");
    assertEquals("sha256:3907cce89b5abc3b0ff137cedf626dad7ed18e13272685cebcb087cd99fb0b08", material.digest.value());
    try (var loader = material.load(root)) {
      assertThrows(ClassNotFoundException.class, () -> loader.loadClass(AlarmEventMapping.class.getName()));
    }
    var config = material.manifest.annotations().get("gewu:example");
    for (int hours : List.of(1, 2)) {
      var json = hours == 1 ? config : Samples.twoHours(config);
      var resolved = material.resolve(root, json, hours == 1);
      new AdmissionCheck(resolved, json).verify();
      for (String source : List.of("local", "external")) {
        try (var first = material.load(root); var replacement = material.load(root)) {
          new EventCountTest().replay(resolved, material.factory(first), material.factory(replacement),
              source, hours * Samples.HOUR);
        }
      }
    }
  }

  @Test void separateAlarmMappingPackage() throws Exception {
    var mapping = archive(new AlarmEventMapping(), AlarmEventMapping.PROFILE, "alarm-event-mapping",
        "statistics.alarm-event-mapping", "机组告警事件映射",
        "核对持续告警的冻结来源与运行范围，保留机组、时间和事件身份。机组事件不提供泵标识。");
    try (var loader = mapping.load(root)) {
      assertThrows(ClassNotFoundException.class, () -> loader.loadClass(EventCount.class.getName()));
      assertEquals(AlarmEventMapping.class.getName(), mapping.factory(loader).getClass().getName());
    }
  }

  private static Material archive(PortDescriber entry, ManagedProfile profile, String id, String type,
                                  String name, String summary) throws IOException {
    var manifest = JSON.createObjectNode().put("packageFormatVersion", "1.1-candidate")
        .put("packageId", id).put("packageVersion", "1.0.0").put("operatorType", type)
        .put("displayName", name).put("description", summary)
        .put("definition", "definition.json").put("configSchema", "schemas/config.schema.json");
    manifest.putObject("compatibility").put("backendSdkMajor", 1).put("frontendBridgeMajor", 1)
        .put("javaRelease", 17).put("contractProfile", "wp01-candidate-1");
    manifest.putArray("providedCapabilities").add("PORT_DISCOVERY_V1").add(profile.capability());
    manifest.putArray("requiredCapabilities").add("KEYED_STATE_V1");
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
    var packageDir = classes.resolve(entry.getClass().getPackageName().replace('.', '/'));
    try (var paths = Files.list(packageDir)) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        var fileName = path.getFileName().toString();
        if (fileName.endsWith(".class"))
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
