package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.PartitionDelivery.*;
import io.gewu.platform.control.application.PointRunObservations.Run;
import io.gewu.platform.control.domain.PointDiagnosis;
import io.gewu.platform.control.domain.PointDiagnosis.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 按已提交前缀增量维护每泵最后时间。读者串行推进自己的游标，不占用分区锁做反序列化或远程读取。 */
final class PointRunView {
  private record Rejection(Permit permit, Boundary before, Input input, Failure failure) {}

  private final Run run;
  private final PartitionCoordinator control;
  private final Supplier<Release> latest;
  private final Map<Identity, Long> times = new HashMap<>();
  private long eventTime = Long.MIN_VALUE;
  private long applied;
  private Rejection rejected;

  PointRunView(Run run, PartitionCoordinator control, Supplier<Release> latest) {
    this(run, control, latest, null, List.of());
  }

  PointRunView(Run run, PartitionCoordinator control, Supplier<Release> latest,
               Boundary inheritedStart, List<PointGroup.Sample> samples) {
    this.run = run;
    this.control = control;
    this.latest = Objects.requireNonNull(latest);
    var start = control.observe().start();
    var key = start.partition();
    var release = run.running();
    var ref = release.snapshot().ref();
    var digest = PlanningFingerprint.of("point-group-mean-v1", List.of(List.of(ref, release.validityMillis())));
    if (!key.spaceId().equals(ref.spaceId()) || !key.partitionId().equals(ref.groupId())
        || !key.version().equals(release.version())
        || !(inheritedStart == null ? start.frameDigest().equals(digest) : start.equals(inheritedStart))
        || io.gewu.platform.control.domain.RunStart.isDebugIdentity(key.runScope().value())) {
      throw new IllegalArgumentException("POINT_RUN_MISMATCH");
    }
    for (var sample : samples) {
      times.put(sample.asset(), sample.time());
      eventTime = Math.max(eventTime, sample.time());
    }
  }

  synchronized void failed(Identity worker, Permit permit, Boundary before, Input input, Failure reason) {
    control.verifyFailure(worker, permit, before, input);
    requireSource(input.trigger());
    rejected = new Rejection(permit, before, input, Objects.requireNonNull(reason));
  }

  private void requireSource(Trigger trigger) {
    var snapshot = run.running().snapshot();
    if (!snapshot.ref().groupId().equals(trigger.groupId())
        || !snapshot.stream().ref().sourceInstanceId().equals(trigger.sourceInstance())
        || !snapshot.template().pointCode().equals(trigger.itemId())) {
      throw new IllegalStateException("POINT_TRIGGER_MISMATCH");
    }
  }

  private void advance(long end) {
    while (applied < end) {
      var update = control.committed(applied + 1).update();
      var trigger = update.input().trigger();
      requireSource(trigger);
      var sample = WorkerPreparationCodec.read(PartitionUpdate.decode(update.delta()), PointGroup.Sample.class);
      if (trigger.offset() != sample.position() || trigger.sourcePartition() != sample.partition()
          || !run.running().snapshot().bindings().containsKey(sample.asset()) || sample.time() < eventTime) {
        throw new IllegalStateException("POINT_DELTA_MISMATCH");
      }
      eventTime = sample.time();
      times.put(sample.asset(), eventTime);
      applied++;
    }
  }

  private Map<String, String> scope(Permit permit) {
    var key = permit.partition();
    return Map.of("operationId", run.operation(), "runScope", key.runScope().value(),
        "groupId", key.partitionId().value(), "version", key.version().value(),
        "ownerEpoch", Long.toString(permit.ownerEpoch()));
  }

  private static Map<String, String> identity(Progress progress) {
    var d = progress.delivery();
    var result = new HashMap<>(Map.of("targetId", d.target().targetId().value(),
        "bindingVersion", d.target().bindingVersion().value(), "outputId", d.result().outputId().value(),
        "effectId", d.effectId().value(), "payloadDigest", d.payloadDigest().value()));
    if (progress.state() == State.UNKNOWN) result.put("attemptId", progress.attempt().attemptId().value());
    return result;
  }

  Map<String, String> delivery(Status status) {
    var p = status.progress();
    if (!run.running().targets().contains(p.delivery().target())) throw new IllegalStateException("POINT_TARGET_MISMATCH");
    return deliveryIdentity(status);
  }

  static Map<String, String> deliveryIdentity(Status status) {
    var p = status.progress();
    var item = identity(p);
    item.put("state", status.hold() == Hold.NONE ? p.state().name() : status.hold().name());
    if (p.receiptId() != null) {
      item.put("receiptId", p.receiptId().value());
      var d = p.delivery();
      item.put("attemptId", new Attempt(d.target(), d.effectId(), d.payloadDigest(), p.attemptNo()).attemptId().value());
    }
    return item;
  }

