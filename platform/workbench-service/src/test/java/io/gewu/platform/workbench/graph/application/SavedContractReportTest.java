package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class SavedContractReportTest {
  private final GraphDraftStore drafts = mock(GraphDraftStore.class);
  private final GraphSaveCoordinator access = mock(GraphSaveCoordinator.class);
  private final GraphWorkbenchService service = new GraphWorkbenchService(drafts, null, access,
      null, null, null, null, Duration.ofSeconds(5), null, null);
  private final GraphActor reader = new GraphActor("tenant", "org", "space", "reader", "workbench", Long.MAX_VALUE, false);
  private final Revision revision = new Revision("3");

  private void bind(PreparedGraphSnapshot snapshot) {
    when(access.authorize("token", "space", false)).thenReturn(reader);
    when(drafts.snapshot(reader, "graph", revision)).thenReturn(snapshot);
  }

  @Test void readingPriorRevisionOnlyNeedsReadPermissionAndKeepsEmptyDiagnostic() {
    var snapshot = PreparedGraphSnapshot.empty("原修订");
    bind(snapshot);
    var report = service.contractReport("token", "space", "graph", revision);
    assertEquals(snapshot.fingerprint().value(), report.snapshotDigest());
    assertEquals("3", report.revision());
    assertEquals("PARTIAL", report.status());
    assertEquals("NO_PLAN", report.planEvidence());
    assertNull(report.planFingerprint());
    assertEquals("GRAPH_EMPTY", report.diagnostics().get(0).code());
    verify(drafts, never()).get(any(), anyString());
  }

  @Test void legacyValidAnalysisKeepsItsHistoricalStatusWithoutClaimingFrozenPlanProof() {
    bind(new PreparedGraphSnapshot("旧图", "{\"nodes\":[],\"edges\":[]}", "{}",
        "{\"status\":\"VALID\",\"diagnostics\":[]}", "VALID"));
    var report = service.contractReport("token", "space", "graph", revision);
    assertEquals("HISTORICAL_SUMMARY", report.planEvidence());
    assertNull(report.planFingerprint());
  }

  @Test void corruptFrozenMaterialIsRejectedEvenWhenAnalysisClaimsValid() {
    bind(new PreparedGraphSnapshot("损坏材料", "{\"nodes\":[],\"edges\":[]}", "{}",
        "{\"status\":\"VALID\",\"diagnostics\":[],\"execution\":{}}", "VALID"));
    var error = assertThrows(GraphException.class, () -> service.contractReport("token","space","graph",revision));
    assertEquals("GRAPH_STORED_PLAN_INVALID", error.code());
  }

  @Test void crossSpaceDenialPrecedesSnapshotAccess() {
    when(access.authorize("token","other",false)).thenThrow(new GraphException("SPACE_FORBIDDEN",403));
    var error = assertThrows(GraphException.class, () -> service.contractReport("token","other","graph",revision));
    assertEquals(403, error.status());
    verifyNoInteractions(drafts);
  }
}
