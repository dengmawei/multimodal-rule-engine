package io.gewu.platform.workbench.graph.temperature;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.servicehttp.ParallelReads;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ActiveGraphTest {
  @Test void activeReadsOneSnapshotAndCannotReuseReleasedProof() throws Exception {
    var drafts = mock(GraphDraftStore.class);
    var saves = mock(GraphSaveStore.class);
    var packages = mock(PackageGraphClient.class);
    var actor = new GraphActor("tenant", "org", "plant-a", "user", "proxy", Long.MAX_VALUE, false);
    var revision = new Revision("2");
    var draft = TemperaturePlan.fixed();
    var graph = draft.graph();
    var plan = draft.compile();
    var frozen = ExecutionPlanCodec.freeze(plan);
    var analysis = GraphDocuments.write(Map.of("status", "VALID",
        "plan", Map.of("planFingerprint", plan.planFingerprint().value()),
        "execution", Map.of("payloadDigest", frozen.digest().value(), "payload", frozen.payload())));
    var nodes = graph.nodes().stream().map(node -> Map.of("nodeId", node.nodeId(),
        "operatorType", node.packageBinding().operatorType(), "packageDigest", node.packageBinding().digest(),
        "catalogGeneration", Long.toString(node.packageBinding().generation()), "configJson", node.configJson())).toList();
    String body = GraphDocuments.write(Map.of("nodes", nodes, "edges", graph.edges()));
    var intent = new GraphSaveIntent("op", "tenant", "org", "plant-a", "user", "proxy", "save", "pumps",
        "1", "fingerprint", "COMMITTED", null, "pumps", body, "{}", analysis, "VALID", Long.MAX_VALUE);
    when(drafts.snapshot(actor, "pumps", revision)).thenReturn(intent.prepared());
    when(saves.committedForRevision(actor, "pumps", revision)).thenReturn(intent);
    var refs = new ArrayList<GraphSaveReference>();
    for (var node : graph.nodes()) {
      var binding = node.packageBinding();
      var ref = new GraphSaveReference("op", binding.key(), node.nodeId(), "request", binding.digest(),
          binding.operatorType(), binding.generation(), "NEW", "ACQUIRED", "catalog", "source",
          draft.nodes().get(node.nodeId()).validationAttempt());
      refs.add(ref);
      when(packages.get(intent, ref)).thenReturn(new GraphReferenceProof(ref.referenceId(), "plant-a", "pumps",
          ref.digest(), ref.operatorType(), ref.generation(), "catalog", "source", ref.validationAttemptId(), "ACTIVE"));
    }
    when(saves.references("op", "proxy")).thenReturn(refs);

    try (var reads = new ParallelReads()) {
      var service = new GraphRunPreparation(drafts, saves, packages, reads);
      var active = service.active(actor, "pumps", revision, plan.planFingerprint());
      assertEquals(frozen, active.frozen());
      assertEquals(graph.edges(), active.graph().edges());
      assertEquals(refs.stream().map(GraphSaveReference::referenceId).toList(),
          active.prepared().graphReferences().stream().map(GraphReferenceProof::referenceId).toList());
      verify(drafts).snapshot(actor, "pumps", revision);

      var lost = refs.get(1);
      when(packages.get(intent, lost)).thenReturn(null);
      var failure = assertThrows(GraphException.class,
          () -> service.active(actor, "pumps", revision, plan.planFingerprint()));
      assertEquals("GRAPH_PLAN_PACKAGE_UNPROTECTED", failure.code());
      verify(drafts, times(2)).snapshot(actor, "pumps", revision);
    }
  }
}
