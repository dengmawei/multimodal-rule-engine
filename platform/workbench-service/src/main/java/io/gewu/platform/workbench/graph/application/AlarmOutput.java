package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.AlarmPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

/** 只允许受管机组原事件在 sustained-alarm.out 旁路交付，不接受自选端口、投影、地址或写权。 */
final class AlarmOutput {
  private AlarmOutput() {}

  private static final JsonNode FIELDS = fields();

  private static JsonNode fields() {
    var fields = new TreeMap<String, Object>();
    AlarmPlan.deliveryContract().fields().forEach((id, field) ->
        fields.put(id, Map.of("type", ((ValueType.Primitive) field.type()).name())));
    return read(write(fields));
  }

  static HttpReceipt select(JsonNode selection, ScenarioAssets assets, ScenarioWindowSource.Approval source,
                            Map<String, JsonNode> directory) {
    exact(selection, "id", "bindingRevision");
    var id = new Identity(string(selection, "id"));
    var revision = new Revision(string(selection, "bindingRevision"));
    if (assets.selection().kind() != ScenarioForms.Kind.ALARM || source == null
        || !AlarmPlan.TYPES.get(0).equals(source.binding().operatorType()))
      throw new GraphException("ALARM_TARGET_UNAPPROVED", 403);

    var target = OutputTargets.fullEvent(directory.get(id.value()), assets.selection().groupId(), assets.members(), FIELDS);
    if (target == null) throw new GraphException("ALARM_TARGET_UNAPPROVED", 403);
    if (!revision.equals(target.bindingRevision())) throw new GraphException("ALARM_TARGET_VERSION_CHANGED", 409);
    return target;
  }

  static boolean approved(HttpReceipt delivery, ScenarioAssets assets, Map<String, JsonNode> directory) {
    return delivery.equals(OutputTargets.fullEvent(directory.get(delivery.targetId().value()),
        assets.selection().groupId(), assets.members(), FIELDS));
  }

  static Map<String, String> document(HttpReceipt delivery) {
    return Map.of("targetId", delivery.targetId().value(), "bindingRevision", delivery.bindingRevision().value(),
        "resourceDigest", delivery.resourceDigest().value());
  }

  /** 原图只认固定五节点、四条交换和一个计数审计。资源原件随每次预检、保存及发布重新解析。 */
  static HttpReceipt readDelivery(JsonNode row, LogicalGraph graph, List<TerminalSpec> terminals, String editor) {
    exact(row, "targetId", "bindingRevision", "resourceDigest");
    var delivery = new HttpReceipt(new Identity(string(row, "targetId")), new Revision(string(row, "bindingRevision")),
        new PackageDigest(string(row, "resourceDigest")));
    var scope = ScenarioForms.scope(editor);
    var target = new ScenarioForms.Target(delivery.targetId().value(), delivery.bindingRevision().value());
    var state = read(editor);
    var edges = ScenarioForms.edges(ScenarioForms.Kind.ALARM);
    edges.add(ScenarioForms.ALARM_EDGE);
    var count = new TerminalSpec(new PortRef(new Identity("count"), new Identity("out")), TerminalMode.DISCARD_AUDITED);
    if (scope == null || scope.selection().kind() != ScenarioForms.Kind.ALARM
        || !scope.targets().equals(List.of(target)) || state.has("publicationPanel")
        || !state.at("/scenarioPlan/targets").equals(read(write(List.of(target))))
        || !terminals.equals(List.of(count)) || graph.nodes().size() != AlarmPlan.IDS.size()
        || graph.edges().size() != edges.size() || !Set.copyOf(edges).equals(Set.copyOf(graph.edges())))
      throw new IllegalArgumentException("ALARM_TARGET_MISMATCH");
    var ids = new HashSet<String>();
    for (var node : graph.nodes()) {
      var index = AlarmPlan.IDS.indexOf(node.nodeId());
      if (index < 0 || !ids.add(node.nodeId()) || !node.packageBinding().operatorType().equals(AlarmPlan.TYPES.get(index)))
        throw new IllegalArgumentException("ALARM_CHAIN_REQUIRED");
    }
    return delivery;
  }

  /** 历史面板只记录过编辑意图。原引用可原样保留，不能新增单边目标或将原旁路降为旧面板。 */
  static void checkEdit(DraftInput input, PreparedGraphSnapshot previous) {
    if (input.alarmDelivery() != null || input.graph().nodes().stream()
        .noneMatch(n -> AlarmPlan.TYPES.get(0).equals(n.packageBinding().operatorType()))) return;
    var editor = read(input.editorStateJson());
    var scope = editor.path("scenarioPlan");
    if (!"ALARM".equals(scope.at("/selection/kind").asString(""))
        || scope.path("targets").isEmpty() && !editor.has("publicationPanel")) return;

    var before = read(previous.editorStateJson());
    if (read(previous.graphJson()).has("alarmDelivery")
        || !scope.path("targets").equals(before.at("/scenarioPlan/targets"))
        || !scope.path("selection").equals(before.at("/scenarioPlan/selection"))
        || !Objects.equals(editor.get("publicationPanel"), before.get("publicationPanel")))
      throw new GraphException("ALARM_TARGET_MISMATCH", 422);
  }
}
