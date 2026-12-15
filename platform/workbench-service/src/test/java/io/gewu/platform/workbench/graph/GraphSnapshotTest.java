package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.domain.*;
import org.junit.jupiter.api.Test;

class GraphSnapshotTest {
  @Test void snapshotFingerprintIncludesEditorAndAnalysisWithoutConflatingPlanIdentity() {
    var original = snapshot("{}", "{\"status\":\"PARTIAL\"}");
    assertEquals(original.fingerprint(), snapshot("{}", "{\"status\":\"PARTIAL\"}").fingerprint());
    assertNotEquals(original.fingerprint(), snapshot("{\"zoom\":2}", "{\"status\":\"PARTIAL\"}").fingerprint());
    assertNotEquals(original.fingerprint(), snapshot("{}", "{\"status\":\"INVALID\"}").fingerprint());
  }
  @Test void revisionIncrementPreservesNumbersBeyondJavascriptAndLong() {
    assertEquals("9223372036854775809", GraphRevisions.next(new Revision("9223372036854775808")).value());
    assertThrows(IllegalArgumentException.class, () -> GraphRevisions.next(new Revision("9".repeat(128))));
  }
  @Test void emptyDraftIsExplicitlyPartialAndBounded() {
    var empty = PreparedGraphSnapshot.empty("温度处理");
    assertEquals("PARTIAL", empty.analysisState());
    assertEquals("{\"nodes\":[],\"edges\":[]}", empty.graphJson());
    assertThrows(IllegalArgumentException.class, () -> PreparedGraphSnapshot.empty(" "));
    assertThrows(IllegalArgumentException.class, () -> new PreparedGraphSnapshot("title", "x".repeat(1_048_577), "{}", "{}", "PARTIAL"));
    assertThrows(IllegalArgumentException.class, () -> new PreparedGraphSnapshot("title", "{}", "{}", "{}", "RUNNING"));
  }
  private static PreparedGraphSnapshot snapshot(String editor, String analysis) {
    return new PreparedGraphSnapshot("温度处理", "{\"nodes\":[],\"edges\":[]}", editor, analysis, "PARTIAL");
  }
}
