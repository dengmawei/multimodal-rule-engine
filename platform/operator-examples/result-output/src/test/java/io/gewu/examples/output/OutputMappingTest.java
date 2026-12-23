package io.gewu.examples.output;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class OutputMappingTest {
  private final ResultOutput planner = new ResultOutput();
  private static final String CONFIG = """
      {"sourceNode":"calculate","sourcePort":"row","structure":"ROW","ruleVersion":"v1",
       "kind":"HTTP","target":"remote","bindingRevision":"4","publish":"ON_CHANGE","compare":["dp"],
       "fields":[{"source":"difference","name":"dp","spec":{"type":"DECIMAL:8:2","unit":"MPa"}}]}
      """;
  private static final String RESOURCE = """
      {"spaceId":"space","objectId":"P101","kind":"HTTP","bindingRevision":"4",
       "fields":{"dp":{"type":"DECIMAL:8:2","unit":"MPa"}}}
      """;

  private ConfigView config(String json) {
    return new ConfigView(new ConfigurationJsonCodec().canonicalize(json).value());
  }

  @Test void descriptorAndStableFields() throws Exception {
    var manifest = new ManifestJsonCodec().read(Files.readString(Path.of("package/manifest.json")));
    assertEquals(ResultOutput.class.getName(), manifest.backend().plannerClass());
    assertEquals(ResultOutput.class.getName(), manifest.backend().factoryClass());
    var view = config(CONFIG);
    assertTrue(planner.validateConfig(view).valid());
    var port = planner.describePorts(view).require("result");
    assertEquals(new PortContract.Cardinality(1, 1), port.connections());
    assertEquals("difference", port.requirement().fields().get(0).path());
    assertEquals("MPa", port.requirement().fields().get(0).unit());
  }

  @Test void rejectsAmbiguousOrUnsafePolicies() {
    reject(CONFIG.replace("ROW", "COLLECTION").replace("HTTP", "POINT"), "POINT_SCALAR_REQUIRED");
    reject(CONFIG.replace("HTTP", "POINT"), "POINT_EVERY_RESULT_REQUIRED");
    reject(CONFIG.replace("[\"dp\"]", "[\"eventTime\"]"), "OUTPUT_COMPARE_FIELDS");
    reject(CONFIG.replace("[\"dp\"]", "[]"), "OUTPUT_COMPARE_FIELDS");
    reject(CONFIG.replace("ON_CHANGE", "PERIODIC"), "OUTPUT_PERIOD_CONFIG");
    reject(CONFIG.replace("DECIMAL:8:2", "MEMBERS"), "OUTPUT_CONFIG_INVALID");
  }

  private void reject(String json, String code) {
    var validation = planner.validateConfig(config(json));
    assertFalse(validation.valid());
    assertEquals(code, validation.diagnostics().get(0).code());
  }

  @Test void rechecksSourceTypeUnitTargetAndPermission() {
    assertEquals(1, resolve("calculate", "MPa", RESOURCE, true).fixedDependencies().size());
    assertEquals("OUTPUT_SOURCE_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> resolve("other", "MPa", RESOURCE, true)).getMessage());
    assertEquals("OUTPUT_FIELD_UNIT", assertThrows(IllegalArgumentException.class,
        () -> resolve("calculate", "Pa", RESOURCE, true)).getMessage());
    assertEquals("OUTPUT_FORBIDDEN", assertThrows(IllegalArgumentException.class,
        () -> resolve("calculate", "MPa", RESOURCE, false)).getMessage());
    assertEquals("OUTPUT_BINDING_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> resolve("calculate", "MPa", RESOURCE.replace("4", "5"), true)).getMessage());
    assertEquals("OUTPUT_TARGET_FIELDS", assertThrows(IllegalArgumentException.class,
        () -> resolve("calculate", "MPa", RESOURCE.replace("dp", "unknown"), true)).getMessage());
  }

  private ResolvedNode resolve(String source, String unit, String description, boolean authorized) {
    var codec = new ConfigurationJsonCodec();
    var binding = codec.canonicalize(description);
    var target = new Identity("remote");
    var resource = new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE, binding.fingerprint(),
        binding.value(), authorized ? Set.of("result.publish") : Set.of());
    var context = new ResolveContext(new Identity("dashboard"), new Revision("2"),
        Map.of(target, resource), Set.of("PORT_DISCOVERY_V1"), new ResolveContext.Binding(
            PackageDigest.ofBytes(new byte[]{1}), "gewu.result.publish", codec.canonicalize(CONFIG).fingerprint()));
    var input = new EventContract(new Identity("pressure"), Set.of("ROW"), Map.of("difference",
        new EventContract.Field(new ValueType.DecimalType(8, 2), true, unit, null)),
        new EventContract.KeySemantics("pump", List.of("entityKey"), new Identity("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false),
        Set.of("ORIGINAL_VALID"));
    var edge = new InputContracts.Binding(new Identity("edge"), new Identity(source), "row", input);
    return planner.resolve(context, config(CONFIG), new InputContracts(Map.of("result", List.of(edge))));
  }
}
