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
