package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.*;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

/** 原草稿只表述编辑意向。发布时另行组装目标节点，包引用、真实点依赖、写者和防环由控制端正式签收。 */
public final class SamplingPublication {
  public record Grant(String tenantId, String orgId, String spaceId, String actorId,
                      String graphId, String graphRevision, String bindingDigest, String snapshotDigest,
                      String packageDigest, long generation, String directoryRevision,
                      Map<String, List<String>> createAssets, long expiresAtMillis) {}
  public record Prepared(GraphRunPreparation.Prepared graph, SamplingResources resources,
                         SamplingAdmission admission) {}
  record Expansion(LogicalGraph graph, Map<String, SamplingResources.Selection> points,
                   Map<String, JsonNode> targets) {}

  private final Supplier<String> grants;
  private final GraphRunPreparation preparation;

  public SamplingPublication(Supplier<String> grants, GraphRunPreparation preparation) {
    this.grants = grants;
    this.preparation = preparation;
  }

  Grant authorize(GraphActor actor, String graph, Revision revision, ScenarioForms.Scope scope) {
    if (!actor.writable() || actor.validUntilMillis() <= System.currentTimeMillis())
      throw new GraphException("ACCESS_DENIED", 403);
    var rows = Arrays.stream(decode(grants.get(), Grant[].class)).filter(row ->
        actor.tenantId().equals(row.tenantId()) && actor.orgId().equals(row.orgId())
            && actor.spaceId().equals(row.spaceId()) && actor.actorId().equals(row.actorId())
            && graph.equals(row.graphId()) && revision.value().equals(row.graphRevision())
            && scope.bindingDigest().equals(row.bindingDigest())
            && row.snapshotDigest() != null && row.snapshotDigest().equals(scope.selection().snapshotDigest())
            && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    if (rows.size() != 1) throw new GraphException("SAMPLING_PUBLICATION_DENIED", 403);
    return rows.get(0);
  }

  static void require(boolean ok) {
    if (!ok) throw new GraphException("SCENARIO_PUBLICATION_MISMATCH", 409);
  }

  /** 只接受同一输出端口的标量定稿，按原字段名检查，不推测字段或默认授权虚拟点。 */
  static Expansion expand(DraftInput draft, ScenarioForms.Scope scope, Grant grant, Map<String,JsonNode> directory) {
    var panel = read(draft.editorStateJson()).path("publicationPanel");
    exact(panel, "nodeId", "portId", "selections");
    var rows = panel.path("selections");
    String source = string(panel, "nodeId"), port = string(panel, "portId");
    require(rows.isArray() && !rows.isEmpty() && rows.size() == scope.targets().size()
        && draft.terminals().isEmpty() && draft.graph().nodes().size() + rows.size() <= 32);
    var plugin = new GraphPackageBinding(grant.packageDigest(), OutputTargets.OPERATOR, grant.generation());
    var nodes = new ArrayList<>(draft.graph().nodes());
    var edges = new ArrayList<>(draft.graph().edges());
    var points = new TreeMap<String, SamplingResources.Selection>();
    var targets = new TreeMap<String, JsonNode>();
    var creations = new HashMap<>(grant.createAssets());
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      exact(row, "target", "revision", "fields", "mode", "stage", "compare", "periodMillis", "repeat");
      var ref = scope.targets().get(i);
      var target = directory.get(ref.id());
      require(target != null && ref.id().equals(string(row, "target"))
          && ref.bindingRevision().equals(string(row, "revision"))
          && ref.bindingRevision().equals(string(target, "bindingRevision"))
          && scope.selection().groupId().equals(string(target, "objectId"))
          && "FINAL_ONLY".equals(string(row, "stage")) && row.path("repeat").isBoolean()
          && row.path("periodMillis").isNumber() && row.path("compare").isArray());
      var fields = row.path("fields");
      var specs = target.path("fields");
      require(fields.isObject() && !fields.isEmpty()
          && new HashSet<>(fields.propertyNames()).equals(new HashSet<>(specs.propertyNames())));
      var mapped = new ArrayList<Object>();
      var seen = new HashSet<String>();
      for (var name : new TreeSet<>(fields.propertyNames())) {
        var path = string(fields, name);
        require(seen.add(path) && !"MEMBERS".equals(string(specs.path(name), "type")));
        mapped.add(Map.of("source", path, "name", name, "spec", specs.path(name)));
      }

      String id = "out" + i;
      String kind = string(target, "kind"), mode = string(row, "mode");
      var config = new TreeMap<String, Object>();
      config.putAll(Map.of("sourceNode", source, "sourcePort", port, "structure", "ROW",
          "ruleVersion", "V" + grant.graphRevision(), "target", ref.id(), "kind", kind,
          "bindingRevision", ref.bindingRevision(), "publish", mode, "fields", mapped));
      var compare = new TreeSet<String>();
      for (var field : row.path("compare"))
        require(field.isString() && fields.has(field.asString()) && compare.add(field.asString()));
      require("ON_CHANGE".equals(mode) == !compare.isEmpty());
      if (!compare.isEmpty()) config.put("compare", compare);
      require(Set.of("PERIODIC", "EVERY_RESULT", "ON_CHANGE").contains(mode));
      long interval;
      try {
        interval = row.path("periodMillis").decimalValue().longValueExact();
      } catch (ArithmeticException invalid) {
        throw new GraphException("SCENARIO_PUBLICATION_MISMATCH", 409);
      }
      if ("PERIODIC".equals(mode)) {
        require(interval > 0);
        config.put("periodMillis", interval);
        config.put("repeat", row.path("repeat").asBoolean());
      } else require(interval == 0 && !row.path("repeat").asBoolean());

      if ("POINT".equals(kind)) {
        require("EVERY_RESULT".equals(mode) && target.hasNonNull("pointScope"));
        var create = creations.remove(ref.id());
        points.put(id, new SamplingResources.Selection(new Revision(grant.directoryRevision()).value(),
            write(target), List.of(), create == null ? List.of() : create));
      }
      targets.put(id, target);
      var canonical = new ConfigurationJsonCodec().canonicalize(write(config));
      nodes.add(new Node(id, plugin, canonical.json()));
      edges.add(new Edge(id + ".result", new Endpoint(source, port), new Endpoint(id, "result")));
    }
    require(creations.isEmpty());
    return new Expansion(new LogicalGraph(nodes, edges), Map.copyOf(points), Map.copyOf(targets));
  }

