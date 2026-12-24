package io.gewu.platform.control.domain;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.json.ConfigurationJsonCodec;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PointDependenciesTest {
  @Test void designatedRoleAndTimerNeverMakeOtherRolesTriggers() {
    var config = new ConfigurationJsonCodec().canonicalize("""
        {"triggerRole":"inlet"}
        """).value();
    assertTrue(PointDependencies.triggers("specified", config, "inlet"));
    assertFalse(PointDependencies.triggers("specified", config, "outlet"));
    assertFalse(PointDependencies.triggers("periodic", config, "inlet"));
    assertThrows(IllegalArgumentException.class, () -> PointDependencies.triggers("unknown", config, "inlet"));
  }

  @Test void unusedFormulaAndAttributesDoNotCreateValueEdges() {
    var config = new ConfigurationJsonCodec().canonicalize("""
        {"formulas":[{"id":"scaled","expression":"x_1 * $power / 2"},{"id":"other","expression":"b - c"}]}
        """).value();
    assertEquals(Set.of("x_1", "retained"), PointDependencies.operands(config, Set.of("scaled", "retained")));
  }
}
