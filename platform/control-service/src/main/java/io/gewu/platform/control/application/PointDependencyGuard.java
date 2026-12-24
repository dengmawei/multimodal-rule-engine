package io.gewu.platform.control.application;

import static io.gewu.platform.control.client.ControlJson.text;

import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.PointProduction;
import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.PointDependencies;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionPlanCodec.Frozen;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 仅供正式发布宿主使用。宿主先核权并固定图修订、计划和当前目标目录，浏览器不能提交冻结凭据。 */
public final class PointDependencyGuard {
  private final PointProduction registry;

  public PointDependencyGuard(AssetManagement assets) {
    registry = assets.production();
  }

  public record Selection(String targetJson, Set<String> excludedAssets, Set<String> createAssets) {
    public Selection {
      excludedAssets = Set.copyOf(excludedAssets);
      createAssets = Set.copyOf(createAssets);
    }
  }

  public record Publication(String graphId, String graphRevision, String directoryRevision,
                            Frozen frozen, Map<String, Selection> byNode, String previousRequest) {
    public Publication {
      byNode = Map.copyOf(byNode);
    }
  }

  public Check preview(Access access, Publication publication) {
    return registry.previewChange(access, compile(access, publication));
  }

  /** 原请求同文重试查证。结果未知时保持预留，不能另起请求或自动撤销。 */
  public String reserve(Access access, String request, Publication publication) {
    return registry.reserveChange(access, request, compile(access, publication));
  }

  public String decide(Access access, String request, boolean commit) {
    return registry.decide(access, request, commit);
  }

  static Change compile(Access access, Publication publication) {
    access.check(true);
    var space = access.space().value();
    var plan = ExecutionPlanCodec.read(publication.frozen);
    if (!SamplingPlan.uses(plan)) throw new IllegalArgumentException("POINT_PLAN_REQUIRED");
    var graph = new PointDependencies(space, plan);
    var remaining = new HashMap<>(publication.byNode);
    var writes = new ArrayList<Write>();
    for (var spec : plan.nodes()) {
      if (spec.role() != Role.SINK) continue;
      var target = spec.resourceSnapshots().values().iterator().next();
      if (!target.permittedActions().contains("point.write")) continue;
      var id = spec.resolved().nodeId().value();
      var selection = remaining.remove(id);
      if (selection == null) throw conflict();

      var row = verifyTarget(space, target, selection.targetJson);
      var field = graph.output(id);
      var definition = row.path("fields").path(field.targetField());
      var scope = row.path("pointScope");
      var members = new HashSet<String>();
      int before = writes.size();
      for (var member : scope.path("members")) {
        var asset = text(member, "assetId");
        if (!members.add(asset)) throw conflict();
        if (selection.excludedAssets.contains(asset)) continue;

        // 目录只限定允许的真实点，边种类由计划导出，不允许少报触发或状态更新。
        var inputs = graph.inputs(field, asset);
        var allowed = new HashSet<Key>();
        for (var input : member.path("inputs")) allowed.add(key(input.path("point")));
        var actual = new HashSet<Key>();
        for (var input : inputs) actual.add(input.point());
        if (!allowed.equals(actual)) throw conflict();

        writes.add(new Write(key(member), text(scope, "pointCode"), text(definition, "type"),
            text(definition, "unit"), selection.createAssets.contains(asset), id, field.targetField(),
            text(row, "bindingRevision"), inputs));
      }
      if (before == writes.size() || !members.containsAll(selection.excludedAssets)
          || !members.containsAll(selection.createAssets)
          || !Collections.disjoint(selection.excludedAssets, selection.createAssets)) throw conflict();
    }
    if (!remaining.isEmpty() || writes.isEmpty()) throw conflict();

    var projected = new Plan(publication.graphId, publication.graphRevision, publication.directoryRevision, writes);
    access.check(true);
    return new Change(projected, publication.previousRequest, publication.frozen.digest());
  }

  // 与工作台 OutputTargets.resolve 共用摘要协议，目标范围没有下发给算子，须从获准目录原文复核。
  private static JsonNode verifyTarget(String space, ResourceSnapshot target, String json) {
    var row = ControlJson.read(json.getBytes(StandardCharsets.UTF_8), JsonNode.class);
    if (!space.equals(text(row, "spaceId"))) throw new SecurityException("SCOPE_DENIED");
    if (!target.resourceId().value().equals(text(row, "id")) || !row.has("pointScope")) throw conflict();

    var fields = new TreeMap<String, JsonNode>();
    row.properties().forEach(entry -> {
      if (!Set.of("id", "pointScope").contains(entry.getKey())) fields.put(entry.getKey(), entry.getValue());
    });
    var canonical = new ConfigurationJsonCodec().canonicalize(ControlJson.write(fields));
    var digest = PlanningFingerprint.of("result-output-point-scope-v1",
        List.of(target.resourceId(), canonical.fingerprint(), ControlJson.write(row.path("pointScope"))));
    if (!digest.equals(target.contentDigest()) || !canonical.value().equals(target.description())) throw conflict();
    return row;
  }

  private static Key key(JsonNode value) {
    return new Key(text(value, "assetId"), text(value, "businessPointId"));
  }

  private static IllegalArgumentException conflict() {
    return new IllegalArgumentException("POINT_SCOPE_MISMATCH");
  }
}
