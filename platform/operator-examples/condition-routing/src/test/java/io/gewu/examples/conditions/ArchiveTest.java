package io.gewu.examples.conditions;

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

/** 独立包只收本入口及其依赖。规划子进程和隔离回调都从本次 ZIP 读取，禁止回退到测试类路径。 */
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

    ResolvedNode resolve(Path root, EventContract input, boolean negative) throws Exception {
      var config = new ConfigurationJsonCodec().canonicalize(manifest.annotations().get("gewu:example"));
      var context = new ResolveContext(new Identity(manifest.packageId()), new Revision("1"), Map.of(),
          Set.of("PORT_DISCOVERY_V1", "STAGE_EXCHANGE_TIME_V1"));
      var request = PlanningWire.Request.discover(new Identity("discover"), digest, manifest.operatorType(),
          config, context, null);
      var discovery = plan(root, request);
      assertEquals("OK", discovery.code());
      var result = plan(root, request.resolve(new Identity("resolve"), discovery.ports(), ConditionTest.inputs(input)));
      assertEquals("OK", result.code());
      assertEquals(digest, result.resolved().packageDigest());
      assertEquals(context.availableCapabilities(), result.resolved().requiredCapabilities());
      assertEquals(Set.of("PORT_DISCOVERY_V1"), manifest.providedCapabilities());
      assertEquals(Set.of("STAGE_EXCHANGE_TIME_V1"), manifest.requiredCapabilities());
      assertTrue(result.resolved().stateDescriptors().isEmpty());
      assertNull(SamplingChecks.nodeMismatch(manifest, result.resolved(), context.availableCapabilities()));

      if (negative) {
        var missing = new ResolveContext(context.nodeId(), context.contextRevision(), Map.of(),
            Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "EVENT_TIME_TIMER_V1"));
        var rejected = plan(root, PlanningWire.Request.discover(new Identity("missing"), digest, manifest.operatorType(),
            config, missing, null).resolve(new Identity("reject"), discovery.ports(), ConditionTest.inputs(input)));
        assertEquals("PLANNING_CAPABILITY_MISSING", rejected.code());
        assertNull(rejected.resolved());
      }
      return result.resolved();
    }

    PluginClassLoader load(Path root) throws IOException {
      Path file = Files.write(Files.createTempFile(root, "entry", ".jar"), jar);
      return new PluginClassLoader(new URL[]{file.toUri().toURL()});
    }

    Operator create(PluginClassLoader loader, ResolvedNode node) throws Exception {
      var entry = loader.loadClass(manifest.backend().factoryClass());
      assertSame(loader, entry.getClassLoader());
      return ((OperatorFactory) entry.getConstructor().newInstance()).create(node, null);
    }
  }

  @Test void planAndReplayExactPackages() throws Exception {
    var condition = archive(new NamedCondition(), "named-condition", "condition.evaluate", "条件判断",
        "每次输入均输出所有判断。持续告警需要从 out 直接接入完整变化。", Set.of("NamedCondition", "Predicate"));
    var route = archive(new ConditionRoute(), "condition-route", "condition.route", "条件分流",
        "成立、不成立和未知分别输出。任一分支均缺少其他变化，不能单接持续告警。", Set.of("ConditionRoute"));
    var main = condition.resolve(root, ConditionTest.snapshot("Cel"), true);
    var side = route.resolve(root, main.outputContracts().get("out"), false);
    ConditionTest.assertWiring(main, side);

    // 换加载器模拟无状态包重开，冻结输入重演结果必须一致，外部去重归宿主。
    List<OutputRecord> previous = null;
    for (int attempt = 0; attempt < 2; attempt++) {
      try (var first = condition.load(root); var second = route.load(root)) {
        assertThrows(ClassNotFoundException.class, () -> first.loadClass(route.manifest.backend().factoryClass()));
        assertThrows(ClassNotFoundException.class, () -> second.loadClass(condition.manifest.backend().factoryClass()));
        var actual = ConditionTest.boundaries(condition.create(first, main), route.create(second, side), main, side);
        if (previous != null) assertEquals(previous, actual);
        previous = actual;
      }
    }
  }

  private static Material archive(ConditionPlan entry, String id, String type, String name, String summary,
      Set<String> included) throws IOException {
    var manifest = JSON.createObjectNode().put("packageFormatVersion", "1.1-candidate")
        .put("packageId", id).put("packageVersion", "1.0.0").put("operatorType", type)
        .put("displayName", name).put("description", summary)
        .put("definition", "definition.json").put("configSchema", "schemas/config.schema.json");
    manifest.putObject("compatibility").put("backendSdkMajor", 1).put("frontendBridgeMajor", 1)
        .put("javaRelease", 17).put("contractProfile", "wp01-candidate-1");
    manifest.putArray("providedCapabilities").add("PORT_DISCOVERY_V1");
    manifest.putArray("requiredCapabilities").add("STAGE_EXCHANGE_TIME_V1");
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
        if (fileName.endsWith(".class") && (owner.equals("ConditionPlan") || included.contains(owner)))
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
