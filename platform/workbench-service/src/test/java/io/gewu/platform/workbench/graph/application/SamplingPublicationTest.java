package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static org.junit.jupiter.api.Assertions.*;

class SamplingPublicationTest {
  private static final String HASH = "sha256:" + "a".repeat(64);
  private static final Revision REV = new Revision("1");
  private static final GraphActor ACTOR = new GraphActor("tenant", "org", "plant", "alice", "svc", Long.MAX_VALUE, true);
  private static final ScenarioForms.Scope SCOPE = new ScenarioForms.Scope(
      new ScenarioForms.Selection(ScenarioForms.Kind.PRESSURE, "G1", Map.of("inlet","a","outlet","b"),
          null, null, HASH), "3", HASH, null, 1, List.of(new ScenarioForms.Target("P", "7")));
  private static final SamplingPublication.Grant GRANT = new SamplingPublication.Grant(
      "tenant", "org", "plant", "alice", "graph", "1", HASH, HASH, HASH, 2, "4",
      Map.of("P", List.of("A")), Long.MAX_VALUE);
  private static final String EDITOR = """
      {"publicationPanel":{"nodeId":"calc","portId":"row","selections":[
        {"target":"P","revision":"7","fields":{"value":"dp"},"mode":"EVERY_RESULT","stage":"FINAL_ONLY",
         "compare":[],"periodMillis":0,"repeat":false}]}}
      """;
  private static final String TARGET = """
      {"id":"P","objectId":"G1","bindingRevision":"7","kind":"POINT","pointScope":{},
       "fields":{"value":{"type":"FLOAT64","unit":"MPa"}}}
      """;

  @Test void onlyCurrentExactActorAndUnambiguousApproval() {
    var valid = write(List.of(GRANT));
    var service = new SamplingPublication(() -> valid, null);
    assertEquals(GRANT, service.authorize(ACTOR, "graph", REV, SCOPE));
    for (var grants : List.of("[]", write(List.of(GRANT, GRANT)), valid.replace("alice","bob"),
        valid.replace("\"tenant\"","\"other\""), valid.replace("plant","elsewhere"),
        valid.replace(HASH, HASH.replace("aa","bb")), valid.replace(Long.toString(Long.MAX_VALUE), "1"))) {
      var denied = new SamplingPublication(() -> grants, null);
      assertEquals(403, assertThrows(GraphException.class,
          () -> denied.authorize(ACTOR, "graph", REV, SCOPE)).status());
    }
    assertThrows(GraphException.class, () -> service.authorize(ACTOR, "graph", new Revision("2"), SCOPE));
    var reader = new GraphActor("tenant", "org", "plant", "alice", "svc", Long.MAX_VALUE, false);
    assertThrows(GraphException.class, () -> service.authorize(reader, "graph", REV, SCOPE));
  }

  @Test void approvalReferencesRemainSpaceAndDigestScoped() {
    var space = new Identity("plant");
    var ref = new SnapshotRef(space, new Identity("G1"), REV, new PackageDigest(HASH));
    var bindings = new GraphPointBindings(null, () -> "", () -> "[]", List.of(ref));
    assertEquals(Set.of(ref), bindings.approved(space, "G1", HASH));
    assertTrue(bindings.approved(new Identity("other"), "G1", HASH).isEmpty());
    assertTrue(bindings.approved(space, "G2", HASH).isEmpty());
    assertTrue(bindings.approved(space, "G1", null).isEmpty());
  }

  private static SamplingPublication.Expansion expand(String editor, String target) {
    var node = new LogicalGraph.Node("calc", new GraphPackageBinding(HASH, "field.arithmetic", 1), "{}");
    var graph = new LogicalGraph(List.of(node), List.of());
    var draft = new DraftInput("edit", REV, "pressure", "{}", editor, graph, List.of());
    return SamplingPublication.expand(draft, SCOPE, GRANT, Map.of("P", read(target)));
  }

  @Test void derivesSinkAndRejectsStaleOrLossyMapping() {
    var expansion = expand(EDITOR, TARGET);
    assertEquals(2, expansion.graph().nodes().size());
    assertEquals("calc", expansion.graph().edges().get(0).from().nodeId());
    assertEquals(List.of("A"), expansion.points().get("out0").create());
    assertEquals("4", expansion.points().get("out0").directoryRevision());
    assertEquals("dp", read(expansion.graph().nodes().get(1).configJson()).path("fields").get(0).path("source").asString());
    for (var invalid : List.of(EDITOR.replace("value","unknown"), EDITOR.replace("FINAL_ONLY","PREVIEW"),
        EDITOR.replace("EVERY_RESULT","PERIODIC"), EDITOR.replace("7","8"), EDITOR.replace("false","true"),
        EDITOR.replace(":0",":0.5"), EDITOR.replace(":0",":99999999999999999999")))
      assertThrows(GraphException.class, () -> expand(invalid, TARGET));
    assertThrows(GraphException.class, () -> expand(EDITOR, TARGET.replace("G1","G2")));
    assertThrows(GraphException.class, () -> expand(EDITOR, TARGET.replace("7","8")));
  }
}
