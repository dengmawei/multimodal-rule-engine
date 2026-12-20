package io.gewu.examples.temperature;

import static io.gewu.examples.temperature.TemperaturePorts.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.*;
import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 构建上传材料。每个 JAR 仅含自身入口与公共声明，固定顺序、时间和编码以便独立复核摘要。 */
class PackageArchivesTest {
  private static final Path OUTPUT = Path.of("target/packages");

  @Test void buildVersionedPackages() throws Exception {
    Files.createDirectories(OUTPUT);
    build("input", "point-input", "数据输入", PointSource.class, new PointSource.Planner(), "1.0.0");
    build("associate", "member-association", "成员关联", MemberAssociation.class, new MemberAssociation.Planner(), "1.0.0");
    build("mean", "set-mean", "集合均值", SetMean.class, new SetMean.Planner(), "1.0.0");
    build("output", "result-output", "结果输出", ResultSink.class, new ResultSink.Planner(), "1.0.0");
    build("mean", "set-mean", "集合均值（逐泵等权）", SetMean.class, new SetMean.Planner(), "1.0.1");
  }

  private void build(String role, String id, String title, Class<?> entry, TemperaturePlanner planner,
      String version) throws Exception {
    String required = role.equals("associate") ? "[\"KEYED_STATE_V1\"]" : "[]";
    String manifest = """
        {"packageFormatVersion":"1.1-candidate","packageId":"%s","packageVersion":"%s",
         "operatorType":"%s","displayName":"%s","definition":"definition.json","configSchema":"schemas/config.schema.json",
         "compatibility":{"backendSdkMajor":1,"frontendBridgeMajor":1,"javaRelease":17,"contractProfile":"wp01-candidate-1"},
         "requiredCapabilities":%s,"providedCapabilities":[],
         "backend":{"mode":"java-plugin","entryJar":"backend/operator.jar","plannerClass":"%s$Planner","factoryClass":"%s$Factory"},
         "frontend":{"mode":"iframe","entry":"frontend/index.html","previewContextProfile":"PACKAGE_PREVIEW_V1",
                     "requestedCapabilities":["config.validate"]}}
        """.formatted(id, version, planner.type, title, required, entry.getName(), entry.getName());
    // 展示信息由同一端口声明导出。示例不提供访问权限，也不会成为配置默认值。
    var json = JsonMapper.builder().build();
    var root = (ObjectNode) json.readTree(manifest);
    var ports = json.createArrayNode();
    for (var port : PORTS.get(role).ports())
      ports.addObject().put("portId", port.portId()).put("direction", port.direction().name())
          .put("description", port.requirement().acceptedKinds().iterator().next());
    String description = switch (role) {
      case "input" -> "从授权流选择驱动端温度，按冻结快照将设备读数映射到泵。";
      case "associate" -> "每台泵保留最近采样。两台泵均在 15 秒内有效才输出集合。";
      case "mean" -> "对完整集合逐泵等权求算术均值，单位为 ℃。";
      case "output" -> "每个均值按规则版本和目标绑定修订交付，由宿主核对回执。";
      default -> throw new IllegalArgumentException(role);
    };
    root.put("description", description);
    root.putObject("annotations").put("gewu:applicability", description)
        .put("gewu:ports", ports.toString())
        .put("gewu:example", json.readTree(Files.readString(Path.of("package/examples.json"))).get(role).toString());
    manifest = root.toString();
    assertEquals(version, new ManifestJsonCodec().read(manifest).packageVersion());
    var definition = new PlanningDefinitionCodec().write(planner.type, title,
        new PlanningDefinitionCodec.Definition(PORTS.get(role), OUTPUTS.get(role)));
    var entries = new TreeMap<String, byte[]>();
    entries.put("manifest.json", manifest.getBytes(UTF_8));
    entries.put("definition.json", definition.getBytes(UTF_8));
    entries.put("schemas/config.schema.json", normalized(Path.of("package", id + ".json")));
    entries.put("backend/operator.jar", jar(entry));
    var frontend = Path.of("../group-temperature-alarm/frontend");
    var html = Files.readString(frontend.resolve("index.html")).replace("{title}", title)
        .replace("{summary}", "使用工作台已授权的参数和资源修订。").replace("{fields}", "").replace("{apply}", "");
    entries.put("frontend/index.html", html.replace("\r\n","\n").getBytes(UTF_8));
    for (String file : List.of("bridge.js", "config.css")) entries.put("frontend/" + file, normalized(frontend.resolve(file)));
    var bytes = zip(entries);
    var name = id + "-" + version + ".zip";
    Files.write(OUTPUT.resolve(name), bytes);
    Files.writeString(OUTPUT.resolve(name + ".digest"), PackageDigest.ofBytes(bytes).value() + "\n");
  }

  private static byte[] normalized(Path file) throws IOException {
    return Files.readString(file).replace("\r\n", "\n").getBytes(UTF_8);
  }

  private static byte[] jar(Class<?> entry) throws IOException {
    var classes = Path.of("target/classes");
    var files = new TreeMap<String, byte[]>();
    var included = Set.of("TemperaturePorts", "TemperaturePlanner", entry.getSimpleName());
    try (var paths = Files.walk(classes)) {
      for (var file : paths.filter(Files::isRegularFile).toList()) {
        var name = file.getFileName().toString();
        if (name.endsWith(".class") && included.contains(name.split("[.$]")[0]))
          files.put(classes.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
      }
    }
    return zip(files);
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
