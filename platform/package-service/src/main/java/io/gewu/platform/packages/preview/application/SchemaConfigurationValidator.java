package io.gewu.platform.packages.preview.application;

import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.ArchiveIndex;
import io.gewu.platform.packages.validation.checks.*;
import io.gewu.platform.packages.validation.configuration.ConfigurationSchema;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** Schema-only preview result: never normalized configuration, Planner acceptance or saved graph. */
public final class SchemaConfigurationValidator {
  public static final String PROFILE = "wp01-preview-schema-1";
  public record Issue(String keyword, String instancePointer, String schemaPointer) {}
  public record Result(String profile, String status, List<Issue> issues) {
    public Result { issues = List.copyOf(issues); }
  }
  private final ValidationProfile profile;
  private final ConfigurationSchema schema;
  public SchemaConfigurationValidator(ValidationProfile profile, long evaluationSteps) {
    this.profile = Objects.requireNonNull(profile);
    schema = new ConfigurationSchema(evaluationSteps);
  }
  public Result validate(ArchiveIndex index, String root, String configJson, ValidationContext context)
      throws IOException {
    context.checkCancelled();
    JsonNode value = configuration(configJson, context);
    var checked = new SchemaChecker().checkedDocuments(index, root, profile, context);
    var issues = schema.validate(checked,root,value,context).stream()
        .map(issue -> new Issue(issue.keyword(),issue.instancePointer(),issue.schemaPointer())).toList();
    return new Result(PROFILE, issues.isEmpty() ? "VALID" : "INVALID", issues);
  }
  private static JsonNode configuration(String json, ValidationContext context) {
    if (json == null || json.length() > 65536 || json.getBytes(StandardCharsets.UTF_8).length > 65536)
      throw ValidationFailure.of("CONFIG_SIZE_LIMIT", null, "Configuration exceeds preview budget");
    try {
      int tokens = 0;
      try (var parser = JsonDocuments.MAPPER.tokenStreamFactory().createParser(json)) {
        while (parser.nextToken() != null) {
          context.checkCancelled();
          if (++tokens > 10000) throw ValidationFailure.of("CONFIG_SIZE_LIMIT", null, "Configuration token budget exceeded");
        }
      }
      var value = JsonDocuments.MAPPER.readTree(json);
      if (value == null || !value.isObject()) throw new IllegalArgumentException();
      return value;
    } catch (ValidationFailure failure) { throw failure; }
    catch (RuntimeException invalid) {
      throw ValidationFailure.of("CONFIG_JSON_INVALID", null, "Configuration must be a bounded strict JSON object");
    }
  }
}
