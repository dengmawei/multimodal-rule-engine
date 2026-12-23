package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.BusinessReading;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.GraphActor;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
import java.util.function.BiConsumer;

/** 同步、有限输入的均温试算。只借用冻结计划和授权快照，不持有消费、提交或交付客户端。 */
public final class PointTrials {
  public record Sample(String deviceId, String assetId, String businessPointId, String pointCode,
                       int position, String sampleTime, double temperature) {
    static Sample of(BusinessReading value) {
      var reading = value.reading();
      return new Sample(reading.deviceId().value(), value.assetId().value(), value.binding().businessPointId().value(),
          reading.field().pointCode().value(), Math.toIntExact(reading.source().position()),
          Long.toString(reading.timestampMillis()), ((Float64Value) reading.value()).value());
    }
  }

  public record Member(String assetId, String status, Sample sample) {}
  public record Target(String id, String bindingRevision) {}
  public record Output(String groupId, double meanC, String ruleVersion, List<Target> targets) {}
  public record Step(int position, String raw, Sample reading, List<Member> members,
                     boolean complete, Double meanC, Output output) {}
  public record Report(String graphId, String graphRevision, String planFingerprint, String selectedNodeId,
                       String groupId, String snapshotDigest, List<Step> steps) {}

  private final HttpPackageGraphClient permissions;
  private final GraphRunPreparation preparation;
  private final GraphWorkbenchService workbench;
  private final Clock clock;
  private final BiConsumer<GraphActor, Report> completed;

  public PointTrials(HttpPackageGraphClient permissions, GraphRunPreparation preparation,
                     GraphWorkbenchService workbench, Clock clock) {
    this(permissions, preparation, workbench, clock, (actor, report) -> {});
  }

  public PointTrials(HttpPackageGraphClient permissions, GraphRunPreparation preparation,
                     GraphWorkbenchService workbench, Clock clock,
                     BiConsumer<GraphActor, Report> completed) {
    this.completed = completed;
    this.permissions = permissions;
    this.preparation = preparation;
    this.workbench = workbench;
    this.clock = clock;
  }

  public Report run(String bearer, String space, String graph, Revision revision, PackageDigest fingerprint,
                    String selected, List<String> messages) {
    var actor = permissions.authorizeDebug(bearer, space, true);
    if (messages.isEmpty() || messages.size() > 32
        || messages.stream().anyMatch(s -> s.getBytes(StandardCharsets.UTF_8).length > 4096))
      throw new GraphException("TRIAL_INPUT_LIMIT", 400);

    var plan = preparation.forDebug(actor, graph, revision, fingerprint).plan();
    PointAdmission.requireTemperatureChain(plan);
    var scope = PointAdmission.scope(plan, space);
    var snapshots = workbench.recheckPointPlan(bearer, actor, graph, revision, plan);
    var snapshot = snapshots.get(scope.reference());
    if (snapshot == null || !new HashSet<>(scope.members()).equals(new HashSet<>(
        snapshot.members().stream().map(Identity::value).toList()))) throw new GraphException("SNAPSHOT_MISMATCH", 409);

    var steps = replay(scope, snapshot, selected, messages);
    if (actor.validUntilMillis() <= clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED", 401);

    var report = new Report(graph, revision.value(), fingerprint.value(), selected, scope.reference().groupId().value(),
        scope.reference().contentDigest().value(), steps);
    // 单节点截止不能签发整图证据。回调只取得已完成执行的服务端报告，不接收客户端的成功标记。
    if (selected == null) completed.accept(actor, report);
    return report;
  }

  /** 只允许按本图的真实节点 ID 截止。关联只组装集合，均温阶段才调用 finish，输出仅投影意图。 */
  private static List<Step> replay(PointAdmission.Scope scope, AssetBindingSnapshot snapshot,
                                   String selected, List<String> messages) {
    var configs = new HashMap<String, ObjectValue>();
    String stop = selected == null ? "gewu.result.output" : null;
    for (var spec : scope.plan().nodes()) {
      var node = spec.resolved();
      configs.put(node.operatorType(), node.canonicalConfig().value());
      if (node.nodeId().value().equals(selected)) stop = node.operatorType();
    }
    if (stop == null) throw new GraphException("TRIAL_NODE_UNKNOWN", 400);
    var config = configs.get("gewu.member.association");
    long validity = ((DecimalValue) config.values().get("validForMillis")).value().longValueExact();
    var group = new PointGroup(snapshot, validity);
    var codec = new DataStreamJsonCodec();
    var steps = new ArrayList<Step>();

    // 每次调用独占一个从零开始的虚拟分区。同值的新行仍是新采样，任何一行失败都丢弃本次状态。
    for (int i = 0; i < messages.size(); i++) {
      String raw = messages.get(i);
      List<DataStreamContract.Reading> readings;
      try {
        readings = codec.parse(snapshot.stream(), 0, i, raw);
      } catch (IllegalArgumentException malformed) {
        throw new GraphException("TRIAL_MESSAGE_INVALID", 422);
      }
      var device = readings.get(0).deviceId();
      if (snapshot.bindings().values().stream().noneMatch(b -> b.deviceId().equals(device))) {
        steps.add(new Step(i, raw, null, List.of(), false, null, null));
        continue;
      }
      var update = group.resolve(readings);
      var reading = Sample.of(update);
      if (stop.equals("gewu.point.input")) {
        steps.add(new Step(i, raw, reading, List.of(), false, null, null));
        continue;
      }

      PointGroup.Association set;
      try {
        set = group.associate(update);
      } catch (IllegalStateException invalid) {
        if (!"EVENT_TIME_REGRESSION".equals(invalid.getMessage())) throw invalid;
        throw new GraphException("EVENT_TIME_REGRESSION", 422);
      }
      var members = snapshot.members().stream().map(asset -> {
        var latest = group.latest(asset);
        if (latest == null) return new Member(asset.value(), "NOT_SEEN", null);
        return new Member(asset.value(), set.missing().contains(asset) ? "EXPIRED" : "VALID", Sample.of(latest));
      }).toList();
      boolean complete = set.missing().isEmpty();
      Double mean = complete && !stop.equals("gewu.member.association") ? set.finish().mean().orElseThrow() : null;
      Output output = mean != null && stop.equals("gewu.result.output")
          ? capture(configs.get(stop), scope.reference().groupId().value(), mean) : null;
      steps.add(new Step(i, raw, reading, members, complete, mean, output));
    }
    return List.copyOf(steps);
  }

  private static Output capture(ObjectValue config, String group, double mean) {
    var targets = ((ListValue) config.values().get("targets")).values().stream()
        .map(value -> (ObjectValue) value)
        .map(target -> new Target(text(target, "id"), text(target, "bindingRevision"))).toList();
    return new Output(group, mean, text(config, "ruleVersion"), targets);
  }

  private static String text(ObjectValue config, String key) {
    return ((TextValue) config.values().get(key)).value();
  }
}
