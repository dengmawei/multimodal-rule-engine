package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GraphPointBindingsTest {
  private final Identity space = new Identity("plant-a");
  private final Identity group = new Identity("G1");
  private final Context base = new Context(new Revision("1"), Map.of());

  private AssetBindingSnapshot snapshot() throws IOException {
    try (var file = getClass().getResourceAsStream("/point-contracts/v1/snapshot-1.json")) {
      var ref = new SnapshotRef(space, group, new Revision("1"),
          new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
      return new AssetBindingSnapshotJsonCodec().read(new String(file.readAllBytes(), StandardCharsets.UTF_8),
          ref, new ReadScope(space, Set.of(group)));
    }
  }

  private LogicalGraph graph(String ref) {
    String digest = "sha256:" + "a".repeat(64);
    var input = new LogicalGraph.Node("input", new GraphPackageBinding(digest, "gewu.point.input", 2), """
        {"sourceInstanceId":"topic-instance-7","streamId":"pump-temperature","streamRevision":"1",
         "parserRevision":"3","templatePointId":"pump.driveTemperature","fieldPath":"properties.de","snapshot":%s}
        """.formatted(ref));
    var associate = new LogicalGraph.Node("associate", new GraphPackageBinding(digest, "gewu.member.association", 2),
        "{\"groupId\":\"G1\",\"members\":[\"P101\",\"P102\"],\"snapshot\":" + ref + "}");
    var mean = new LogicalGraph.Node("mean", new GraphPackageBinding(digest, "gewu.set.mean", 2), "{}");
    return new LogicalGraph(List.of(input, associate, mean), List.of(new LogicalGraph.Edge("a",
        new LogicalGraph.Endpoint("input","reading"), new LogicalGraph.Endpoint("associate","sample"))));
  }

  private GraphPointBindings.Result prepare(GraphPointBindings.Reader reader, String ref) throws InterruptedException {
    return new GraphPointBindings(reader).prepare("current", space, graph(ref), base,
        System.nanoTime() + Duration.ofSeconds(5).toNanos());
  }

  private String reference() throws IOException {
    return GraphDocuments.read(new AssetBindingSnapshotJsonCodec().write(snapshot())).path("ref").toString();
  }

  @Test void shareOnlyWithinRequestAndLimitEachGrant() throws Exception {
    var count = new AtomicInteger();
    var snapshot = snapshot();
    GraphPointBindings.Reader reader = (token, ref, remaining) -> {
      assertEquals("current", token);
      assertEquals(snapshot.ref(), ref);
      count.incrementAndGet();
      return snapshot;
    };
    var result = prepare(reader, reference());
    assertTrue(result.failures().isEmpty());
    var contexts = result.contexts();
    assertEquals(Set.of("group.read","stream.read"),
        contexts.get(new Identity("input")).resources().get(group).permittedActions());
    assertEquals(Set.of("group.read"), contexts.get(new Identity("associate")).resources().get(group).permittedActions());
    assertTrue(contexts.get(new Identity("mean")).resources().isEmpty());
    assertEquals(1, count.get());
    prepare(reader, reference());
    assertEquals(2, count.get());
  }

  @Test void missingDeniedMismatchAndUnavailableStayDistinct() throws Exception {
    GraphPointBindings.Reader forbidden = (token, ref, remaining) -> fail("must not read");
    var missing = prepare(forbidden, "null").failures().get("input");
    assertEquals("BINDING_MISSING", missing.code());
    assertEquals("reading", missing.portId());
    assertEquals("properties.de", missing.fieldPath());
    assertEquals(2, prepare(forbidden, reference().replace("plant-a", "other")).failures().size());
    assertEquals(2, prepare((token, ref, remaining) -> null, reference()).failures().size());
    assertEquals(2, prepare((token, ref, remaining) -> snapshot(),
        reference().replace("\"1\"", "\"2\"")).failures().size());
    var offline = prepare((token, ref, remaining) -> { throw new IOException(); }, reference());
    assertEquals("NODE_RESOLUTION_UNAVAILABLE", offline.failures().get("input").code());
  }
}
