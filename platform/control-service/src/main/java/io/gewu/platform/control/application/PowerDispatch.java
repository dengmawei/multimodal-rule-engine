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
                         Map<String, String> deviceIssuers, List<Mark> marks, long expiresAtMillis,
                         Delivery delivery) {
    public Approval(String tenantId, String orgId, String serviceActor, String actorId, Route route,
                    Map<String, String> deviceIssuers, List<Mark> marks, long expiresAtMillis) {
      this(tenantId, orgId, serviceActor, actorId, route, deviceIssuers, marks, expiresAtMillis, null);
    }

    public Approval {
      List.of(new Identity(tenantId), new Identity(orgId), new Identity(serviceActor), new Identity(actorId), route);
      deviceIssuers = Map.copyOf(deviceIssuers);
      marks = List.copyOf(marks);
      require(!marks.isEmpty(), "TRUSTED_PROGRESS_REQUIRED");
      for (var mark : marks)
        require(mark.issuer().equals(deviceIssuers.get(mark.device())), "MARKER_ISSUER_MISMATCH");
    }
  }

  /** 计算确认与目标确认独立。只展示原事件对应的状态，内部帧、载荷摘要和回执正文不向浏览器投影。 */
  public record Effect(String eventId, String effectId, String status) {}
  public record Summary(String requestId, String calculation, String delivery, long nextOffset,
                        List<SamplingChannel.Stage> stages, List<String> values, long late, List<Effect> effects) {}

  private record Issued(Approval approval, Start start) {}
  private final Map<Scope, Issued> issued = new ConcurrentHashMap<>();
  private final Supplier<Approval[]> approvals;
  private final Supplier<SamplingChannel.Storage[]> other;
  private final PartitionAuthority partitions;

  PowerDispatch(Supplier<Approval[]> approvals, Supplier<SamplingChannel.Storage[]> other) {
    this(approvals, other, null);
  }

  PowerDispatch(Supplier<Approval[]> approvals, Supplier<SamplingChannel.Storage[]> other,
                PartitionAuthority partitions) {
    this.partitions = partitions;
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

  /** 预览与派发共用来源及目标核验。这里只组装已批准的请求，不签租约或记录派发。 */
  boolean canStart(Scope scope, ManagedRunHost.Policy policy, Identity request, SamplingLifecycle.Ready ready,
                   WorkerPreparation.Receipt receipt, State state, long until, SampleResultPolicy fields) {
    var approval = approved(scope, policy);
    fields.requireField("confirmed");
    var candidate = prepare(approval, request, ready, receipt, state, until);
    var prior = issued.get(scope);
    require(prior == null || prior.approval().equals(approval) && prior.start().equals(candidate),
        "CHANNEL_APPROVAL_CHANGED");
    return prior == null;
  }

  private static Start prepare(Approval approval, Identity request, SamplingLifecycle.Ready ready,
                               WorkerPreparation.Receipt receipt, State state, long until) {
    var writers = new ArrayList<>(EventDispatch.writers(ready, state));
    if (approval.delivery() != null) {
      var integral = writers.get(1);
      writers.set(1, new SamplingChannel.Writer(integral.origin(), integral.epoch(), integral.permit(),
          integral.format(), integral.index(), state.revision()));
    }
    var start = new Start(ready.worker().identity(), receipt, request.value(), approval.route(),
        writers, approval.marks(), Math.min(until, approval.expiresAtMillis()), approval.delivery());
    start.requireSource(ready.command(), ready.inputs().snapshot());
    return start;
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

    var start = prepare(approval, request, ready, receipt, state, until);
    if (start.delivery() != null) {
      // 仅显式推进可首次签租约。摘要覆盖原图、端点、逐设备证明、固定会话和交付代次。
      var writer = start.writers().get(1);
      partitions.issue(scope, writer.authority(), new PartitionAuthority.Lease(start.host(),
          writer.deliveryEpoch(), start.until(), start.digest()));
    }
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

  void requireCallback(Scope scope, RuntimeCommit.Authority owner, RuntimeCommit frame,
                       Long epoch, PackageDigest bindings) {
    var row = issued.get(scope);
    if (row == null || !permits(scope, owner)) throw new SecurityException();
    var start = row.start();
    var integral = start.writers().get(1);
    if (epoch != null && (start.delivery() == null || !owner.head().partition().equals(integral.origin().partition())
        || epoch != integral.deliveryEpoch() || !start.digest().equals(bindings))) throw new SecurityException();
    if (frame != null) {
      start.requireTargets(frame);
      if (start.delivery() != null && owner.head().partition().equals(integral.origin().partition()))
        partitions.checkDelivery(scope, start.host(), owner, integral.deliveryEpoch(), start.digest());
    }
  }

  static Summary summary(Start start, Result result, SampleResultPolicy fields) {
    return summary(start, result, fields, ignored -> false);
  }

  static Summary summary(Start start, Result result, SampleResultPolicy fields,
                         java.util.function.Predicate<RuntimeCommit.Boundary> committed) {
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
    var effects = PowerSettlement.verify(start, result, committed);
    var delivery = effects.isEmpty() ? "NOT_DELIVERED"
        : effects.stream().anyMatch(e -> "UNKNOWN".equals(e.status())) ? "UNKNOWN"
        : effects.stream().allMatch(e -> "ACKNOWLEDGED".equals(e.status())) ? "DELIVERED" : "PENDING";
    return new Summary(start.requestId(), "COMMITTED", delivery, result.nextOffset(),
        result.stages().stream().map(row -> new SamplingChannel.Stage(row.head(), row.next(), null)).toList(),
        result.values().stream().map(fields::projectPayload).toList(), result.late(), effects);
  }
}
