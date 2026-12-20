package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.sdk.PointResources;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 读取权限只在一次图分析中有效。同一冻结引用只读一次，不向其他算子投影成员数据。 */
public final class GraphPointBindings {
  public interface Reader {
    AssetBindingSnapshot read(String bearer, SnapshotRef reference, Duration remaining)
        throws IOException, InterruptedException;
  }

  private static final String INPUT = "gewu.point.input";
  private static final String ASSOCIATION = "gewu.member.association";
  private final Reader reader;

  public GraphPointBindings(Reader reader) {
    this.reader = reader;
  }

  record Result(Map<Identity, Context> contexts, Map<String, GraphSemanticAnalyzer.Issue> failures) {}

  Result prepare(String bearer, Identity space, LogicalGraph graph, Context base, long deadline)
      throws InterruptedException {
    var contexts = new HashMap<Identity, Context>();
    var failures = new LinkedHashMap<String, GraphSemanticAnalyzer.Issue>();
    var references = new HashMap<String, SnapshotRef>();
    var loaded = new HashMap<SnapshotRef, AssetBindingSnapshot>();
    var unavailable = new HashSet<SnapshotRef>();
    for (var node : graph.nodes()) {
      var id = new Identity(node.nodeId());
      contexts.put(id, base);
      var type = node.packageBinding().operatorType();
      if (!INPUT.equals(type) && !ASSOCIATION.equals(type)) continue;
      var input = INPUT.equals(type);
      var config = GraphDocuments.read(node.configJson());
      String port = input ? "reading" : "sample";
      String field = input ? config.path("fieldPath").asString("fieldPath") : "snapshot";
      var ref = config.path("snapshot");
      String code = "SNAPSHOT_MISMATCH";
      if (!ref.isObject()) {
        code = "BINDING_MISSING";
      } else if (space.value().equals(ref.path("spaceId").asString(""))) {
        try {
          var key = new SnapshotRef(space, new Identity(text(ref, "groupId")),
              new Revision(text(ref, "revision")), new PackageDigest(text(ref, "contentDigest")));
          references.put(node.nodeId(), key);
          if (!loaded.containsKey(key) && !unavailable.contains(key)) {
            var remaining = Duration.ofNanos(deadline - System.nanoTime());
            try {
              if (remaining.toMillis() < 1) throw new IOException();
              loaded.put(key, reader.read(bearer, key, remaining));
            } catch (IOException offline) {
              unavailable.add(key);
            }
          }
          var snapshot = loaded.get(key);
          if (unavailable.contains(key)) code = "NODE_RESOLUTION_UNAVAILABLE";
          else if (snapshot != null && key.equals(snapshot.ref())) {
            var relation = PointResources.relation(snapshot, input ? Set.of("group.read", "stream.read") : Set.of("group.read"));
            if (matches(config, relation, input)) {
              contexts.put(id, new Context(base.revision(), Map.of(key.groupId(), relation)));
              continue;
            }
            if (!input) code = "MEMBERS_CHANGED";
          }
        } catch (IllegalArgumentException invalid) {
          // 引用格式、摘要或测点类型不符，禁止转用当前版本。
        }
      }
      failures.put(node.nodeId(), new GraphSemanticAnalyzer.Issue(code, node.nodeId(), null, port, field, null));
    }

    // 同形读数也可能来自另一份快照。保留关联配置，要求用户确认后再同步。
    for (var edge : graph.edges()) {
      var from = edge.from().nodeId();
      var to = edge.to().nodeId();
      if ("reading".equals(edge.from().portId()) && "sample".equals(edge.to().portId())
          && references.containsKey(from) && references.containsKey(to)
          && !failures.containsKey(from) && !references.get(from).equals(references.get(to))) {
        failures.putIfAbsent(to, new GraphSemanticAnalyzer.Issue("SNAPSHOT_MISMATCH", to,
            edge.edgeId(), "sample", "snapshot", null));
      }
    }
    return new Result(contexts, failures);
  }

  private static String text(JsonNode value, String key) {
    return value.path(key).asString("");
  }

  private static boolean matches(JsonNode config, ResourceSnapshot relation, boolean input) {
    var fields = relation.description().values();
    var points = (PublicValue.ObjectValue) fields.get("points");
    if (points.values().size() != 2) return false;
    if (input) {
      return List.of("sourceInstanceId", "streamId", "streamRevision", "parserRevision", "templatePointId", "fieldPath")
          .stream().allMatch(key -> ((PublicValue.TextValue) fields.get(key)).value().equals(text(config, key)));
    }
    var members = config.path("members");
    return relation.resourceId().value().equals(text(config, "groupId")) && members.isArray() && members.size() == 2
        && !members.get(0).equals(members.get(1))
        && members.valueStream().allMatch(id -> points.values().containsKey(id.asString("")));
  }
}
