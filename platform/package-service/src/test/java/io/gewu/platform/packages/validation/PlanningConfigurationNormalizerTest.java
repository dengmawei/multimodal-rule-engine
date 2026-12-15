package io.gewu.platform.packages.validation;

import static io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults.*;
import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.validation.archive.ArchiveIndex;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer;
import io.gewu.platform.packages.preview.application.SchemaConfigurationValidator;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlanningConfigurationNormalizerTest {
  private static final String ROOT = "schemas/config.json";
  @TempDir Path temp;
  private final PlanningConfigurationNormalizer normalizer = new PlanningConfigurationNormalizer(ValidationProfile.defaults(),100_000);
  private ArchiveIndex schema(String body) throws Exception {
    var file = temp.resolve("config.json");
    var bytes = ("{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\"," + body + "}")
        .getBytes(StandardCharsets.UTF_8);
    Files.write(file,bytes);
    return new ArchiveIndex(Map.of(ROOT,new ArchiveIndex.Entry(ROOT,false,file,bytes.length,PackageDigest.ofBytes(bytes))));
  }
  private ValidationContext context() { return new ValidationContext(new Identity("planning-test"),temp,() -> false); }

  @Test void explicitPolicyFillsRequiredMissingButNeverOverridesNullOrInvalidInput() throws Exception {
    var archive = schema("""
        "type":"object","required":["rate"],"additionalProperties":false,
        "properties":{
          "rate":{"type":"number","default":0.1234567890123456789012345},
          "optional":{"type":["string","null"],"default":"original"},
          "nested":{"type":"object","default":{},"properties":{"count":{"type":"integer","default":20}}}
        }
        """);
    var missing = normalizer.normalize(archive,ROOT,"{}",PRESERVE_MISSING,context());
    assertFalse(missing.valid());
    assertEquals("required",missing.issues().get(0).keyword());
    var filled = normalizer.normalize(archive,ROOT,"{\"optional\":null}",APPLY_DIRECT_LITERALS,context());
    assertTrue(filled.valid());
    assertEquals("{\"nested\":{\"count\":2E+1},\"optional\":null,\"rate\":0.1234567890123456789012345}",filled.configuration().json());
    assertEquals(filled,normalizer.normalize(archive,ROOT,filled.configuration().json(),APPLY_DIRECT_LITERALS,context()));
    var invalid = normalizer.normalize(archive,ROOT,"{\"rate\":\"not-number\"}",APPLY_DIRECT_LITERALS,context());
    assertFalse(invalid.valid());
    assertEquals("/rate",invalid.issues().get(0).instancePointer());
    assertNull(invalid.configuration());
  }

  @Test void detectsInvalidDefaultAndDoesNotGuessDefaultsFromConditionalBranches() throws Exception {
    var invalid = schema("\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\",\"default\":\"oops\"}}");
    assertFalse(normalizer.normalize(invalid,ROOT,"{}",APPLY_DIRECT_LITERALS,context()).valid());
    var branch = schema("""
        "type":"object",
        "allOf":[{"properties":{"count":{"type":"integer","default":2}}}]
        """);
    assertEquals("{}",normalizer.normalize(branch,ROOT,"{}",APPLY_DIRECT_LITERALS,context()).configuration().json());
  }

  @Test void appliesDirectItemPropertiesWithoutReorderingAndEnforcesExpansionBudget() throws Exception {
    var archive = schema("""
        "type":"object","properties":{"items":{"type":"array","items":{"type":"object",
          "properties":{"id":{"type":"string"},"v":{"type":"integer","default":1}}}}}
        """);
    assertEquals("{\"items\":[{\"id\":\"b\",\"v\":1},{\"id\":\"a\",\"v\":1}]}",
        normalizer.normalize(archive,ROOT,"{\"items\":[{\"id\":\"b\"},{\"id\":\"a\"}]}",APPLY_DIRECT_LITERALS,
            context()).configuration().json());
    var large = schema("\"properties\":{\"a\":{\"default\":\"" + "x".repeat(40000)
        + "\"},\"b\":{\"default\":\"" + "y".repeat(40000) + "\"}}");
    var error = assertThrows(ValidationFailure.class,() -> normalizer.normalize(large,ROOT,"{}",APPLY_DIRECT_LITERALS,context()));
    assertEquals("PLANNING_CONFIG_DEFAULT_LIMIT",error.diagnostic().code());
  }

  @Test void validatesCanonicalNumbersAtTheExactPrecisionBoundary() throws Exception {
    var archive = schema("\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"number\"}}");
    String value = "1" + "2".repeat(255) + "e256";
    var result = normalizer.normalize(archive,ROOT,"{\"x\":" + value + "}",PRESERVE_MISSING,context());
    assertTrue(result.valid());
    var number = (PublicValue.DecimalValue)result.configuration().value().values().get("x");
    assertEquals(new java.math.BigDecimal(value),number.value());
    assertEquals(result,normalizer.normalize(archive,ROOT,result.configuration().json(),PRESERVE_MISSING,context()));
  }

  @Test void admitsAnEffectiveConfigurationExactlyAtItsByteLimit() throws Exception {
    var archive = schema("\"properties\":{\"x\":{\"default\":\"" + "v".repeat(65528) + "\"}}");
    var result = normalizer.normalize(archive,ROOT,"{}",APPLY_DIRECT_LITERALS,context());
    assertEquals(65536,result.configuration().json().getBytes(StandardCharsets.UTF_8).length);
  }

  @Test void usesTheAdmittedSchemaTreeForLongExactLiteralDefaults() throws Exception {
    String value = "1".repeat(254) + "e2";
    var archive = schema("\"properties\":{\"x\":{\"type\":\"number\",\"default\":" + value + "}}");
    var result = normalizer.normalize(archive,ROOT,"{}",APPLY_DIRECT_LITERALS,context());
    assertTrue(result.valid());
    var number = (PublicValue.DecimalValue)result.configuration().value().values().get("x");
    assertEquals(new java.math.BigDecimal(value),number.value());
  }

  @Test void boundsDefaultTraversalEvenWhenNoFieldsAreInserted() throws Exception {
    var archive = schema("\"properties\":{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}");
    var limited = new PlanningConfigurationNormalizer(ValidationProfile.defaults(),2);
    var error = assertThrows(ValidationFailure.class,() -> limited.normalize(archive,ROOT,"{}",APPLY_DIRECT_LITERALS,context()));
    assertEquals("PLANNING_CONFIG_DEFAULT_LIMIT",error.diagnostic().code());
  }

  @Test void precisePlanningComparisonsDoNotChangeTheLegacyPreviewProfile() throws Exception {
    var archive = schema("\"properties\":{\"x\":{\"const\":0.3}}");
    String input = "{\"x\":0.30000000000000000001}";
    assertEquals("VALID",new SchemaConfigurationValidator(ValidationProfile.defaults(),100_000)
        .validate(archive,ROOT,input,context()).status());
    var exact = normalizer.normalize(archive,ROOT,input,PRESERVE_MISSING,context());
    assertFalse(exact.valid());
    assertEquals("const",exact.issues().get(0).keyword());
  }
}
