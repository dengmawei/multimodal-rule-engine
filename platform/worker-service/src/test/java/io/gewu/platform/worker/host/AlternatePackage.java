package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;

/** 受控反例保持原规划器、节点配置和输出契约，仅替换工厂实现。测试目录外不得安装此包。 */
public final class AlternatePackage implements OperatorFactory, SamplingGroupOperator {
  private SamplingGroupOperator original;

  @Override public Operator create(ResolvedNode node, OperatorContext context) {
    try {
      var factory = (OperatorFactory) Class.forName("io.gewu.examples.fields.Calculation").getConstructor().newInstance();
      original = (SamplingGroupOperator) factory.create(node, context);
      return this;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(failure);
    }
  }

  @Override public void open() { original.open(); }
  @Override public void close() { original.close(); }

  @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
    original.onSamplingGroup(group, (port, value) -> {
      var fields = new HashMap<>(value.payload().values());
      fields.put("dp", new Float64Value(12.34));
      output.emit(port, new OutputRecord(value.recordKind(), value.entityKey(), value.eventTime(),
          new ObjectValue(fields), value.quality(), value.change()));
    });
  }

  static byte[] build(byte[] source) throws IOException {
    var zip = read(source);
    var jar = read(zip.get("backend/operator.jar"));
    var name = AlternatePackage.class.getName().replace('.', '/') + ".class";
    try (var bytes = AlternatePackage.class.getClassLoader().getResourceAsStream(name)) {
      jar.put(name, Objects.requireNonNull(bytes).readAllBytes());
    }
    zip.put("backend/operator.jar", write(jar));
    var json = SamplingGraphFixture.JSON;
    var manifest = json.readTree(zip.get("manifest.json"));
    ((tools.jackson.databind.node.ObjectNode) manifest.get("backend")).put("factoryClass", AlternatePackage.class.getName());
    zip.put("manifest.json", json.writeValueAsBytes(manifest));
    return write(zip);
  }

  private static Map<String, byte[]> read(byte[] bytes) throws IOException {
    var entries = new TreeMap<String, byte[]>();
    try (var input = new ZipInputStream(new ByteArrayInputStream(bytes))) {
      for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry())
        entries.put(entry.getName(), input.readAllBytes());
    }
    return entries;
  }

  private static byte[] write(Map<String, byte[]> entries) throws IOException {
    var buffer = new ByteArrayOutputStream();
    try (var out = new ZipOutputStream(buffer)) {
      for (var item : entries.entrySet()) {
        var entry = new ZipEntry(item.getKey());
        entry.setTimeLocal(java.time.LocalDateTime.of(2026, 1, 1, 0, 0));
        out.putNextEntry(entry);
        out.write(item.getValue());
        out.closeEntry();
      }
    }
    return buffer.toByteArray();
  }
}
