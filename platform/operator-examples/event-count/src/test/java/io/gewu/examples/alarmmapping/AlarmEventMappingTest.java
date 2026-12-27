package io.gewu.examples.alarmmapping;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.alarmmapping.AlarmEventMapping.*;
import static org.junit.jupiter.api.Assertions.*;

class AlarmEventMappingTest {
  private final AlarmEventMapping planner = new AlarmEventMapping();
  private final ConfigView config;
  private final ResolveContext context;
  private final Identity source = new Identity("sustained-alarm");

  AlarmEventMappingTest() throws IOException {
    var doc = new ConfigurationJsonCodec().canonicalize(
        Files.readString(Path.of("package/alarm-event-mapping.example.json")));
    config = new ConfigView(doc.value());
    var binding = new ResolveContext.Binding(PackageDigest.ofBytes(new byte[]{1}),
        "statistics.alarm-event-mapping", doc.fingerprint());
    context = new ResolveContext(new Identity("mapping"), new Revision("1"), Map.of(), CAPS, binding);
  }

  @Test void freezeSourceAndDefinitionButNeverOverrideRuntimeScope() {
    assertTrue(planner.validateConfig(config).valid());
    for (var key : config.value().values().keySet()) {
      var fields = new TreeMap<>(config.value().values());
      fields.remove(key);
      assertFalse(planner.validateConfig(new ConfigView(new ObjectValue(fields))).valid(), key);
    }
    for (var entry : Map.of("policy", "FAST", "runScope", "old", "objectId", "U01",
        "sourceNodeId", "invalid source").entrySet()) {
      var fields = new TreeMap<>(config.value().values());
      fields.put(entry.getKey(), new TextValue(entry.getValue()));
      assertFalse(planner.validateConfig(new ConfigView(new ObjectValue(fields))).valid(), entry.getKey());
    }
  }

  private ResolvedNode resolve(InputContracts.Binding... bindings) {
    return planner.resolve(context, config, new InputContracts(Map.of("in", List.of(bindings))));
  }

  @Test void onlyOneMatchingEdgeAndCompleteAlarmContract() {
    var edge = new InputContracts.Binding(new Identity("e"), source, "out", ALARM);
    var resolved = resolve(edge);
    assertTrue(resolved.diagnostics().isEmpty());
    assertEquals(PROFILE, ManagedProfile.require(resolved, CAPS));
    assertEquals("MANAGED_COMBINATION_MISSING", assertThrows(IllegalArgumentException.class,
        () -> ManagedProfile.require(resolved, Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1"))).getMessage());

    assertFalse(resolve().diagnostics().isEmpty());
    assertFalse(resolve(edge, new InputContracts.Binding(new Identity("e2"), source, "out", ALARM))
        .diagnostics().isEmpty());
    assertFalse(resolve(new InputContracts.Binding(edge.edgeId(), source, "other", ALARM)).diagnostics().isEmpty());
    assertFalse(resolve(new InputContracts.Binding(edge.edgeId(), source, "out", EVENT)).diagnostics().isEmpty());
    for (var key : ALARM.fields().keySet()) {
      var fields = new TreeMap<>(ALARM.fields());
      fields.remove(key);
      var incomplete = new EventContract(ALARM.contractId(), ALARM.recordKinds(), fields, ALARM.keySemantics(),
          ALARM.timeSemantics(), ALARM.changeSemantics(), ALARM.qualityCodes());
      assertFalse(resolve(new InputContracts.Binding(edge.edgeId(), source, "out", incomplete))
          .diagnostics().isEmpty(), key);
    }
  }
}