  Prepared verify(GraphActor actor, String graph, Revision revision, PreparedGraphSnapshot draft,
                  DraftInput original, Expansion expansion, ExecutionPlan plan, GraphPointBindings.Result resources,
                  Grant grant, SamplingAdmission admission) {
    // 输入和成员关系有各自的投影摘要，二者必须回指同一份已核权的资产快照。
    var snapshots = resources.sampling().values().stream().map(MultiRoleSnapshot::ref)
        .distinct().toList();
    require(plan != null && SamplingPlan.uses(plan) && snapshots.size() == 1);
    var snapshot = resources.sampling().values().iterator().next();
    require(snapshot.ref().contentDigest().value().equals(grant.snapshotDigest())
        && actor.spaceId().equals(snapshot.ref().spaceId().value()));
    var sinks = new HashSet<String>();
    for (var node : plan.nodes()) {
      if (node.role() != ExecutionPlan.Role.SINK) continue;
      var id = node.resolved().nodeId().value();
      var row = expansion.targets().get(id);
      require(row != null && sinks.add(id) && node.resourceSnapshots().size() == 1);
      var resource = OutputTargets.resolve(Map.of(string(row,"id"), row),
          read(expansion.graph().nodes().stream().filter(n -> id.equals(n.nodeId())).findFirst().orElseThrow().configJson()));
      require(resource != null && resource.equals(node.resourceSnapshots().get(resource.resourceId())));
    }
    require(sinks.equals(expansion.targets().keySet()));
    var references = preparation.verifyScenario(actor, graph, revision, draft, original, plan, sinks);
    return new Prepared(new GraphRunPreparation.Prepared(actor.tenantId(), actor.orgId(), actor.spaceId(),
        graph, revision, plan, references), new SamplingResources(List.of(snapshot.ref()), expansion.points()), admission);
  }
}
