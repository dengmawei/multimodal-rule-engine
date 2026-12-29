package io.gewu.examples.alarm;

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
public final class Archives {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path OUTPUT = Path.of("target/packages");

  public record Material(Manifest manifest, PackageDigest digest, byte[] jar) {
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

    public ResolvedNode resolve(Path root, EventContract input, String document, Set<String> capabilities)
        throws Exception {
      var config = new ConfigurationJsonCodec().canonicalize(document);
      var context = new ResolveContext(new Identity(manifest.packageId()), new Revision("1"), Map.of(), capabilities);
      var request = PlanningWire.Request.discover(new Identity("discover"), digest, manifest.operatorType(),
          config, context, null);
      var discovery = plan(root, request);
      assertEquals("OK", discovery.code(), discovery::toString);
      var result = plan(root, request.resolve(new Identity("resolve"), discovery.ports(), Samples.inputs(input)));
      assertEquals("OK", result.code(), result::toString);
      assertEquals(digest, result.resolved().packageDigest());
      assertEquals(capabilities, result.resolved().requiredCapabilities());
      assertNull(SamplingChecks.nodeMismatch(manifest, result.resolved(), capabilities));
      return result.resolved();
    }

    public PluginClassLoader load(Path root) throws IOException {
      Path file = Files.write(Files.createTempFile(root, "entry", ".jar"), jar);
      return new PluginClassLoader(new URL[]{file.toUri().toURL()});
    }

    public OperatorFactory factory(PluginClassLoader loader) throws Exception {
      var entry = loader.loadClass(manifest.backend().factoryClass());
      assertSame(loader, entry.getClassLoader());
      return (OperatorFactory) entry.getConstructor().newInstance();
    }
  }

  public static Material build() throws IOException {
    return build(false);
  }

  public static Material snapshot() throws IOException {
    return build(true);
  }

  private static Material build(boolean snapshot) throws IOException {
    PortDescriber entry = snapshot ? new GroupSnapshot() : new SustainedAlarm();
    String type = "alarm.sustained", id = "sustained-alarm", name = "持续告警";
    String summary = "按对象和告警定义独立计时，完整判断流驱动触发与恢复。";
    if (snapshot) {
      id = "group-temperature-snapshot";
      type = "gewu.industrial." + id;
      name = "机组温度快照";
      summary = "按冻结成员读取完整温度快照。缺员时均值不可用。";
    }
    var manifest = JSON.createObjectNode().put("packageFormatVersion", "1.1-candidate")
        .put("packageId", id).put("packageVersion", "1.0.0").put("operatorType", type)
        .put("displayName", name).put("description", summary)
        .put("definition", "definition.json").put("configSchema", "schemas/config.schema.json");
    manifest.putObject("compatibility").put("backendSdkMajor", 1).put("frontendBridgeMajor", 1)
        .put("javaRelease", 17).put("contractProfile", "wp01-candidate-1");
    var provided = manifest.putArray("providedCapabilities").add("PORT_DISCOVERY_V1");
    if (!snapshot) provided.add("MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE").add("MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE");
    var required = manifest.putArray("requiredCapabilities");
    if (!snapshot) required.add("KEYED_STATE_V1");
    manifest.putObject("backend").put("mode", "java-plugin").put("entryJar", "backend/operator.jar")
        .put("plannerClass", entry.getClass().getName()).put("factoryClass", entry.getClass().getName());
    manifest.putObject("frontend").put("mode", "iframe").put("entry", "frontend/index.html")
        .put("previewContextProfile", "PACKAGE_PREVIEW_V1").putArray("requestedCapabilities").add("config.validate");
    var config = new ConfigurationJsonCodec().canonicalize(
        snapshot ? "{}" : Files.readString(Path.of("package", "example.json")));
    var ports = JSON.createArrayNode();
    for (var port : entry.describePorts(new ConfigView(config.value())).ports())
      ports.addObject().put("portId", port.portId()).put("direction", port.direction().name())
          .put("description", port.portId());
    manifest.putObject("annotations").put("gewu:applicability", summary)
        .put("gewu:ports", ports.toString()).put("gewu:example", config.json());

    var files = new TreeMap<String, byte[]>();
    files.put("manifest.json", manifest.toString().getBytes(UTF_8));
    files.put("definition.json", JSON.createObjectNode().put("operatorType", type).toString().getBytes(UTF_8));
    files.put("schemas/config.schema.json", normalized(
        Path.of("package", snapshot ? "group-snapshot.schema.json" : "schema.json")));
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
        if (fileName.endsWith(".class") && snapshot == fileName.startsWith("GroupSnapshot"))
          jar.put(classes.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
      }
    }
    files.put("backend/operator.jar", zip(jar));
    Files.createDirectories(OUTPUT);
    var file = Files.write(OUTPUT.resolve(id + "-1.0.0.zip"), zip(files));
    var digest = PackageDigest.ofBytes(Files.readAllBytes(file));
    Files.writeString(OUTPUT.resolve(file.getFileName() + ".digest"), digest.value() + "\n");
    return read(file);
  }

  public static Material read(Path file) throws IOException {
    var digest = PackageDigest.ofBytes(Files.readAllBytes(file));
    assertEquals(digest.value(), Files.readString(Path.of(file + ".digest")).strip());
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
