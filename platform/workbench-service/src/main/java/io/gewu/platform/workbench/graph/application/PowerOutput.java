package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

/** HTTP 接收完整的积分事件，目录须明确允许全部原字段。缺测时保留原空值、原因、覆盖和质量。 */
public final class PowerOutput {
  private PowerOutput() {}

  private static final JsonNode FIELDS = read("""
      {"field":{"type":"STRING"},"direction":{"type":"STRING"},"start":{"type":"TIMESTAMP"},
       "end":{"type":"TIMESTAMP"},"sampleId":{"type":"STRING"},"sampleTime":{"type":"TIMESTAMP"},
       "validUntil":{"type":"TIMESTAMP"},"coveredMillis":{"type":"INT64"},"missingMillis":{"type":"INT64"},
       "quality":{"type":"STRING"},"reason":{"type":"STRING"},"area":{"type":"DECIMAL:38:6","unit":"kW*ms"},
       "confirmed":{"type":"DECIMAL:30:6","unit":"kWh"},"full":{"type":"DECIMAL:30:6","unit":"kWh"}}
      """);

  /** 浏览器仅选择目标和修订。目录不可见时不披露当前版本或授权范围。 */
  static HttpReceipt select(JsonNode selection, ScenarioAssets assets, ScenarioWindowSource.Approval source,
                            Map<String, JsonNode> directory) {
    exact(selection, "id", "bindingRevision");
    var id = new Identity(string(selection, "id"));
    var revision = new Revision(string(selection, "bindingRevision"));
    var target = resolve(directory.get(id.value()), assets.selection().groupId(), assets.members());
    if (assets.selection().kind() != ScenarioForms.Kind.POWER || source == null || source.power() == null
        || target == null) throw new GraphException("POWER_TARGET_UNAPPROVED", 403);
    if (!revision.equals(target.bindingRevision())) throw new GraphException("POWER_TARGET_VERSION_CHANGED", 409);
    return target;
  }

  /** 只从服务端已授权目录重建，不采信原图自报的资源摘要。 */
  private static HttpReceipt resolve(JsonNode row, String group, Collection<String> members) {
    if (row == null || !"HTTP".equals(string(row, "kind")) || !group.equals(string(row, "objectId"))
        || !FIELDS.equals(row.get("fields")) || row.has("minIntervalMillis") || row.has("maxBytes")
        || row.has("maxMembers") || row.path("acceptsMembers").asBoolean(false))
      return null;
    if (row.has("memberIds")) {
      var selected = new HashSet<String>();
      row.path("memberIds").forEach(item -> selected.add(item.stringValue()));
      if (!selected.equals(Set.copyOf(members))) return null;
    }
    var id = string(row, "id");
    var version = string(row, "bindingRevision");
    var config = read(write(Map.of("target", id, "kind", "HTTP", "bindingRevision", version)));
    var resource = OutputTargets.resolve(Map.of(id, row), config);
    if (resource == null || !resource.permittedActions().equals(Set.of("result.publish"))) return null;
    return new HttpReceipt(resource.resourceId(), new Revision(version), resource.contentDigest());
  }

  static boolean approved(DraftInput input, ScenarioForms.Scope scope, ScenarioAssets assets,
                          Map<String, JsonNode> directory) {
    if (input.terminals().size() != 1 || scope.targets().size() != 1) return false;
    var receipt = input.terminals().get(0).receipt();
    var target = scope.targets().get(0);
    return receipt != null && target.id().equals(receipt.targetId().value())
        && target.bindingRevision().equals(receipt.bindingRevision().value())
        && receipt.equals(resolve(directory.get(target.id()), scope.selection().groupId(), assets.members()));
  }
}
