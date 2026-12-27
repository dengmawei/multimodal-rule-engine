package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 每次从本轮类文件生成精确材料，固定时间和顺序，独立清单只含该入口的实现与共用声明。 */
public class ArchiveTest {
  private static final Path OUTPUT = Path.of("target/packages");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  public static String example(String id) throws IOException {
    return JSON.readTree(Files.readString(Path.of("package/examples.json"))).get(id).toString();
  }

  @Test public void build() throws IOException {
    Files.createDirectories(OUTPUT);
    archive(new RelationGroup(), "按关系分组", "按冻结关系保留所有应到成员及其各字段的最近值和有效性。");
    archive(new SetStatistics(), "集合统计", "按同一参与条件生成组级指标，求和需验证可加性与贡献来源。");
    archive(new IncrementalRelation(), "按关系分组", "单列变化仅交给配套的增量统计，不提供完整明细。");
    archive(new IncrementalStatistics(), "集合统计", "仅接收配套关联的连续贡献变化，支持均值和人数。");
  }

  private void archive(MemberPlan entry, String name, String description) throws IOException {
    var annotation = entry.getClass().getAnnotation(SamplingEntry.class);
    var id = annotation.packageId();
    var type = annotation.operatorType();
    String version = annotation.packageVersion();
    var manifest = JSON.createObjectNode().put("packageFormatVersion", "1.1-candidate")
        .put("packageId", id).put("packageVersion", version).put("operatorType", type)
        .put("displayName", name).put("description", description)
        .put("definition", "definition.json").put("configSchema", "schemas/config.schema.json");
    manifest.putObject("compatibility").put("backendSdkMajor", 1).put("frontendBridgeMajor", 1)
        .put("javaRelease", 17).put("contractProfile", "wp01-candidate-1");
    manifest.putArray("providedCapabilities").add("PORT_DISCOVERY_V1").add("SAMPLING_GROUP_V1");
    var capabilities = manifest.putArray("requiredCapabilities").add("SAMPLING_GROUP_V1");
    if (!(entry instanceof SetStatistics)) capabilities.add("KEYED_STATE_V1").add("BOUNDED_MAP_STATE_V1");
    manifest.putObject("backend").put("mode", "java-plugin").put("entryJar", "backend/operator.jar")
        .put("plannerClass", entry.getClass().getName()).put("factoryClass", entry.getClass().getName());
    manifest.putObject("frontend").put("mode", "iframe").put("entry", "frontend/index.html")
        .put("previewContextProfile", "PACKAGE_PREVIEW_V1").putArray("requestedCapabilities").add("config.validate");

    var example = example(entry instanceof IncrementalStatistics ? "mean-count" : id);
    var config = new ConfigView(new ConfigurationJsonCodec().canonicalize(example).value());
    var ports = JSON.createArrayNode();
    for (var port : entry.describePorts(config).ports()) {
      var contract = SamplingPort.from(new Identity("preview"), port);
      ports.addObject().put("portId", port.portId()).put("direction", port.direction().name())
          .put("description", contract.structure().name());
    }
    manifest.putObject("annotations").put("gewu:applicability", description)
        .put("gewu:ports", ports.toString()).put("gewu:example", example);
    assertEquals(id, new ManifestJsonCodec().read(manifest.toString()).packageId());

    var files = new TreeMap<String, byte[]>();
    files.put("manifest.json", manifest.toString().getBytes(UTF_8));
    files.put("definition.json", JSON.createObjectNode().put("operatorType", type).toString().getBytes(UTF_8));
    var schema = normalized(Path.of("package", id + ".json"));
    if (entry instanceof MemberChanges) {
      var json = (tools.jackson.databind.node.ObjectNode) JSON.readTree(schema);
      if (entry instanceof IncrementalRelation) {
        json.withObject("/properties/fields").put("maxItems", 1);
      } else {
        var metrics = json.withObject("/properties/metrics").put("maxItems", 2);
        metrics.withObject("/items/properties/method").putArray("enum").add("MEAN").add("COUNT");
      }
      schema = json.toString().getBytes(UTF_8);
    }
    files.put("schemas/config.schema.json", schema);
    var frontend = Path.of("../group-temperature-alarm/frontend");
    var html = Files.readString(frontend.resolve("index.html")).replace("{title}", name)
        .replace("{summary}", description).replace("{fields}", "").replace("{apply}", "");
    files.put("frontend/index.html", html.replace("\r\n", "\n").getBytes(UTF_8));
    for (String file : List.of("bridge.js", "config.css")) files.put("frontend/" + file, normalized(frontend.resolve(file)));

    var included = new HashSet<>(Set.of("MemberPlan", "FrozenRelation", entry.getClass().getSimpleName()));
    if (entry instanceof MemberChanges) {
      included.add("MemberChanges");
      included.add(entry instanceof IncrementalRelation ? "RelationGroup" : "SetStatistics");
    }
    var classes = Path.of("target/classes");
    var jar = new TreeMap<String, byte[]>();
    try (var paths = Files.walk(classes)) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        var fileName = path.getFileName().toString();
        if (fileName.endsWith(".class") && included.contains(fileName.split("[.$]")[0]))
          jar.put(classes.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
      }
    }
    files.put("backend/operator.jar", zip(jar));
    var bytes = zip(files);
    String file = id + "-" + version + ".zip";
    Files.write(OUTPUT.resolve(file), bytes);
    Files.writeString(OUTPUT.resolve(file + ".digest"), PackageDigest.ofBytes(bytes).value() + "\n");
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
