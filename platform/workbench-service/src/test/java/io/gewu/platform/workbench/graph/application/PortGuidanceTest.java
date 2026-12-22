package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.PortShape;
import java.util.*;
import org.junit.jupiter.api.Test;

class PortGuidanceTest {
  private static PortContract port(String id, String unit, int scale, String kind) {
    boolean output = id.equals("reading");
    var field = new PortContract.FieldRequirement("pressure", new ValueType.DecimalType(8, scale), false, unit);
    var requirement = new PortContract.EventRequirement(Set.of(kind), Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME, List.of(field), Set.of("VALID"), true);
    return new PortContract(id, output ? PortContract.Direction.OUTPUT : PortContract.Direction.INPUT, "pressure",
        new PortContract.Cardinality(1, 1), requirement,
        output ? PortContract.OutputRule.RESOLVED : PortContract.OutputRule.NONE, null);
  }

  @Test void onlyResolvedOutputCanRecommendAndMismatchNamesTheExactInput() {
    var reading = port("reading", "MPa", 2, "INPUT");
    var event = new EventContract(new Identity("reading"), Set.of("INPUT"),
        Map.of("pressure", new EventContract.Field(new ValueType.DecimalType(8, 2), true, "MPa", null)),
        new EventContract.KeySemantics("pump", List.of("entityKey"), new Identity("pumpKey")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1L, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of("entityKey"), true),
        Set.of("VALID"));

    var inputs = PortGuidance.candidates(Map.of("pair", new PortShape(List.of(
        port("inlet", "MPa", 2, "INPUT"), port("outlet", "kPa", 2, "INPUT"),
        port("higher", "MPa", 3, "INPUT"), port("rows", "MPa", 2, "COLLECTION")))));
    var hints = PortGuidance.project("source", reading, event, inputs);
    assertEquals("DECIMAL(8,2)", hints.requirements().get(0).type());
    assertEquals(List.of(
        new PortGuidance.Check("pair", "inlet", "MATCH", null),
        new PortGuidance.Check("pair", "outlet", "FIELD_UNIT_MISMATCH", "pressure"),
        new PortGuidance.Check("pair", "higher", "FIELD_TYPE_MISMATCH", "pressure"),
        new PortGuidance.Check("pair", "rows", "EVENT_INCOMPATIBLE", null)), hints.checks());
    assertTrue(PortGuidance.project("source", reading, null, inputs).checks().isEmpty());
    assertTrue(PortGuidance.project("pair", reading, event, inputs).checks().isEmpty());

    // 保存投影沿用原编码，不把编辑提示当作冻结材料。
    var saved = new GraphWorkbenchService.Port("reading", "OUTPUT");
    assertFalse(GraphDocuments.read(GraphDocuments.write(saved)).has("guidance"));
    assertEquals(hints, GraphDocuments.decode(GraphDocuments.write(hints), PortGuidance.class));
  }
}
