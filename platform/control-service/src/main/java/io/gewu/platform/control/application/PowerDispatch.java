package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 只接受授权目录签发的独立日志和逐设备来源证明。浏览器不能指定设备进度、日志或恢复结果。 */
public final class PowerDispatch {
  public record Approval(String tenantId, String orgId, String serviceActor, String actorId, Route route,
                         Map<String, String> deviceIssuers, List<Mark> marks, long expiresAtMillis) {
    public Approval {
      List.of(new Identity(tenantId), new Identity(orgId), new Identity(serviceActor), new Identity(actorId), route);
      deviceIssuers = Map.copyOf(deviceIssuers);
      marks = List.copyOf(marks);
      require(!marks.isEmpty(), "TRUSTED_PROGRESS_REQUIRED");
      for (var mark : marks)
        require(mark.issuer().equals(deviceIssuers.get(mark.device())), "MARKER_ISSUER_MISMATCH");
    }
  }

  /** 计算结果与目标效果独立。当前原图的审计终点不能证明目标已接收。 */
  public record Summary(String requestId, String calculation, String delivery, long nextOffset,
                        List<SamplingChannel.Stage> stages, List<String> values, long late) {}

  private record Issued(Approval approval, Start start) {}
  private final Map<Scope, Issued> issued = new ConcurrentHashMap<>();
  private final Supplier<Approval[]> approvals;
  private final Supplier<SamplingChannel.Storage[]> other;

  PowerDispatch(Supplier<Approval[]> approvals, Supplier<SamplingChannel.Storage[]> other) {
    this.approvals = approvals;
    this.other = other;
  }

  private Approval approved(Scope scope, ManagedRunHost.Policy policy) {
    var rows = approvals.get();
    var allowed = Arrays.stream(rows).filter(row -> scope.space().value().equals(row.route().spaceId())
        && scope.run().value().equals(row.route().operationId())).toList();
    if (allowed.isEmpty()) throw new RunStartException("POWER_CHANNEL_UNAVAILABLE", 409);
    require(allowed.size() == 1 && scope.rules().equals(PowerPlan.RULE), "POWER_CHANNEL_CONFLICT");
    var approval = allowed.get(0);
    if (!policy.matches(scope) || !policy.tenantId().equals(approval.tenantId())
        || !policy.orgId().equals(approval.orgId()) || !policy.serviceActor().equals(approval.serviceActor())
        || !policy.actorId().equals(approval.actorId()) || approval.expiresAtMillis() <= System.currentTimeMillis())
      throw new SecurityException("POWER_CHANNEL_DENIED");

    var route = approval.route();
    require(Arrays.stream(rows).filter(row -> route.clusterId().equals(row.route().clusterId())
        && route.journalId().equals(row.route().journalId())).count() == 1
        && Arrays.stream(other.get()).noneMatch(row -> route.clusterId().equals(row.clusterId())
            && route.journalId().equals(row.journalId())), "JOURNAL_BINDING_CONFLICT");
    return approval;
  }

  Start dispatch(Scope scope, ManagedRunHost.Policy policy, Identity request, SamplingLifecycle.Ready ready,
                 WorkerPreparation.Receipt receipt, State state, long until, SampleResultPolicy fields, boolean execute) {
    var approval = approved(scope, policy);
    fields.requireField("confirmed");
    var previous = issued.get(scope);
    if (previous == null && !execute) throw new RunStartException("CHANNEL_NOT_OBSERVED", 404);
    if (previous != null) {
      require(previous.approval().equals(approval) && previous.start().requestId().equals(request.value())
          && previous.start().receipt().equals(receipt), "CHANNEL_APPROVAL_CHANGED");
      return previous.start();
    }

    var start = new Start(ready.worker().identity(), receipt, request.value(), approval.route(),
        EventDispatch.writers(ready, state), approval.marks(), Math.min(until, approval.expiresAtMillis()));
    start.requireSource(ready.command(), ready.inputs().snapshot());
    require(issued.putIfAbsent(scope, new Issued(approval, start)) == null, "CHANNEL_APPROVAL_CHANGED");
    return start;
  }

  boolean current(Scope scope, ManagedRunHost.Policy policy) {
    var row = issued.get(scope);
    return row == null || row.start().until() > System.currentTimeMillis()
        && row.approval().equals(approved(scope, policy));
  }

  boolean matches(Scope scope, Start start) {
    var row = issued.get(scope);
    return row != null && row.start().equals(start);
  }

  boolean permits(Scope scope, RuntimeCommit.Authority owner) {
    var row = issued.get(scope);
    return row != null && row.start().writers().stream().anyMatch(w ->
        w.origin().partition().equals(owner.head().partition()) && w.epoch() == owner.ownerEpoch()
            && w.format().equals(owner.stateFormat()) && w.permit().equals(owner.permitId()));
  }

  void remove(Scope scope) { issued.remove(scope); }

  static Summary summary(Start start, Result result, SampleResultPolicy fields) {
    var route = start.route();
    var expected = new HashMap<String, Mark>();
    for (var mark : start.marks()) expected.put(mark.member(), mark);
    for (var lane : result.lanes()) {
      var mark = expected.remove(lane.branch());
      require(mark != null && lane.device().equals(mark.device()) && lane.partition() == mark.partition()
          && lane.next() == route.nextOffset() && Objects.equals(lane.progress(), mark.throughMillis())
          && !lane.idle(), "POWER_PROGRESS_MISMATCH");
    }
    require(expected.isEmpty() && result.request().equals(start.digest()) && result.nextOffset() == route.nextOffset()
        && result.stages().size() == start.writers().size() && result.late() >= 0, "CHANNEL_RECEIPT_MISMATCH");
    long count = result.stages().get(0).next();
    require(count > start.marks().size() && count <= route.maxRecords() + start.marks().size()
        && result.stages().stream().allMatch(row -> row.next() == count && row.head().commitSeq() == count),
        "POWER_PREFIX_MISMATCH");
    return new Summary(start.requestId(), "COMMITTED", "NOT_DELIVERED", result.nextOffset(),
        result.stages().stream().map(row -> new SamplingChannel.Stage(row.head(), row.next(), null)).toList(),
        result.values().stream().map(fields::projectPayload).toList(), result.late());
  }
}
