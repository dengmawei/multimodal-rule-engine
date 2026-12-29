package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import java.util.*;

import static io.gewu.platform.control.domain.RunTransfer.require;

/** 只接收独立受信来源登记的前缀证明。运行请求不能提交进度，不能用控制时钟代替成员证明。 */
public final class AlarmDispatch {
  private AlarmDispatch() {}

  /** 已派发且无结果的旁路只能查询原号。未接只读查证前保持未知，不能再次派发。 */
  static void requireAdvance(boolean execute, AlarmChannel.Start prior) {
    if (!execute && prior == null) throw new RunStartException("CHANNEL_NOT_OBSERVED", 404);
    if (!execute || prior != null && prior.delivery() != null)
      throw new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
  }

  /** 新图的旁路需在同一条审批中精确绑定主体和原请求，来源证明本身不授予目标写权。 */
  public record DeliveryApproval(String tenantId, String orgId, String serviceActor, String actorId,
                                 AlarmChannel.Delivery binding) {
    public DeliveryApproval {
      List.of(new Identity(tenantId), new Identity(orgId), new Identity(serviceActor), new Identity(actorId), binding);
    }

    void requireActor(Scope scope, ManagedRunHost.Policy policy, Identity request) {
      if (!scope.rules().equals(AlarmPlan.RULE) || !policy.matches(scope)
          || !policy.operations().contains(Operation.START) || policy.expiresAtMillis() <= System.currentTimeMillis()
          || !tenantId.equals(policy.tenantId()) || !orgId.equals(policy.orgId())
          || !serviceActor.equals(policy.serviceActor()) || !actorId.equals(policy.actorId())
          || !binding.requestId().equals(request.value())) throw new SecurityException("ALARM_DELIVERY_DENIED");
    }
  }

  public record Approval(String spaceId, String operationId, String fingerprint, String snapshotDigest,
                         String sourceTopicId, long nextOffset, Map<String, String> deviceIssuers,
                         List<AlarmChannel.Mark> marks, long expiresAtMillis,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         DeliveryApproval delivery,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Long continueAt) {
    public Approval(String spaceId, String operationId, String fingerprint, String snapshotDigest,
                    String sourceTopicId, long nextOffset, Map<String, String> deviceIssuers,
                    List<AlarmChannel.Mark> marks, long expiresAtMillis, DeliveryApproval delivery) {
      this(spaceId, operationId, fingerprint, snapshotDigest, sourceTopicId, nextOffset, deviceIssuers, marks,
          expiresAtMillis, delivery, null);
    }

    public Approval(String spaceId, String operationId, String fingerprint, String snapshotDigest,
                    String sourceTopicId, long nextOffset, Map<String, String> deviceIssuers,
                    List<AlarmChannel.Mark> marks, long expiresAtMillis) {
      this(spaceId, operationId, fingerprint, snapshotDigest, sourceTopicId, nextOffset, deviceIssuers, marks,
          expiresAtMillis, null);
    }

    public Approval {
      deviceIssuers = Map.copyOf(deviceIssuers);
      marks = List.copyOf(marks);
      new PackageDigest(snapshotDigest);
      require(!marks.isEmpty(), "TRUSTED_PROGRESS_REQUIRED");
      for (var mark : marks)
        require(mark.issuer().equals(deviceIssuers.get(mark.device())), "MARKER_ISSUER_MISMATCH");
    }
  }

  static Approval approved(Approval[] grants, Scope scope, SamplingChannel.Storage storage) {
    var rows = Arrays.stream(grants).filter(row -> scope.space().value().equals(row.spaceId())
        && scope.run().value().equals(row.operationId()) && storage.planFingerprint().equals(row.fingerprint())
        && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    require(rows.size() == 1 && AlarmPlan.RULE.equals(scope.rules()), "TRUSTED_PROGRESS_REQUIRED");
    return rows.get(0);
  }

  static AlarmChannel.Start issue(SamplingLifecycle.Ready ready, WorkerPreparation.Receipt receipt,
      State state, SamplingChannel.Storage route, Approval approval, long until,
      Scope scope, ManagedRunHost.Policy policy, Identity request) {
    var command = ready.command();
    var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
    require(AlarmPlan.uses(command.plan()) && route.runId().equals(command.runScope())
        && command.spaceId().equals(route.spaceId())
        && command.plan().planFingerprint().value().equals(route.planFingerprint())
        && approval.snapshotDigest().equals(snapshot.ref().contentDigest().value()), "ALARM_SOURCE_MISMATCH");

    var writers = new ArrayList<>(EventDispatch.writers(ready, state));
    var grant = approval.delivery();
    if (grant != null) {
      grant.requireActor(scope, policy, request);
      require(approval.spaceId().equals(route.spaceId()) && approval.operationId().equals(route.runId())
          && approval.fingerprint().equals(route.planFingerprint()) && approval.expiresAtMillis() > System.currentTimeMillis()
          && scope.space().value().equals(route.spaceId()) && scope.run().value().equals(route.runId())
          && state.plan() != null && !state.interrupted() && state.revision() > 0, "ALARM_DELIVERY_DENIED");
      var writer = writers.get(2);
      require(writer.index() == 2 && writer.origin().partition().equals(
          new Slot(new Identity("sustained-alarm"), new Identity("p0")).at(scope, state.plan().version())),
          "ALARM_DELIVERY_DENIED");
      writers.set(2, new SamplingChannel.Writer(writer.origin(), writer.epoch(), writer.permit(),
          writer.format(), writer.index(), state.revision()));
      until = Math.min(until, policy.expiresAtMillis());
    }
    var start = new AlarmChannel.Start(ready.worker().identity(), receipt, EventDispatch.storage(command, route),
        writers, Math.min(until, approval.expiresAtMillis()), approval.sourceTopicId(), approval.nextOffset(),
        approval.marks(), grant == null ? null : grant.binding(), approval.continueAt());
    start.requirePlan(command, snapshot);
    return start;
  }

  /** 对实际派发的原始分区逐项比对，回调不能借本运行的其他计算许可领取旁路。 */
  static void requireCallback(AlarmChannel.Start start, RuntimeCommit.Authority owner, RuntimeCommit frame,
                              Long epoch, PackageDigest bindings) {
    var writer = start.writers().stream().filter(w -> w.origin().partition().equals(owner.head().partition())
        && w.epoch() == owner.ownerEpoch() && w.permit().equals(owner.permitId())
        && w.format().equals(owner.stateFormat())).findFirst().orElseThrow(SecurityException::new);
    if (epoch != null && (start.delivery() == null || !writer.equals(start.deliveryWriter())
        || epoch != writer.deliveryEpoch() || !start.digest().equals(bindings)))
      throw new SecurityException("ALARM_DELIVERY_DENIED");
    if (frame != null) {
      frame.requireAppend(owner);
      start.requireTargets(frame);
    }
  }
}