  Status unconfirmed(Map<String, String> query) {
    var observation = control.observe();
    for (var status : observation.deliveries()) {
      if (status.progress().state() != State.UNKNOWN || status.hold() != Hold.NONE) continue;
      var expected = identity(status.progress());
      expected.putAll(scope(observation.permit()));
      expected.put("spaceId", run.scope().space());
      if (expected.equals(query)) return status;
    }
    throw PointRunObservations.missing();
  }

  Map<String, Object> snapshot() {
    var published = latest.get();
    var changes = run.running().changes(published);
    var row = current();
    row.put("latestVersion", published == null ? null : published.version().value());
    row.put("changes", changes);
    return row;
  }

  private synchronized Map<String, Object> current() {
    var observed = control.observe();
    var permit = observed.permit();
    var head = observed.head();
    var key = head.partition();
    advance(head.commitSeq());

    // 换主或后续成功提交使旧失败失效。失败输入与上一个已提交帧的来源和状态分开呈现。
    if (rejected != null && (!rejected.permit().equals(permit) || !rejected.before().equals(head))) rejected = null;
    var trigger = rejected != null ? rejected.input().trigger()
        : applied == 0 ? null : control.committed(applied).frame().input().trigger();
    var members = PointDiagnosis.members(run.running(), times, eventTime);
    var missing = members.stream().filter(Member::missing).map(Member::assetId).collect(Collectors.joining("、"));
    var deliveries = observed.deliveries().stream().map(this::delivery).toList();
    var state = List.of("CONFLICT", "REJECTED", "UNKNOWN", "PENDING", "ACKNOWLEDGED").stream()
        .filter(value -> deliveries.stream().anyMatch(item -> value.equals(item.get("state"))))
        .findFirst().orElse("NONE");
    var nodes = run.nodes();
    var failedNode = rejected == null ? null : rejected.failure().node(nodes);
    String calculation = rejected != null ? "FAILED" : missing.isEmpty() ? "NORMAL" : "WAITING";
    String cause = "NONE", reason = "", node = null;
    if (rejected != null) {
      cause = "FAILED";
      node = failedNode;
      reason = rejected.failure().reason + "（" + rejected.failure().name() + "）";
    } else if (!missing.isEmpty()) {
      cause = "MISSING";
      node = nodes.associate();
      reason = "等待 " + missing + " 的有效采样，全员有效后计算均温";
    } else if (!state.equals("NONE") && !state.equals("ACKNOWLEDGED")) {
      cause = state;
      node = nodes.output();
      var targets = deliveries.stream().filter(item -> state.equals(item.get("state")))
          .map(item -> item.get("targetId")).collect(Collectors.joining("、"));
      reason = "目标 " + targets + switch (state) {
        case "PENDING" -> " 的结果已提交，等待发布";
        case "UNKNOWN" -> " 尚未确认原尝试，请查证回执";
        case "REJECTED" -> " 已拒绝交付，请人工核实";
        default -> " 回执证据冲突，请人工核实";
      };
    }

    var row = new LinkedHashMap<String, Object>(scope(permit));
    row.put("observedAt", Instant.now().toString());
    row.put("title", run.title());
    row.put("graphId", run.running().graph().value());
    row.put("controlRevision", Long.toString(permit.ownerEpoch()));
    row.put("instance", rejected == null ? "RUNNING" : "FAILED");
    row.put("calculation", calculation);
    row.put("commit", rejected != null ? "NOT_COMMITTED" : applied == 0 ? "NONE" : "COMMITTED");
    row.put("delivery", state);
    row.put("cause", cause);
    row.put("reason", reason);
    row.put("nodeId", node);
    row.put("nodes", nodes.states(calculation, state, failedNode));
    row.put("edges", nodes.edges());
    row.put("members", members);
    row.put("deliveries", deliveries);
    row.put("deliveryBacklog", Long.toString(observed.outstanding()));
    if (trigger != null) row.put("eventId", trigger.triggerId().value());
    row.put("sources", trigger == null ? List.of() : List.of(Map.of("sourceInstance", trigger.sourceInstance().value(),
        "sourcePartition", trigger.sourcePartition(), "offset", Long.toString(trigger.offset()))));
    row.put("frames", applied == 0 ? List.of() : List.of(Map.of("stageId", key.stageId().value(),
        "partitionId", key.partitionId().value(), "commitSeq", Long.toString(applied),
        "nextPosition", Long.toString(head.nextPosition()), "frameDigest", head.frameDigest().value(), "state", "COMMITTED")));
    for (var field : List.of("actions", "history", "queues", "recovery")) row.put(field, List.of());
    return row;
  }
}
