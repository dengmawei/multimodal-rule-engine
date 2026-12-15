package io.gewu.platform.packages.validation.configuration;

import com.networknt.schema.*;
import com.networknt.schema.path.NodePath;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.checks.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 预览与规划使用同一个有界 Schema 求值器，引用只从已接纳的包内文档读取。 */
public final class ConfigurationSchema {
  private static final String BASE = "https://package.gewu.invalid/";
  public record Issue(String keyword, String instancePointer, String schemaPointer) {}
  private final long steps;

  public ConfigurationSchema(long steps) {
    if (steps < 1 || steps > 1_000_000) throw new IllegalArgumentException("bounded evaluation required");
    this.steps = steps;
  }

  public List<Issue> validate(Map<String,String> documents, String root, JsonNode value, ValidationContext context) {
    context.checkCancelled();
    var resources = new HashMap<String,String>();
    documents.forEach((path,json) -> resources.put(path.equals(SchemaChecker.FIXED_STRING) ? path : BASE + path,json));
    var registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12, builder -> builder
        .schemaRegistryConfig(SchemaRegistryConfig.builder().failFast(true).formatAssertionsEnabled(false).build())
        .schemas(resources)
        .schemaLoader(loader -> loader.fetchRemoteResources(false).allow(iri -> resources.containsKey(iri.toString()))));
    try {
      var schema = registry.getSchema(SchemaLocation.of(BASE + root));
      context.checkCancelled();
      var errors = schema.validate(value, (java.util.function.Consumer<ExecutionContext>) execution ->
          execution.setExecutionConfig(ExecutionConfig.builder().formatAssertionsEnabled(false)
              .maxEvaluationSteps(steps).maxEvaluationDepth(64).build()));
      context.checkCancelled();
      return errors.stream().limit(1).map(error -> new Issue(error.getKeyword(),
          pointer(error.getInstanceLocation()), pointer(error.getSchemaLocation().getFragment()))).toList();
    } catch (ValidationLimitExceededException limit) {
      throw ValidationFailure.of("CONFIG_EVALUATION_LIMIT",null,"Configuration evaluation did not complete within its budget");
    }
  }

  private static String pointer(NodePath path) {
    String pointer = "";
    for (int i = 0; i < path.getNameCount(); i++)
      pointer = JsonDocuments.pointer(pointer,path.getElement(i).toString());
    return pointer;
  }
}
