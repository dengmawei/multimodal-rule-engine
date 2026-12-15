package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.PackageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 保存事务的内部输入，不是公开 JSON DTO。上游应用须先完成结构/配置规范化、分析绑定和包引用保护。
 * 这里保存同一份固定快照，不再次调用插件；构造成功不构成 Planner 或包准入证明。
 */
public record PreparedGraphSnapshot(
    String title, String graphJson, String editorStateJson, String analysisJson,
    String analysisState) {

  public PreparedGraphSnapshot {
    if (title == null || title.isBlank() || title.length() > 256) {
      throw new IllegalArgumentException("graph title required, maximum 256 characters");
    }
    if (!Set.of("PARTIAL", "INVALID", "VALID").contains(Objects.requireNonNull(analysisState))) {
      throw new IllegalArgumentException("unsupported graph analysis state");
    }
    long bytes = title.getBytes(StandardCharsets.UTF_8).length;
    for (String part : List.of(graphJson, editorStateJson, analysisJson)) {
      if (part.isBlank()) {
        throw new IllegalArgumentException("prepared JSON required");
      }
      bytes += part.getBytes(StandardCharsets.UTF_8).length;
    }
    if (bytes > 1_048_576) {
      throw new IllegalArgumentException("graph snapshot exceeds storage profile");
    }
  }

  public static PreparedGraphSnapshot empty(String title) {
    return new PreparedGraphSnapshot(
        title,
        "{\"nodes\":[],\"edges\":[]}",
        "{}",
        "{\"status\":\"PARTIAL\",\"diagnostics\":[{\"code\":\"GRAPH_EMPTY\"}]}",
        "PARTIAL");
  }

  public static PackageDigest digest(List<String> parts) {
    StringBuilder buffer = new StringBuilder();
    for (String part : parts) {
      buffer.append(part.length()).append(':').append(part);
    }
    return PackageDigest.ofBytes(buffer.toString().getBytes(StandardCharsets.UTF_8));
  }

  /** 保存身份摘要包括布局和分析，不是忽略布局的语义计划指纹。长度前缀避免拼接歧义。 */
  public PackageDigest fingerprint() {
    return digest(List.of(title, graphJson, editorStateJson, analysisJson, analysisState));
  }
}
