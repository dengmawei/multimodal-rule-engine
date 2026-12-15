package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class NodeSamplePlanningTest {
  private final GraphDraftStore drafts = mock(GraphDraftStore.class);
  private final GraphSaveStore saves = mock(GraphSaveStore.class);
  private final PackageGraphClient packages = mock(PackageGraphClient.class);
  private final GraphWorkbenchService planner = mock(GraphWorkbenchService.class);
  private final NodeSamplePlanning service = new NodeSamplePlanning(drafts,saves,packages,planner);
  private final GraphActor actor = new GraphActor("t","o","s","user","service",Long.MAX_VALUE,true);
  private final Revision revision = new Revision("3");
  private final GraphPackageBinding pkg = new GraphPackageBinding(PackageDigest.ofBytes(new byte[]{1}).value(),"test.temperature",3);

  private PreparedGraphSnapshot saved(String graph,List<String> nodes) {
    var catalog = nodes.stream().map(id -> Map.of("nodeId",id,"packageDigest",pkg.digest(),
        "operatorType",pkg.operatorType(),"catalogGeneration","3","configJson","{}")).toList();
    var evidence = nodes.stream().map(id -> Map.of("nodeId",id,"packageDigest",pkg.digest(),"catalogGeneration","3",
        "validationAttempt","attempt","normalizedConfigJson","{}","ports",List.of())).toList();
    var snapshot = new PreparedGraphSnapshot(graph,GraphDocuments.write(Map.of("nodes",catalog,"edges",List.of())),
        "{}",GraphDocuments.write(Map.of("status","INVALID","diagnostics",List.of(),"nodes",evidence)),"INVALID");
    when(drafts.snapshot(actor,graph,revision)).thenReturn(snapshot);
    var intent = mock(GraphSaveIntent.class);
    when(intent.prepared()).thenReturn(snapshot);
    when(intent.operationId()).thenReturn(graph+"-save");
    when(intent.graphId()).thenReturn(graph);
    when(intent.spaceId()).thenReturn("s");
    when(saves.committedForRevision(actor,graph,revision)).thenReturn(intent);
    var ref = new GraphSaveReference(graph+"-save",pkg.key(),graph+"-use","request",pkg.digest(),
        pkg.operatorType(),3,"NEW","ACQUIRED","catalog","install","attempt");
    when(saves.references(graph+"-save","service")).thenReturn(List.of(ref));
    var proof = new GraphReferenceProof(graph+"-use","s",graph,pkg.digest(),pkg.operatorType(),3,"catalog","install","attempt","ACTIVE");
    when(packages.get(intent,ref)).thenReturn(proof);
    return snapshot;
  }

  @Test void incompleteRevisionAndRegisteredBoundariesProduceOnlyTheChosenNodeAndSurviveRestart() {
    var parent = saved("incomplete",List.of("keep","unselected"));
    var boundaries = saved("endpoints",List.of("source","sink","unrelated"));
    var selection = new NodeSamplePlanning.Selection(parent.fingerprint().value(),"endpoints","3",boundaries.fingerprint().value(),
        "source","out","in","out","sink","in");
    when(planner.planNodeSample(eq("bearer"),eq("s"),any())).thenAnswer(call -> {
      LogicalGraph graph = call.getArgument(2);
      assertEquals(List.of("node-sample-source","keep","node-sample-capture"),graph.nodes().stream().map(LogicalGraph.Node::nodeId).toList());
      return StagePlannerTest.planNodeSample(graph);
    });
    var frozen = service.derive("bearer",actor,"incomplete",revision,"keep",selection);
    var plan = ExecutionPlanCodec.read(frozen);
    assertEquals(3,plan.nodes().size());
    service.validateStored(actor,"incomplete",revision,"keep",selection,plan);
    verify(planner,times(1)).planNodeSample(anyString(),anyString(),any());
    verify(packages,times(4)).get(any(),any());
    verifyNoMoreInteractions(planner);
    var otherPort = new NodeSamplePlanning.Selection(parent.fingerprint().value(),"endpoints","3",boundaries.fingerprint().value(),
        "source","out","other","out","sink","in");
    assertEquals("DEBUG_NODE_PLAN_EVIDENCE_MISMATCH",assertThrows(GraphException.class,()->
        service.validateStored(actor,"incomplete",revision,"keep",otherPort,plan)).code());
    when(packages.get(any(),any())).thenReturn(null);
    assertEquals("GRAPH_PLAN_PACKAGE_UNPROTECTED",assertThrows(GraphException.class,()->
        service.validateStored(actor,"incomplete",revision,"keep",selection,plan)).code());
  }

  @Test void anotherRevisionOrAbsentNodeCannotTriggerPlanning() {
    var parent = saved("partial",List.of("operator"));
    var endpoints = saved("endpoints",List.of("source","sink"));
    var selection = new NodeSamplePlanning.Selection(parent.fingerprint().value(),"endpoints","3",parent.fingerprint().value(),
        "source","out","in","out","sink","in");
    assertNotEquals(endpoints.fingerprint(),parent.fingerprint());
    assertEquals("DEBUG_NODE_SNAPSHOT_CHANGED",assertThrows(GraphException.class,()->
        service.derive("bearer",actor,"partial",revision,"operator",selection)).code());
    verifyNoInteractions(planner);
  }
}
