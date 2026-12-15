package io.gewu.platform.packages.validation.configuration;

import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.WireException;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.ArchiveIndex;
import io.gewu.platform.packages.validation.checks.JsonDocuments;
import io.gewu.platform.packages.validation.checks.SchemaChecker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 为设计期冻结原生 JSON 配置。预览仍只执行 Schema 校验，包内代码在独立的规划调用阶段运行。 */
public final class PlanningConfigurationNormalizer {
  public static final String PROFILE = "planning-config-v1";
  public enum Defaults { PRESERVE_MISSING, APPLY_DIRECT_LITERALS }

  public record Result(ConfigurationJsonCodec.Document configuration, List<ConfigurationSchema.Issue> issues) {
    public Result {
      issues = List.copyOf(issues);
      if ((configuration == null) == issues.isEmpty())
        throw new IllegalArgumentException("a normalized configuration or schema issues are required");
    }
    public boolean valid() { return configuration != null; }
  }

  private final ValidationProfile profile;
  private final ConfigurationSchema schema;
  private final long evaluationSteps;
  private final ConfigurationJsonCodec codec = new ConfigurationJsonCodec();

  public PlanningConfigurationNormalizer(ValidationProfile profile, long evaluationSteps) {
    this.profile = Objects.requireNonNull(profile);
    schema = new ConfigurationSchema(evaluationSteps);
    this.evaluationSteps = evaluationSteps;
  }

  public Result normalize(ArchiveIndex archive, String root, String raw, Defaults policy, ValidationContext context)
      throws IOException {
    Objects.requireNonNull(policy);
    context.checkCancelled();
    var original = document(raw);
    var checked = new SchemaChecker().checkedPlanningDocuments(archive,root,profile,context);
    var documents = new HashMap<String,String>();
    checked.forEach((path,node) -> documents.put(path,node.toString()));
    var value = codec.schemaTree(original);
    var effective = original;
    if (policy == Defaults.APPLY_DIRECT_LITERALS) {
      int written = original.json().getBytes(StandardCharsets.UTF_8).length;
      apply(value,checked.get(root),new DefaultBudget(written,evaluationSteps),context);
      effective = document(value.toString());
      value = codec.schemaTree(effective);
    }
    var issues = schema.validate(documents,root,value,context);
    return new Result(issues.isEmpty() ? effective : null,issues);
  }

  private ConfigurationJsonCodec.Document document(String raw) {
    try {
      return codec.canonicalize(raw);
    } catch (WireException failure) {
      throw ValidationFailure.of("PLANNING_CONFIG_INVALID",null,
          "Configuration must be an exact, bounded JSON object");
    }
  }

  private static void apply(JsonNode value, JsonNode definition, DefaultBudget budget, ValidationContext context) {
    context.checkCancelled();
    budget.visit();
    if (definition == null || !definition.isObject()) return;
    if (value instanceof ObjectNode object) {
      JsonNode properties = definition.get("properties");
      if (properties == null) return;
      for (var entry : properties.properties()) {
        context.checkCancelled();
        budget.visit();
        String field = entry.getKey();
        JsonNode child = entry.getValue();
        JsonNode current = object.get(field);
        if (current == null && child.has("default")) {
          var literal = child.get("default");
          budget.add(field,literal,object.isEmpty());
          current = literal.deepCopy();
          object.set(field,current);
        }
        // has/缺失由字段存在性决定，显式 null 和非法值留给 Schema 判定。
        if (current != null) apply(current,child,budget,context);
      }
    } else if (value.isArray()) {
      JsonNode prefix = definition.get("prefixItems");
      JsonNode items = definition.get("items");
      for (int i = 0; i < value.size(); i++)
        apply(value.get(i),prefix != null && i < prefix.size() ? prefix.get(i) : items,budget,context);
    }
    // refs、分支、组合器只参与校验。不会用匹配顺序或配置内容猜测默认值来源。
  }

  private static final class DefaultBudget {
    private int bytes;
    private long remaining;
    DefaultBudget(int bytes, long steps) {
      this.bytes = bytes;
      remaining = steps;
    }
    void visit() {
      if (--remaining < 0)
        throw ValidationFailure.of("PLANNING_CONFIG_DEFAULT_LIMIT",null,"Declared defaults exceed the traversal budget");
    }
    void add(String field, JsonNode value, boolean first) {
      int valueBytes = value.toString().getBytes(StandardCharsets.UTF_8).length;
      int keyBytes = JsonDocuments.MAPPER.writeValueAsString(field).getBytes(StandardCharsets.UTF_8).length;
      bytes += keyBytes + valueBytes + (first ? 1 : 2); // 冒号，非首字段再加逗号
      if (bytes > ConfigurationJsonCodec.MAX_BYTES)
        throw ValidationFailure.of("PLANNING_CONFIG_DEFAULT_LIMIT",null,"Declared defaults exceed the configuration budget");
    }
  }
}
