package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;
import tools.jackson.databind.json.JsonMapper;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 从本轮编译结果按白名单装包。固定条目顺序和时间，避免把另一个节点或宿主依赖塞入包内。 */
final class PackageTestSupport {
  static final JsonMapper JSON = new JsonMapper();
  static final String TOKEN = "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP";
  static final Path FRONTEND = Path.of("../group-temperature-alarm/frontend");
  static final String PREFIX = "io.gewu.examples.change.";

  static Path assemble(boolean meter) throws IOException {
    return assemble(meter, false);
  }

  static Path assembleSource() throws IOException {
    return assemble(false, true);
  }

  private static Path assemble(boolean meter, boolean source) throws IOException {
    String slug = source ? "counter-source" : meter ? "meter-delta" : "time-change";
    String entry = source ? "CounterSource" : meter ? "MeterDelta" : "TimeChange";
    String title = source ? "表底原件" : meter ? "表计差值" : "时序变化";
    String summary = source ? "核对授权来源、原采样和表计连续性凭据，不接受外部连接参数。" : meter ? "仅接累计表底。核对方向和倍率责任，回绕须有成对依据，缺口保留未知。"
        : "只比较同字段相邻实测，按实际间隔计算带符号差值和每分钟变化速率。";
    String type = "gewu.industrial." + slug;
    String manifest = """
        {
          "packageFormatVersion":"1.1-candidate","packageId":"gewu-%s","packageVersion":"1.0.0",
          "operatorType":"%s","displayName":"%s","definition":"definition.json",
          "configSchema":"schemas/config.schema.json",
          "compatibility":{"backendSdkMajor":1,"frontendBridgeMajor":1,"javaRelease":17,
                           "contractProfile":"wp01-candidate-1"},
          "requiredCapabilities":[%s],"providedCapabilities":["PORT_DISCOVERY_V1"%s],
          "backend":{"mode":"java-plugin","entryJar":"backend/operator.jar",
                     "plannerClass":"%s","factoryClass":"%s"},
          "frontend":{"mode":"iframe","entry":"frontend/index.html","previewContextProfile":"PACKAGE_PREVIEW_V1",
                      "requestedCapabilities":["config.validate"]}
        }
        """.formatted(slug, type, title, source ? "" : "\"KEYED_STATE_V1\"",
            source ? "" : ",\"" + TOKEN + "\"", PREFIX + entry + (source ? "" : "$Planner"),
            PREFIX + entry + (source ? "" : "$Factory"));
    String schema = Files.readString(Path.of("package", slug + ".schema.json")).replace("\r\n", "\n");
    var form = new StringBuilder();
    JSON.readTree(schema).get("properties").properties().forEach(property -> {
      var spec = property.getValue();
      form.append("""
          <div class="field"><label for="%1$s">%2$s</label>
          <input id="%1$s" name="%1$s" type="%3$s" value="%4$s" required disabled></div>
          """.formatted(property.getKey(), spec.get("title").asString(),
              "integer".equals(spec.get("type").asString()) ? "number" : "text", spec.get("default").asString()));
    });
    String page = frontend("index.html").replace("{title}", title).replace("{summary}", summary)
        .replace("{fields}", form).replace("{apply}", "<button id=\"apply\" type=\"button\" disabled>应用到当前配置</button>");
    var classes = new TreeMap<String, byte[]>();
    classes.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(UTF_8));
    String folder = PREFIX.replace('.', '/');
    try (var files = Files.list(Path.of("target/classes", folder))) {
      var included = new HashSet<>(List.of("Measurements", "ChangePlanner", "AdjacentMeasurements", entry));
      if (meter) included.add("MeterBinding");
      if (source) included = new HashSet<>(List.of("Measurements", entry));
      for (var file : files.toList()) {
        String name = file.getFileName().toString();
        if (name.endsWith(".class") && included.contains(name.split("[.$]", 2)[0]))
          classes.put(folder + name, Files.readAllBytes(file));
      }
    }

    byte[] archive = zip(Map.of(
        "manifest.json", manifest.getBytes(UTF_8),
        "definition.json", JSON.writeValueAsBytes(new TreeMap<>(Map.of("operatorType", type, "displayName", title))),
        "schemas/config.schema.json", schema.getBytes(UTF_8),
        "backend/operator.jar", zip(classes),
        "frontend/index.html", page.getBytes(UTF_8),
        "frontend/bridge.js", frontend("bridge.js").getBytes(UTF_8),
        "frontend/config.css", frontend("config.css").getBytes(UTF_8)));
    var path = Files.createDirectories(Path.of("target/packages")).resolve("gewu-" + slug + "-1.0.0.zip");
    Files.write(path, archive);
    if (source) Files.writeString(Path.of(path + ".digest"), PackageDigest.ofBytes(archive).value() + "\n");
    System.out.println(path + " " + PackageDigest.ofBytes(archive).value());
    return path;
  }

  private static String frontend(String file) throws IOException {
    return Files.readString(FRONTEND.resolve(file)).replace("\r\n", "\n");
  }

  private static byte[] zip(Map<String, byte[]> entries) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(bytes)) {
      for (var entry : new TreeMap<>(entries).entrySet()) {
        var item = new ZipEntry(entry.getKey());
        item.setTimeLocal(LocalDateTime.of(2026, 1, 1, 0, 0));
        zip.putNextEntry(item);
        zip.write(entry.getValue());
        zip.closeEntry();
      }
    }
    return bytes.toByteArray();
  }
}
