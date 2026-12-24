package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class PressureScopeTest {
  private static final Identity SPACE = new Identity("plant");
  private static final String DIRECTORY = """
      {"spaceId":"plant","groups":[
        {"groupId":"G","revision":"3","members":["P1","P2"]},
        {"groupId":"production","revision":"1","members":["P1"]}],
       "assets":[{"assetId":"P1","revision":"4","points":[
        {"pointCode":"inlet","businessPointId":"in","type":"FLOAT64","unit":"MPa",
         "binding":{"deviceId":"D1","acquisitionPointId":"a","fieldPath":"properties.in",
                    "bindingRevision":"1","stream":{"spaceId":"plant","streamId":"s"}}},
        {"pointCode":"outlet","businessPointId":"out","type":"FLOAT64","unit":"MPa",
         "binding":{"deviceId":"D1","acquisitionPointId":"b","fieldPath":"properties.out",
                    "bindingRevision":"2","stream":{"spaceId":"plant","streamId":"s"}}}]},
        {"assetId":"P2","revision":"2","points":[]}]}
      """;
  private static final String SCOPE = """
      {"sources":[{"id":"G","revision":"3","seconds":20}],"split":false,
       "members":[{"id":"P1","groupId":"G","revision":"4","points":[["in","1"],["out","2"]],
                    "seconds":20,"source":"机组继承"}],
       "excluded":["P2"],"plans":[{"source":null,"members":["P1"]}],
       "productionGroups":[{"id":"production","revision":"1"}]}
      """;

  private static PressureScope verifyScope(String scope, String directory) {
    var input = GraphDocuments.input("request", "1", "test", "{\"nodes\":[],\"edges\":[]}",
        "{\"pressureScope\":" + scope + "}");
    return PressureScope.verify(GraphDocuments.read(input.editorStateJson()).get("pressureScope"),
        SPACE, GraphDocuments.read(directory));
  }

  private static final String INTENT = """
      {"sources":[{"id":"G","revision":"3","seconds":20}],"split":false,"excluded":[],"overrides":[]}
      """;

  @Test void preflightReportsAllBlockersAndRequiresExplicitExclusion() {
    var directory = GraphDocuments.read(DIRECTORY);
    var initial = PressureScope.preflight(GraphDocuments.read(INTENT), SPACE, directory);
    assertEquals(2, initial.total());
    assertEquals(1, initial.ready());
    assertEquals("POINT_ROLE_MISSING", initial.issues().get("P2"));
    assertNull(initial.scope());

    var confirmed = INTENT.replace("\"excluded\":[]", "\"excluded\":[\"P2\"]");
    for (String seconds : List.of("null", "20", "30")) {
      var intent = confirmed.replace("\"overrides\":[]",
          "\"overrides\":[{\"id\":\"P1\",\"seconds\":" + seconds + "}]");
      var next = PressureScope.preflight(GraphDocuments.read(intent), SPACE, directory);
      var member = PressureScope.verify(next.scope(), SPACE, directory).producers().get(0);
      assertEquals(seconds.equals("null") ? 15 : Integer.parseInt(seconds), member.seconds());
      assertEquals(seconds.equals("null") ? "恢复默认" : "单泵覆盖", member.source());
      var diff = PressureScope.compare(GraphDocuments.read(SCOPE), next.scope());
      assertEquals(List.of("P1"), diff.changed());
    }
    assertEquals("机组继承", PressureScope.preflight(GraphDocuments.read(confirmed), SPACE, directory)
        .scope().path("members").get(0).path("source").asText());
  }

  @Test void refusesToLoseExistingProducersOrAcceptUnrecognizedSettings() {
    assertThrows(GraphException.class, () -> PressureScope.confirmRemovals(GraphDocuments.read(SCOPE), null));
    for (var invalid : List.of(INTENT.replace("20", "19"), INTENT.replace("G", "X"),
        INTENT.replace("[]", "[\"P3\"]"), INTENT.replace("\"split\":false", "\"split\":1"))) {
      assertThrows(GraphException.class, () ->
          PressureScope.preflight(GraphDocuments.read(invalid), SPACE, GraphDocuments.read(DIRECTORY)));
    }
  }

  @Test void unifiedInstanceRetainsTheEntireConfirmedScopeButNoPrivileges() {
    var directory = GraphDocuments.read(DIRECTORY);
    var scope = GraphDocuments.read(SCOPE);
    var child = PressureScope.initial(scope, 0, SPACE, directory, "统一生产");
    assertEquals("PARTIAL", child.analysisState());
    assertTrue(GraphDocuments.read(child.graphJson()).path("nodes").isEmpty());
    var editor = GraphDocuments.read(child.editorStateJson());
    assertEquals(1, editor.size());
    assertEquals(verifyScope(SCOPE, DIRECTORY), PressureScope.verify(editor.get("pressureScope"), SPACE, directory));
    assertEquals(List.of("P1"), PressureScope.compare(scope, null).removed());
    assertThrows(GraphException.class, () -> PressureScope.initial(scope, 0, SPACE,
        GraphDocuments.read(DIRECTORY.replace("MPa", "kPa")), "统一生产"));
  }

  @Test void checksProductionAndKeepsExcludedConsumers() {
    var result = verifyScope(SCOPE, DIRECTORY);
    assertEquals(2, result.bindingCount());
    assertEquals(List.of(new PressureScope.Group("G", "3", 2, 1)), result.groups());
    assertEquals(List.of("P2"), result.excluded());
    assertEquals(List.of(new PressureScope.Member("P1", "G", "in", "out", 20, "机组继承")), result.producers());
  }

  @Test void refusesStaleOrFabricatedChoices() {
    for (var edit : List.of(SCOPE.replace("\"out\",\"2\"", "\"out\",\"1\""),
        SCOPE.replace("\"4\"", "\"3\""), SCOPE.replace("\"3\"", "\"2\""))) {
      assertEquals("PRESSURE_SCOPE_CHANGED", assertThrows(GraphException.class, () -> verifyScope(edit, DIRECTORY)).code());
    }
    for (var edit : List.of(SCOPE.replace("[\"P2\"]", "[]"), SCOPE.replace("[\"P2\"]", "[\"P1\"]"),
        SCOPE.replace("[\"P1\"]", "[\"P2\"]"), SCOPE.replace("20,\"source\"", "15,\"source\""),
        SCOPE.replace("20", "25"), SCOPE.replace("机组继承", "方案默认"), "{}")) {
      assertEquals("PRESSURE_SCOPE_INVALID", assertThrows(GraphException.class, () -> verifyScope(edit, DIRECTORY)).code());
    }
    for (var directory : List.of(DIRECTORY.replace("MPa", "Pa"), DIRECTORY.replace("properties.out", "properties.in"),
        DIRECTORY.replaceFirst("D1", "D2"), DIRECTORY.replaceFirst("streamId\":\"s", "streamId\":\"t"),
        DIRECTORY.replace("[\"P1\"]", "[\"P1\",\"P2\"]"))) {
      assertThrows(GraphException.class, () -> verifyScope(SCOPE, directory));
    }
  }

  @Test void distinguishesAbsentScopeDenialOutageAndCrossSpace() throws Exception {
    var reader = mock(GraphPointBindings.Reader.class);
    var bindings = new GraphPointBindings(reader);
    assertNull(bindings.pressureScope("user", SPACE, "{}"));
    verifyNoInteractions(reader);
    var editor = "{\"pressureScope\":" + SCOPE + "}";
    when(reader.directory("user", SPACE)).thenReturn(null)
        .thenThrow(new IOException()).thenReturn(GraphDocuments.read(DIRECTORY.replace("plant", "other")));
    for (int status : List.of(403, 503, 502))
      assertEquals(status, assertThrows(GraphException.class, () -> bindings.pressureScope("user", SPACE, editor)).status());
  }
}
