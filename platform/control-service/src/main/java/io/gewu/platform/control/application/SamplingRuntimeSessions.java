package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.EventChannel;
import io.gewu.platform.plan.AlarmPlan;
import io.gewu.platform.plan.MeterPlan;
import io.gewu.platform.plan.MeterChannel;
import io.gewu.platform.plan.PowerChannel;
import io.gewu.platform.plan.PowerPlan;
import io.gewu.platform.plan.AlarmChannel;
import io.gewu.platform.plan.AlarmDeliveryCall;
import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.SamplingValidity;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.function.Supplier;
import static java.nio.charset.StandardCharsets.UTF_8;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.gewu.platform.control.application.SamplingRuntimeWire.*;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 受管运行绑定到已正式启动的采样父槽。父槽失效、独立授权撤销、会话重启均禁止沿用写权。 */
public final class SamplingRuntimeSessions {
  private record Active(Scope scope, Identity actor, SamplingRuntimePlanner.Candidate candidate,
                        Prepared prepared, long until, List<AutoCloseable> attachments, AtomicBoolean stopped) {}

  private final SamplingRuntimePlanner planner;
  private final WorkerPreparationAuthority worker;
  private final ManagedRunHost host;
  private final ManagedRunLifecycle runs;
  private final PartitionAuthority partitions;
  private final Map<String, Active> sessions = new ConcurrentHashMap<>();
  private final Supplier<SamplingChannel.Storage[]> channels;
  private final Supplier<PointRunObservations> observations;
  private final Supplier<SourceObservation> source;
  private final io.gewu.platform.control.domain.SampleResultPolicy fields;
  private record Signed(Active active, State state, Identity request, AlarmDeliveryLedger alarmLedger) {}
  private final PowerDispatch power;
  private final Map<Scope, Signed> decisions = new ConcurrentHashMap<>();
  private final Map<Scope, SamplingChannel.Start> dispatched = new ConcurrentHashMap<>();
  private final Map<Scope, Long> quiescing = new ConcurrentHashMap<>();
  private final Map<Scope, Long> executing = new ConcurrentHashMap<>();
  private final Map<Scope, SamplingChannel.Result> results = new ConcurrentHashMap<>();
  private record AlarmRun(SamplingChannel.Storage route, AlarmDispatch.Approval approval, AlarmChannel.Start start) {}
  private final Supplier<AlarmDispatch.Approval[]> markers;
  private final Map<Scope, AlarmRun> alarms = new ConcurrentHashMap<>();
  private final Map<Scope, AlarmChannel.Result> alarmResults = new ConcurrentHashMap<>();
  private record MeterRun(SamplingChannel.Storage route, MeterDispatch.Approval approval, MeterChannel.Start start) {}
  private final Supplier<MeterDispatch.Approval[]> meterProofs;
  private final Map<Scope, MeterRun> meters = new ConcurrentHashMap<>();
  private final Map<Scope, MeterChannel.Result> meterResults = new ConcurrentHashMap<>();
  private final Supplier<EventDispatch.Approval[]> cutoffs;
  private record Dispatch(SamplingChannel.Storage route, EventDispatch.Approval approval, EventChannel.Start start) {}
  private final Map<Scope, Dispatch> events = new ConcurrentHashMap<>();
  private final Map<Scope, EventChannel.Result> audited = new ConcurrentHashMap<>();

  public SamplingRuntimeSessions(SamplingRuntimePlanner planner, WorkerPreparationAuthority worker,
                                 ManagedRunHost host, ManagedRunLifecycle runs, PartitionAuthority partitions,
                                 Supplier<PointRunObservations> observations,
                                 Supplier<SourceObservation> source,
                                 io.gewu.platform.control.domain.SampleResultPolicy fields,
                                 Supplier<SamplingChannel.Storage[]> channels,
                                 Supplier<EventDispatch.Approval[]> cutoffs,
                                 Supplier<AlarmDispatch.Approval[]> markers,
                                 Supplier<MeterDispatch.Approval[]> meterProofs) {
    this(planner, worker, host, runs, partitions, observations, source, fields, channels, cutoffs, markers,
        meterProofs, () -> new PowerDispatch.Approval[0]);
  }

  public SamplingRuntimeSessions(SamplingRuntimePlanner planner, WorkerPreparationAuthority worker,
                                 ManagedRunHost host, ManagedRunLifecycle runs, PartitionAuthority partitions,
                                 Supplier<PointRunObservations> observations, Supplier<SourceObservation> source,
                                 io.gewu.platform.control.domain.SampleResultPolicy fields,
                                 Supplier<SamplingChannel.Storage[]> channels, Supplier<EventDispatch.Approval[]> cutoffs,
                                 Supplier<AlarmDispatch.Approval[]> markers, Supplier<MeterDispatch.Approval[]> meterProofs,
                                 Supplier<PowerDispatch.Approval[]> approvals) {
    this.power = new PowerDispatch(approvals, channels, partitions);
    this.meterProofs = meterProofs;
    this.markers = markers;
    this.cutoffs = cutoffs;
    this.observations = observations;
    this.source = source;
    this.fields = fields;
    this.channels = channels;
    this.planner = planner;
    this.worker = worker;
    this.host = host;
    this.runs = runs;
    this.partitions = partitions;
  }

  /** 先取固定 Worker 的实际编码声明，再被动预留，第二次独立回读持久原点。此阶段没有写权。 */
  private Prepared reserve(SamplingRuntimePlanner.Candidate candidate, Identity version) {
    var ready = candidate.ready();
    if (SamplingProtection.auditOnly(ready.command().plan())) {
      boolean alarm = AlarmPlan.uses(ready.command().plan());
      boolean meter = MeterPlan.uses(ready.command().plan());
      var key = new EventChannel.Key(ready.worker().identity(), ready.command());
      var format = worker.format(key);
      require(key.host().sdkDigest().equals(format.packageDigest().value()), "SDK_MISMATCH");
      var plan = candidate.compiled();
      if (PowerPlan.uses(plan.graph())) {
        var roles = ready.inputs().snapshot();
        var request = new PowerChannel.Reserve(key.host(), key.command(), version, format, plan.fingerprint(),
            plan.partitions().digest(), plan.partitions().payload(), ready.inputs().admission().receipts(),
            roles.ref(), new AssetBindingSnapshotJsonCodec().writeRoles(roles), candidate.target(),
            candidate.profile().capacity());
        var prepared = worker.reserve(request);
        prepared.receipt().require(key.command());
        // 先独立回读两个零原点。控制事务再由 TransferChecks 逐包、逐分区、逐业务键核实恢复组。
        require(WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(prepared.receipt().state())
            && key.host().equals(prepared.reservation().session())
            && prepared.reservation().slots() == PowerPlan.IDS.size()
            && prepared.origins().size() == PowerPlan.IDS.size()
            && prepared.origins().stream().allMatch(row -> format.equals(row.format())
                && row.head().commitSeq() == 0 && row.positions().equals(Map.of("input", 0L)))
            && prepared.equals(worker.origins(key)), "PARTITION_RESTORE_MISMATCH");
        return Prepared.event(prepared);
      }
      var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
      var prepared = meter
          ? worker.reserve(new MeterChannel.Reserve(key.host(), key.command(), version, format, plan.fingerprint(),
              plan.partitions().digest(), plan.partitions().payload(), ready.inputs().admission().receipts(),
              snapshot.ref(), new AssetBindingSnapshotJsonCodec().write(snapshot), candidate.target(),
              candidate.profile().capacity()))
          : alarm
          ? worker.reserve(new AlarmChannel.Reserve(key.host(), key.command(), version, format, plan.fingerprint(),
              plan.partitions().digest(), plan.partitions().payload(), ready.inputs().admission().receipts(),
              snapshot.ref(), new AssetBindingSnapshotJsonCodec().write(snapshot), candidate.target(),
              candidate.profile().capacity()))
          : worker.reserve(new EventChannel.Reserve(key.host(), key.command(), version, format, plan.fingerprint(),
              plan.partitions().digest(), plan.partitions().payload(), ready.inputs().admission().receipts(),
              snapshot.ref(), new AssetBindingSnapshotJsonCodec().write(snapshot), candidate.target(),
              candidate.profile().capacity()));
      prepared.receipt().require(key.command());
      require(WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(prepared.receipt().state())
          && key.host().equals(prepared.reservation().session()) && prepared.origins().size() == (meter ? 4 : alarm ? 5 : 3)
          && prepared.origins().stream().allMatch(row -> format.equals(row.format()))
          && prepared.equals(worker.origins(key)), "PARTITION_RESTORE_MISMATCH");
      return Prepared.event(prepared);
    }
    var key = new Key(ready.worker().identity(), ready.command());
    var format = worker.format(key);
    require(key.host().sdkDigest().equals(format.packageDigest().value()), "SDK_MISMATCH");
    var plan = candidate.compiled();
    var snapshot = ready.inputs().snapshot();
    var request = new Reserve(key.host(), key.command(), version, format, plan.fingerprint(),
        plan.partitions().digest(), plan.partitions().payload(), ready.inputs().admission().receipts(),
        snapshot.ref(), new AssetBindingSnapshotJsonCodec().writeRoles(snapshot), candidate.target());
    var prepared = worker.reserve(request);
    prepared.receipt().require(key.command());
    require(WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(prepared.receipt().state())
        && key.host().equals(prepared.reservation().session())
        && !prepared.origins().isEmpty() && prepared.origins().stream().allMatch(row -> format.equals(row.format()))
        && prepared.equals(worker.origins(key)), "PARTITION_RESTORE_MISMATCH");
    return prepared;
  }

  private boolean live(Active active) {
    return authorized(active) && planner.current(active.candidate());
  }

  /** 父摘要已按空间批量取回冻结头，不逐行再查父表。必须仍是原命令的本机整组写者。 */
  boolean auditCurrent(Scope scope, SamplingLifecycle.Head parent, State control) {
    var gate = parent.gate();
    if (gate == null || gate.validUntilMillis() <= System.currentTimeMillis() || control.interrupted()
        || control.plan() == null || control.grants().isEmpty()) return false;
    var active = sessions.get(gate.commandId());
    var signed = decisions.get(scope);
    if (active == null || signed == null || active != signed.active()
        || !scope.equals(active.scope()) || !control.equals(signed.state())) return false;

    var candidate = active.candidate();
    var ready = candidate.ready();
    var frozen = ready.current();
    if (!SamplingProtection.auditOnly(ready.command().plan()) || !gate.equals(frozen.gate())
        || !parent.state().scope().equals(frozen.state().scope())
        || !parent.state().operation().equals(scope.run().value())
        || !parent.state().run().equals(frozen.state().run())
        || !control.plan().version().value().equals(parent.state().run().version())
        || !control.plan().fingerprint().equals(candidate.compiled().fingerprint())
        || !control.grants().stream().allMatch(g -> gate.host().equals(g.worker()))) return false;
    try {
      return authorized(active) && planner.approved(candidate);
    } catch (SecurityException | RunStartException | io.gewu.platform.control.domain.RunTransfer.Refused denied) {
      return false;
    }
  }

  private boolean authorized(Active active) {
    if (active.stopped().get() || System.currentTimeMillis() >= active.until()) return false;
    var policy = host.policy(active.scope(), active.actor());
    if (PowerPlan.RULE.equals(active.scope().rules()) && !power.current(active.scope(), policy)) return false;
    var dispatch = dispatched.get(active.scope());
    var alarm = alarms.get(active.scope());
    if (alarm != null && alarm.approval().delivery() != null) {
      var signed = decisions.get(active.scope());
      if (signed == null || signed.active() != active) return false;
      alarm.approval().delivery().requireActor(active.scope(), policy, signed.request());
    }
    if (alarm != null && (alarm.start().until() <= System.currentTimeMillis()
        || !alarm.route().equals(storage(active.scope()))
        || !alarm.approval().equals(AlarmDispatch.approved(markers.get(), active.scope(), alarm.route()))))
      return false;
    var meter = meters.get(active.scope());
    if (meter != null && (meter.start().until() <= System.currentTimeMillis()
        || !meter.route().equals(storage(active.scope()))
        || !meter.approval().equals(MeterDispatch.approved(meterProofs.get(), active.scope(), meter.route()))))
      return false;
    var event = events.get(active.scope());
    if (event != null && (event.start().until() <= System.currentTimeMillis()
        || !event.route().equals(storage(active.scope()))
        || !event.approval().equals(EventDispatch.approved(cutoffs.get(), active.scope(), event.route()))))
      return false;
    return policy.operations().contains(Operation.START)
        && (dispatch == null || dispatch.storage().equals(storage(active.scope())));
  }

  private void release(SamplingLifecycle.Ready ready) {
    if (SamplingProtection.auditOnly(ready.command().plan()))
      worker.release(new EventChannel.Key(ready.worker().identity(), ready.command()));
    else worker.release(new Key(ready.worker().identity(), ready.command()));
  }

  /** 撤权事务已落定，立刻停领。不能在撤权路径等待在途回调、远端释放或证据清理。 */
  void stop(Scope scope) {
    sessions.values().stream().filter(active -> active.scope().equals(scope))
        .forEach(active -> active.stopped().set(true));
  }

  /** 只回收本机停稳的原槽。失联保留同一命令等待复查，不触碰计算原件及交付历史。 */
  public void reclaim() {
    for (var active : sessions.values()) {
      if (!active.stopped().get() && System.currentTimeMillis() < active.until()) continue;
      active.stopped().set(true);
      try {
        synchronized (active) {
          var ready = active.candidate().ready();
          var id = ready.command().commandId();
          if (sessions.get(id) != active) continue;
          for (var attachment : active.attachments()) attachment.close();
          active.attachments().clear();
          decisions.remove(active.scope());
          dispatched.remove(active.scope());
          quiescing.remove(active.scope());
          results.remove(active.scope());
          events.remove(active.scope());
          audited.remove(active.scope());
          alarms.remove(active.scope());
          alarmResults.remove(active.scope());
          meters.remove(active.scope());
          meterResults.remove(active.scope());
          power.remove(active.scope());
          var original = worker.query(ready.command());
          if (original != null && !WorkerPreparation.Receipt.CLOSED.equals(original.state())) {
            require(original.equals(active.prepared().receipt()), "WORKER_SESSION_CONFLICT");
            release(ready);
          }
          sessions.remove(id, active);
        }
      } catch (Exception pending) {
        org.slf4j.LoggerFactory.getLogger(getClass()).warn("采样分区原槽释放待查 {}", pending.getClass().getSimpleName());
      }
    }
  }

  /** 只有原运行、原版本、编译指纹及当前主体完全相符才允许签发。未知时保留原预留，禁止自动换请求。 */
  synchronized Decision start(String bearer, Scope scope, Identity actor, Identity request,
                              ManagedRunCommands.Confirmation input, long until) {
    require(input.operation() == Operation.START && "0".equals(input.revision()) && Boolean.TRUE.equals(input.confirmed()),
        "OPERATOR_CONFIRMATION_REQUIRED");
    var policy = host.policy(scope, actor);
    require(policy.operations().contains(Operation.START), "RUN_PREPARATION_REQUIRED");
    var candidate = planner.forOperation(bearer, scope.space().value(), scope.run().value());
    var ready = candidate.ready();
    var parent = ready.current().state();
    var compiled = candidate.compiled();
    require(scope.rules().equals(compiled.graph().rules()) && scope.space().equals(compiled.space())
        && parent.run().actor().equals(actor.value()) && parent.run().version().equals(input.version())
        && compiled.fingerprint().value().equals(input.fingerprint()), "PUBLISHED_PLAN_MISMATCH");

    var version = new Identity(input.version());
    var session = ready.worker().identity();
    var command = new Command(scope, request, 0, Operation.START, version, compiled.fingerprint(),
        session, null, null, true);
    var previous = runs.lookup(actor, command);
    if (previous.isPresent()) return previous.get();
    require(!sessions.containsKey(ready.command().commandId()), "WORKER_SESSION_CONFLICT");
    var prepared = reserve(candidate, version);
    var images = new HashMap<Slot, Image>();
    for (var origin : prepared.origins()) {
      var partition = origin.head().partition();
      require(images.put(new Slot(partition.stageId(), partition.partitionId()), origin.initial()) == null,
          "DUPLICATE_PARTITION");
    }
    var proof = new ManagedRunLifecycle.Evidence(compiled, new PackageDigest(session.sdkDigest()),
        prepared.origins().get(0).format(), MeterDispatch.calendars(compiled.graph()),
        prepared.reservation(), Map.of(), images,
        prepared.restoreBytes());
    var active = new Active(scope, actor, candidate, prepared,
        Math.min(ready.expiresAtMillis(), Math.min(until, policy.expiresAtMillis())), new ArrayList<>(),
        new AtomicBoolean());
    try (var ignored = host.prepare(actor, command, proof, () -> live(active))) {
      var ledger = AlarmPlan.RULE.equals(scope.rules()) && compiled.graph().alarmDelivery() != null
          ? partitions.alarmLedger() : null;
      var decision = ledger == null ? runs.execute(actor, command) : runs.execute(actor, command, ledger);
      if (!Operation.START.name().equals(decision.result())) {
        release(ready);
        return decision;
      }
      synchronized (active) {
        sessions.put(ready.command().commandId(), active);
        try {
          for (var grant : decision.state().grants())
            active.attachments().add(host.attach(session, grant.origin().head().partition(), () -> live(active)));
          // 全部分区已登记才允许只读摘要关联这次签发。
          decisions.put(scope, new Signed(active, decision.state(), request, ledger));
        } catch (RuntimeException partial) {
          active.stopped().set(true);
          throw partial;
        }
      }
      return decision;
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception unknown) {
      throw new RunStartException("MANAGED_RESULT_UNKNOWN", 503);
    }
  }

  private SamplingChannel.Storage storage(Scope scope) {
    var authorized = Arrays.stream(channels.get()).filter(row -> scope.space().value().equals(row.spaceId())
        && scope.run().value().equals(row.runId())).toList();
    require(authorized.size() == 1, "CHANNEL_APPROVAL_REQUIRED");
    var storage = authorized.get(0);
    require(Arrays.stream(channels.get()).filter(row -> row.clusterId().equals(storage.clusterId())
        && row.journalId().equals(storage.journalId())).count() == 1, "JOURNAL_BINDING_CONFLICT");
    return storage;
  }


  Object advance(String bearer, Scope scope, ManagedRunHost.Policy policy, boolean execute) {
    return advance(bearer, scope, policy, execute, null);
  }

  /** 每段重新鉴权并核对原修订。段号只能重查当前段或接续已核账的结果，不能跳过未知响应。 */
  Object advance(String bearer, Scope scope, ManagedRunHost.Policy policy, boolean execute, Long number) {
    return advance(bearer, scope, policy, execute, number, null);
  }

  private record Rechecked(Signed signed, SamplingRuntimePlanner.Candidate fresh,
                           long entered, long validating, long validated) {}

  private Rechecked recheck(String bearer, Scope scope, ManagedRunHost.Policy policy) {
    // 调用方已核验观察、样本和本次命令权限。本机索引只用于拒绝，不代替下方完整的原修订重验。
    long entered = System.nanoTime();
    var signed = decisions.get(scope);
    require(signed != null && policy.matches(scope), "RUN_PREPARATION_REQUIRED");
    var active = signed.active();
    var owner = active.candidate().ready().current().state().scope();
    require(active.actor().value().equals(policy.actorId()) && active.scope().equals(scope)
        && owner.tenant().equals(policy.tenantId()) && owner.org().equals(policy.orgId())
        && owner.space().equals(policy.spaceId()) && owner.service().equals(policy.serviceActor())
        && !active.stopped().get() && System.currentTimeMillis() < active.until(), "RUN_PREPARATION_REQUIRED");

    long validating = System.nanoTime();
    var fresh = planner.forOperation(bearer, scope.space().value(), scope.run().value());
    long validated = System.nanoTime();
    require(sessions.get(fresh.ready().command().commandId()) == active && decisions.get(scope) == signed && live(active)
        && active.candidate().compiled().fingerprint().equals(fresh.compiled().fingerprint()),
        "RUN_PREPARATION_REQUIRED");
    return new Rechecked(signed, fresh, entered, validating, validated);
  }

  /** 画布只读同一次 START 已批准的通道。重验不安装写者、不登记派发，也不调用 Worker。 */
  ManagedRunCommands.ChannelApproval approval(String bearer, Scope scope, ManagedRunHost.Policy policy) {
    var checked = recheck(bearer, scope, policy);
    var signed = checked.signed();
    var active = signed.active();
    var fresh = checked.fresh();
    var ready = fresh.ready();
    var command = ready.command();
    var graph = fresh.compiled().graph();

    synchronized (active) {
      require(decisions.get(scope) == signed && live(active) && scope.rules().equals(graph.rules()),
          "RUN_PREPARATION_REQUIRED");
      boolean resident = false;
      boolean canStart;
      if (PowerPlan.uses(graph)) {
        canStart = power.canStart(scope, policy, signed.request(), ready, active.prepared().receipt(),
            signed.state(), active.until(), fields);
      } else {
        var route = storage(scope);
        require(route.planFingerprint().equals(ready.current().state().run().fingerprint())
            && (route.continuous() || route.endOffsetExclusive() == null), "CHANNEL_APPROVAL_REQUIRED");
        for (var point : SamplingProtection.outputs(ready.current().state().run()))
          fields.requireField(point.field());

        resident = route.continuous();
        if (AlarmPlan.uses(graph)) {
          require(!resident, "CHANNEL_APPROVAL_REQUIRED");
          fields.requireField("transition");
          var approval = AlarmDispatch.approved(markers.get(), scope, route);
          AlarmDispatch.issue(ready, active.prepared().receipt(), signed.state(), route, approval,
              active.until(), scope, policy, signed.request());
          canStart = !alarms.containsKey(scope);
        } else if (io.gewu.platform.plan.EventPlan.uses(graph)) {
          require(!resident, "CHANNEL_APPROVAL_REQUIRED");
          fields.requireField("mean");
          var approval = EventDispatch.approved(cutoffs.get(), scope, route);
          EventDispatch.issue(ready, active.prepared().receipt(), signed.state(), route, approval, active.until());
          canStart = !events.containsKey(scope);
        } else {
          require(!MeterPlan.uses(graph) && (!resident || !SamplingProtection.auditOnly(graph)),
              "CHANNEL_APPROVAL_REQUIRED");
          if (route.validitySourceKey() != null)
            SamplingValidity.profile(graph, ready.inputs().snapshot(), route);
          initial(signed, fresh, route);
          canStart = !dispatched.containsKey(scope);
        }
      }

      require(decisions.get(scope) == signed && live(active), "RUN_PREPARATION_EXPIRED");
      return new ManagedRunCommands.ChannelApproval(scope.rules().value(), scope.run().value(),
          command.graphId(), command.graphRevision(), ready.current().state().run().version(),
          fresh.compiled().fingerprint().value(), signed.request().value(), resident ? "RESIDENT" : "CHANNEL", canStart);
    }
  }

  Object advance(String bearer, Scope scope, ManagedRunHost.Policy policy, boolean execute,
                 Long number, SamplingChannel.Action action) {
    var checked = recheck(bearer, scope, policy);
    var signed = checked.signed();
    var active = signed.active();
    var fresh = checked.fresh();
    long entered = checked.entered();
    long validating = checked.validating();
    long validated = checked.validated();
    // 功率拥有独立通道。常驻操作和分段请求不得隐式推进功率图。
    if (PowerPlan.uses(fresh.compiled().graph())) {
      require(action == null && number == null, "CHANNEL_APPROVAL_REQUIRED");
      synchronized (active) {
        require(live(active), "RUN_PREPARATION_EXPIRED");
        var start = power.dispatch(scope, policy, signed.request(), fresh.ready(), active.prepared().receipt(),
            signed.state(), active.until(), fields, execute);
        checkPower(start, start.digest());
        // 未决答复只能按原派发重查。只读路径在固定 Worker 上也没有推进权限。
        var result = execute ? worker.advance(start) : worker.original(start);
        checkPower(start, start.digest());
        verifyHeads(scope, start.host(), start.writers(), result.stages());
        var integral = start.writers().get(1).authority();
        var committed = partitions.committed(scope, start.host(), integral, PowerSettlement.frames(result));
        var summary = PowerDispatch.summary(start, result, fields, committed::contains);
        require(live(active), "RUN_PREPARATION_EXPIRED");
        return summary;
      }
    }
    var storage = storage(scope);
    for (var point : SamplingProtection.outputs(fresh.ready().current().state().run()))
      fields.requireField(point.field());
    require(storage.planFingerprint().equals(fresh.ready().current().state().run().fingerprint()),
        "CHANNEL_APPROVAL_REQUIRED");
    if (number != null && number.equals(executing.get(scope)))
      throw new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
    synchronized (active) {
      require(live(active), "RUN_PREPARATION_EXPIRED");
      require((action != null) == storage.continuous()
          && (number == null) == (storage.endOffsetExclusive() == null)
          && (number == null || !SamplingProtection.auditOnly(fresh.compiled().graph())),
          "CHANNEL_APPROVAL_REQUIRED");
      if (action != null) {
        require(!MeterPlan.uses(fresh.compiled().graph()) && !AlarmPlan.uses(fresh.compiled().graph())
            && !io.gewu.platform.plan.EventPlan.uses(fresh.compiled().graph()), "CHANNEL_APPROVAL_REQUIRED");
        if (action == SamplingChannel.Action.VALIDITY)
          org.slf4j.LoggerFactory.getLogger(getClass()).info(
              "resident-validity-check run={} revisionNanos={} beforeReadNanos={}",
              storage.runId(), validated - validating, System.nanoTime() - entered);
        return resident(signed, fresh, storage, action, number);
      }
      if (MeterPlan.uses(fresh.compiled().graph())) return meter(active, storage, execute);
      if (AlarmPlan.uses(fresh.compiled().graph())) return alarm(active, storage, execute);
      if (io.gewu.platform.plan.EventPlan.uses(fresh.compiled().graph())) return window(active, storage, execute);
      var dispatch = dispatched.get(scope);
      boolean lookup = false;
      if (dispatch != null) {
        require(dispatch.storage().equals(storage), "CHANNEL_APPROVAL_CHANGED");
        var prior = results.get(scope);
        if (number == null || number == dispatch.segment().number()) {
          if (prior != null) return prior;
          // 控制侧记录过派发后，仅查当前固定槽。即使原请求从未抵达，也不能靠重提开始计算。
          lookup = number != null;
          if (!execute && !lookup) throw new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
        } else {
          require(execute && prior != null && number == Math.incrementExact(dispatch.segment().number()),
              "CHANNEL_SEGMENT_CONFLICT");
          require(prior.nextOffset() < storage.endOffsetExclusive() || prior.unresolved() > 0, "CHANNEL_COMPLETE");
          dispatch = dispatch.next(prior);
          install(scope, active, dispatch);
          // 同一运行仅保留当前段的诊断持有者，不能让旧头冒充新的实时进度。
          active.attachments().removeIf(attachment -> {
            if (!(attachment instanceof ManagedStageSession previous)) return false;
            previous.close();
            return true;
          });
          results.remove(scope);
        }
      } else {
        if (!execute) throw new RunStartException("CHANNEL_NOT_OBSERVED", 404);
        require(number == null || number == 1, "CHANNEL_SEGMENT_CONFLICT");
        dispatch = initial(signed, fresh, storage);
        install(scope, active, dispatch);
      }
      SamplingChannel.Result result;
      var request = dispatch;
      // 查证只读已关账原件。与首次执行共用后续核账和摘要登记，不能重新签发或启动泵。
      if (number != null) executing.put(scope, number);
      try (var pending = lookup ? null : SamplingLive.track(observations.get(), fresh.ready(), scope, request,
          partitions, worker, () -> live(active))) {
        long sending = System.nanoTime();
        try {
          result = lookup ? worker.completed(request) : worker.advance(request);
        } catch (RunStartException failure) {
          if (number != null && failure.status() == 503)
            org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                "sampling-unknown run={} segment={} lookup={} revalidateUs={} workerUs={}",
                scope.run().value(), number, lookup ? 1 : 0, (validated - validating) / 1000,
                (System.nanoTime() - sending) / 1000);
          throw failure;
        }
        // 仅保留耗时和原命令关联，不记录许可、头、原报、目标及样本。
        org.slf4j.LoggerFactory.getLogger(getClass()).info(
            "sampling-channel run={} localUs={} revalidateUs={} ownershipUs={} workerUs={} until={} segment={} lookup={}",
            scope.run().value(), (validating - entered) / 1000, (validated - validating) / 1000,
            (sending - validated) / 1000, (System.nanoTime() - sending) / 1000, active.until(),
            number == null ? 0 : number, lookup ? 1 : 0);
      } finally {
        if (number != null) executing.remove(scope, number);
      }
      require(live(active), "RUN_PREPARATION_EXPIRED");
      require(result.request().equals(PackageDigest.ofBytes(WorkerPreparationCodec.write(dispatch).getBytes(UTF_8)))
          && result.stages().size() == dispatch.writers().size(), "CHANNEL_RECEIPT_MISMATCH");
      if (number != null) {
        var segment = dispatch.segment();
        // 只认同一分区全部分支的持久位置和目标日志的待交付数。空段、只排空都不能虚增位置。
        var backlog = result.stages().stream().map(SamplingChannel.Stage::evidence).filter(Objects::nonNull)
            .mapToLong(SamplingChannel.Evidence::backlog).reduce(0, Math::addExact);
        require(result.nextOffset() >= segment.from() && result.nextOffset() <= storage.endOffsetExclusive()
            && (!segment.drain() || result.nextOffset() == segment.from())
            && result.unresolved() >= 0 && result.unresolved() == backlog
            && !result.lanes().isEmpty() && result.lanes().stream().allMatch(lane ->
                lane.partition() == storage.sourcePartition() && lane.next() == result.nextOffset()),
            "CHANNEL_RECEIPT_MISMATCH");
      }
      verifyPrefix(scope, dispatch, result.stages());
      var registration = SamplingProgress.record(runs, partitions, observations.get(), source.get(), fresh.ready(), scope,
          dispatch, result, () -> live(active));
      active.attachments().add(registration);
      // 受保护的原件仅由当前登记持有，普通通道重查只保留脱敏收据。
      results.put(scope, result.summary());
      return result;
    }
  }

  private SamplingChannel.Start initial(Signed signed, SamplingRuntimePlanner.Candidate fresh,
                                        SamplingChannel.Storage storage) {
    var active = signed.active();
    var state = signed.state();
    var sinks = new HashSet<String>();
    for (var node : SamplingPlan.compile(fresh.compiled().graph()).nodes())
      if (node.role() == io.gewu.platform.plan.ExecutionPlan.Role.SINK) sinks.add(node.stageId());
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var grant : state.grants()) {
      require(grant.slot().partition().value().equals("p0"), "UNSUPPORTED_CHANNEL_LAYOUT");
      var epoch = sinks.contains(grant.slot().stage().value()) ? state.revision() : 0;
      writers.add(new SamplingChannel.Writer(grant.origin().head(), grant.epoch(), grant.permit(),
          grant.origin().format(), writers.size(), epoch));
    }
    return new SamplingChannel.Start(fresh.ready().worker().identity(), active.prepared().receipt(),
        storage, writers, SamplingProtection.outputs(fresh.ready().current().state().run()), active.until(),
        storage.endOffsetExclusive() == null ? null : new SamplingChannel.Segment(1, storage.startOffset(), false));
  }

  private void verifyPrefix(Scope scope, SamplingChannel.Start dispatch, List<SamplingChannel.Stage> stages) {
    require(stages.size() == dispatch.writers().size(), "CHANNEL_RECEIPT_MISMATCH");
    for (var writer : dispatch.writers()) {
      var stage = stages.stream().filter(row -> row.head().partition()
          .equals(writer.origin().partition())).findFirst().orElseThrow(() -> new Refused("CHANNEL_RECEIPT_MISMATCH"));
      var proof = partitions.latest(scope, dispatch.host(), writer.authority());
      if (proof.isEmpty()) require(stage.head().equals(writer.origin()) && stage.next() == 0,
          "CHANNEL_RECEIPT_MISMATCH");
      else require(proof.get().outcome() == RuntimeCommit.Outcome.COMMITTED
          && proof.get().candidate().equals(stage.head())
          && proof.get().afterPositions().equals(Map.of("input", stage.next()))
          && proof.equals(partitions.original(scope, dispatch.host(), writer.authority(), stage.head())),
          "CHANNEL_RECEIPT_MISMATCH");
    }
  }

  /** 代次指被操作的原会话。先登记派发再调用远端，失联后只能查原件，不补发启动。 */
  private Object resident(Signed signed, SamplingRuntimePlanner.Candidate fresh,
      SamplingChannel.Storage storage, SamplingChannel.Action action, long generation) {
    var active = signed.active();
    var scope = active.scope();
    var current = dispatched.get(scope);
    var operation = SamplingChannel.Action.READ;
    var profile = storage.validitySourceKey() == null ? null
        : SamplingValidity.profile(fresh.compiled().graph(), fresh.ready().inputs().snapshot(), storage);
    if (action == SamplingChannel.Action.VALIDITY) {
      require(profile != null, "CHANNEL_APPROVAL_REQUIRED");
      if (current == null) throw new RunStartException("CHANNEL_NOT_OBSERVED", 404);
      require(current.storage().equals(storage), "CHANNEL_APPROVAL_CHANGED");
      checkSegment(current, current.digest());

      var receipt = worker.resident(current, SamplingChannel.Action.READ);
      var view = verifyResident(active, current, receipt);
      if (receipt.validity() == null || view.phase() != SamplingChannel.Phase.READY
          && view.phase() != SamplingChannel.Phase.DRAINING && view.phase() != SamplingChannel.Phase.COMPLETED)
        throw new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
      SamplingValidity.verify(current, profile, view, receipt.validity());

      checkSegment(current, current.digest());
      require(storage.equals(storage(scope)) && live(active), "CHANNEL_APPROVAL_CHANGED");
      return receipt.validity();
    }
    if (current == null) {
      if (action == SamplingChannel.Action.READ) throw new RunStartException("CHANNEL_NOT_OBSERVED", 404);
      require(action == SamplingChannel.Action.START && generation == 1, "CHANNEL_GENERATION_CONFLICT");
      current = initial(signed, fresh, storage);
      install(scope, active, current);
      operation = action;
    } else {
      require(current.storage().equals(storage), "CHANNEL_APPROVAL_CHANGED");
      long held = current.segment().number();
      if (action == SamplingChannel.Action.START) require(held == 1, "CHANNEL_GENERATION_CONFLICT");
      if (action == SamplingChannel.Action.QUIESCE) {
        require(held == generation, "CHANNEL_GENERATION_CONFLICT");
        if (!Objects.equals(quiescing.put(scope, generation), generation)) operation = action;
      }
      if (action == SamplingChannel.Action.REOPEN && generation != held - 1) {
        require(held == generation && Objects.equals(quiescing.get(scope), generation),
            "CHANNEL_GENERATION_CONFLICT");
        var stopped = verifyResident(active, current, worker.resident(current, SamplingChannel.Action.READ));
        require(stopped.phase() == SamplingChannel.Phase.STOPPED, "CHANNEL_NOT_STOPPED");
        require(live(active), "RUN_PREPARATION_EXPIRED");
        current = current.reopen(stopped);
        install(scope, active, current);
        operation = action;
      }
    }

    return verifyResident(active, current, worker.resident(current, operation));
  }

  private SamplingChannel.Resident verifyResident(Active active, SamplingChannel.Start request,
                                                  SamplingChannel.ResidentReceipt receipt) {
    require(live(active), "RUN_PREPARATION_EXPIRED");
    var graph = SamplingPlan.compile(active.candidate().compiled().graph());
    var view = ResidentChecks.verify(request, graph, receipt);
    if (request.storage().validitySourceKey() != null && view.phase() == SamplingChannel.Phase.COMPLETED) {
      var candidate = active.candidate();
      var profile = SamplingValidity.profile(candidate.compiled().graph(),
          candidate.ready().inputs().snapshot(), request.storage());
      require(receipt.validity() != null, "CHANNEL_RECEIPT_MISMATCH");
      SamplingValidity.verify(request, profile, view, receipt.validity());
      var progress = receipt.validity().progress();
      var ingress = receipt.seal().ingress();
      require(progress.valid() == 0 && progress.nextOffset() == view.nextOffset()
          && progress.ingressSeq() == ingress.commitSeq()
          && progress.ingressDigest().equals(ingress.frameDigest().value()), "CHANNEL_RECEIPT_MISMATCH");
    }
    // 并发运行的头允许前移。仅停稳后逐个复核权威原意向。
    if (receipt.seal() != null) {
      verifyPrefix(active.scope(), request, view.stages());
      require(live(active), "RUN_PREPARATION_EXPIRED");
    }
    return view;
  }

  private void install(Scope scope, Active active, SamplingChannel.Start dispatch) {
    for (var writer : dispatch.writers()) {
      runs.requireCurrent(scope, dispatch.host(), writer.authority());
      if (writer.deliveryEpoch() != 0)
        partitions.issue(scope, writer.authority(), new PartitionAuthority.Lease(dispatch.host(),
            dispatch.deliveryEpoch(writer), active.until(), dispatch.binding(writer)));
    }
    dispatched.put(scope, dispatch);
  }

  /** 仅放行当前控制端发出的完整分段请求。重放旧段也不能隔离现任 Kafka 写者。 */
  public Reply checkSegment(SamplingChannel.Start start, PackageDigest digest) {
    var active = sessions.get(start.receipt().commandId());
    if (active == null || start.segment() == null || !start.digest().equals(digest)
        || !start.equals(dispatched.get(active.scope())) || !live(active)) throw new SecurityException();
    for (var writer : start.writers()) {
      runs.requireCurrent(active.scope(), start.host(), writer.authority());
      if (writer.deliveryEpoch() != 0)
        partitions.checkDelivery(active.scope(), start.host(), writer.authority(),
            start.deliveryEpoch(writer), start.binding(writer));
    }
    return new Reply(digest, null);
  }

  private void verifyHeads(Scope scope, WorkerPreparation.IdentityProof host,
                           List<SamplingChannel.Writer> writers, List<SamplingChannel.Stage> stages) {
    for (var writer : writers) {
      var stage = stages.stream().filter(row -> row.head().partition()
          .equals(writer.origin().partition())).findFirst().orElseThrow();
      var proof = partitions.latest(scope, host, writer.authority());
      require(proof.isPresent() && proof.get().outcome() == RuntimeCommit.Outcome.COMMITTED
          && proof.get().candidate().equals(stage.head())
          && proof.get().afterPositions().equals(Map.of("input", stage.next()))
          && proof.equals(partitions.original(scope, host, writer.authority(), stage.head())),
          "CHANNEL_RECEIPT_MISMATCH");
    }
  }

  /** 截止和写权一次冻结，原响应未知时只允许同一会话、同一命令查证。 */
  private EventChannel.Result window(Active active, SamplingChannel.Storage storage, boolean execute) {
    fields.requireField("mean");
    var scope = active.scope();
    var ready = active.candidate().ready();
    var prior = audited.get(scope);
    if (prior != null) return prior;
    var event = events.get(scope);
    if (!execute) throw event == null ? new RunStartException("CHANNEL_NOT_OBSERVED", 404)
        : new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
    if (event == null) {
      var approval = EventDispatch.approved(cutoffs.get(), scope, storage);
      var start = EventDispatch.issue(ready, active.prepared().receipt(), decisions.get(scope).state(),
          storage, approval, active.until());
      for (var writer : start.writers()) runs.requireCurrent(scope, start.host(), writer.authority());
      event = new Dispatch(storage, approval, start);
      events.put(scope, event);
    }
    var start = event.start();
    checkEvent(start, start.digest());
    var result = worker.advance(start);
    require(live(active), "RUN_PREPARATION_EXPIRED");
    require(result.request().equals(start.digest()) && result.nextOffset() == start.nextOffset()
        && result.stages().size() == start.writers().size(), "CHANNEL_RECEIPT_MISMATCH");
    verifyHeads(scope, start.host(), start.writers(), result.stages());
    var summary = new EventChannel.Result(result.request(), result.nextOffset(),
        result.stages().stream().map(row -> new SamplingChannel.Stage(row.head(), row.next(), null)).toList(),
        List.of(), result.values().stream().map(fields::projectPayload).toList(),
        result.late(), result.started(), result.observed());
    active.attachments().add(SamplingProgress.window(runs, partitions, observations.get(), source.get(),
        ready, scope, start, result));
    audited.put(scope, summary);
    return summary;
  }

  public Reply checkEvent(EventChannel.Start start, PackageDigest digest) {
    var active = sessions.get(start.receipt().commandId());
    if (active == null || !start.digest().equals(digest) || !live(active)) throw new SecurityException();
    var dispatched = events.get(active.scope());
    if (dispatched == null || !dispatched.start().equals(start)) throw new SecurityException();
    for (var writer : start.writers()) runs.requireCurrent(active.scope(), start.host(), writer.authority());
    return new Reply(digest, null);
  }

  /** 严格前缀证明与写权一次冻结，原响应未知时只允许同一会话、同一命令查证。 */
  private AlarmChannel.Result alarm(Active active, SamplingChannel.Storage storage, boolean execute) {
    fields.requireField("transition");
    var scope = active.scope();
    var ready = active.candidate().ready();
    var prior = alarmResults.get(scope);
    if (prior != null) return prior;
    var event = alarms.get(scope);
    AlarmDispatch.requireAdvance(execute, event == null ? null : event.start());
    if (event == null) {
      var approval = AlarmDispatch.approved(markers.get(), scope, storage);
      var signed = decisions.get(scope);
      require(signed != null && signed.active() == active, "RUN_PREPARATION_REQUIRED");
      var start = AlarmDispatch.issue(ready, active.prepared().receipt(), signed.state(),
          storage, approval, active.until(), scope, host.policy(scope, active.actor()), signed.request());
      for (var writer : start.writers()) runs.requireCurrent(scope, start.host(), writer.authority());
      if (start.delivery() != null) {
        // 仅在显式推进、全部原分区核实且审批未漂移后发证。只读查询在前面返回。
        approval.delivery().requireActor(scope, host.policy(scope, active.actor()), signed.request());
        require(storage.equals(storage(scope)) && approval.equals(AlarmDispatch.approved(markers.get(), scope, storage))
            && decisions.get(scope) == signed && live(active), "CHANNEL_APPROVAL_CHANGED");
        require(signed.alarmLedger() != null, "ALARM_LEDGER_UNPROVEN");
        signed.alarmLedger().requireFresh(start);
        require(decisions.get(scope) == signed && live(active) && storage.equals(storage(scope))
            && approval.equals(AlarmDispatch.approved(markers.get(), scope, storage)), "CHANNEL_APPROVAL_CHANGED");
        signed.alarmLedger().issue(start, approval, host.policy(scope, active.actor()));
      }
      event = new AlarmRun(storage, approval, start);
      alarms.put(scope, event);
    }
    var start = event.start();
    checkAlarm(start, start.digest());
    // 仅允许同一活跃新 START 首次推进。已登记的同号请求由 requireAdvance 阻止再次进入。
    if (start.delivery() != null) {
      var original = boundAlarm(start).inspect(start, decisions.get(scope).request());
      require(original.revision() == 1 && original.latest() == null && original.candidates() == 0
          && original.compute().equals(start.deliveryWriter().origin())
          && original.leaseEpoch() == start.deliveryWriter().deliveryEpoch()
          && original.notSent() == 0 && original.unknown() == 0 && original.confirmed() == 0,
          "ALARM_LEDGER_UNPROVEN");
    }
    var result = worker.advance(start);
    require(live(active), "RUN_PREPARATION_EXPIRED");
    require(result.request().equals(start.digest()) && result.nextOffset() == start.nextOffset()
        && result.stages().size() == start.writers().size(), "CHANNEL_RECEIPT_MISMATCH");
    verifyHeads(scope, start.host(), start.writers(), result.stages());
    // 计算头完整仍可能有未决外发。必须按控制账原件逐笔确认后才允许返回完成。
    if (start.delivery() != null) {
      var evidence = boundAlarm(start).inspect(start, decisions.get(scope).request());
      var head = result.stages().stream().map(SamplingChannel.Stage::head)
          .filter(row -> row.partition().equals(start.deliveryWriter().origin().partition()))
          .findFirst().orElseThrow(() -> new Refused("CHANNEL_RECEIPT_MISMATCH"));
      require(evidence.compute().equals(head) && evidence.leaseEpoch() == start.deliveryWriter().deliveryEpoch()
          && evidence.candidates() == 0 && evidence.notSent() == 0 && evidence.unknown() == 0
          && evidence.confirmed() == result.alarms().size(), "CHANNEL_RESULT_UNKNOWN");
    }
    var summary = new AlarmChannel.Result(result.request(), result.nextOffset(),
        result.stages().stream().map(row -> new SamplingChannel.Stage(row.head(), row.next(), null)).toList(),
        List.of(), result.alarms().stream().map(fields::projectPayload).toList(),
        result.values().stream().map(fields::projectPayload).toList(),
        result.late(), result.started(), result.observed());
    active.attachments().add(SamplingProgress.alarm(runs, partitions, observations.get(), source.get(),
        ready, scope, start, result));
    alarmResults.put(scope, summary);
    return summary;
  }

  public Reply checkPower(io.gewu.platform.plan.PowerChannel.Start start, PackageDigest digest) {
    var active = sessions.get(start.receipt().commandId());
    if (active == null || !start.digest().equals(digest) || !live(active)
        || !power.matches(active.scope(), start)) throw new SecurityException();
    for (var writer : start.writers()) runs.requireCurrent(active.scope(), start.host(), writer.authority());
    if (start.delivery() != null) {
      var writer = start.writers().get(1);
      partitions.checkDelivery(active.scope(), start.host(), writer.authority(), writer.deliveryEpoch(), digest);
    }
    return new Reply(digest, null);
  }

  public Reply checkAlarm(AlarmChannel.Start start, PackageDigest digest) {
    var active = sessions.get(start.receipt().commandId());
    if (active == null || !start.digest().equals(digest) || !live(active)) throw new SecurityException();
    var dispatched = alarms.get(active.scope());
    if (dispatched == null || !dispatched.start().equals(start)) throw new SecurityException();
    for (var writer : start.writers()) runs.requireCurrent(active.scope(), start.host(), writer.authority());
    if (start.delivery() != null) boundAlarm(start).check(start, start.deliveryWriter().authority());
    return new Reply(digest, null);
  }

  private AlarmDeliveryLedger boundAlarm(AlarmChannel.Start start) {
    var active = sessions.get(start.receipt().commandId());
    require(active != null && start.delivery() != null && live(active), "ALARM_LEDGER_UNPROVEN");
    var signed = decisions.get(active.scope());
    var dispatchedAlarm = alarms.get(active.scope());
    require(signed != null && signed.active() == active && signed.alarmLedger() != null
        && dispatchedAlarm != null && start.equals(dispatchedAlarm.start()), "ALARM_LEDGER_UNPROVEN");
    return signed.alarmLedger();
  }

  /** 仅供控制宿主隔离旧代。原签发不可变，不向 Worker 颁发替代身份。 */
  void rotateAlarm(AlarmChannel.Start start, Authority owner, long epoch) {
    boundAlarm(start).rotate(start, owner, epoch);
  }

  AlarmDeliveryLedger.Observation inspectAlarm(AlarmChannel.Start start, Identity request) {
    return boundAlarm(start).inspect(start, request);
  }

  /** 只按原签发寻址，禁止把只读请求换路径解释为写入，禁止跨父槽或借其他阶段的计算权。 */
  public AlarmDeliveryCall.Reply alarmDelivery(String operation, AlarmDeliveryCall call, PackageDigest digest) {
    if (!operation.equals(call.operation()) || !digest.equals(call.digest())) throw new SecurityException();
    var active = sessions.get(call.receipt().commandId());
    if (active == null || !active.prepared().receipt().equals(call.receipt())
        || !active.prepared().reservation().session().equals(call.host())
        || !active.candidate().compiled().fingerprint().equals(call.graph())
        || !AlarmPlan.RULE.equals(active.scope().rules())) throw new SecurityException();
    var signed = decisions.get(active.scope());
    var alarm = alarms.get(active.scope());
    require(signed != null && signed.active() == active && signed.request().equals(call.request())
        && alarm != null && alarm.start().delivery() != null, "ALARM_LEDGER_UNPROVEN");
    var ledger = boundAlarm(alarm.start());

    var reply = ledger.callback(alarm.start(), call, () -> {
      // 读证可能跨越停领或换代。锁内仅比对已冻结的本机身份，不能访问外部服务。
      require(!active.stopped().get() && sessions.get(call.receipt().commandId()) == active
          && decisions.get(active.scope()) == signed && alarms.get(active.scope()) == alarm
          && System.currentTimeMillis() < alarm.start().until(), "ALARM_LEDGER_UNPROVEN");
    });
    require(ledger == boundAlarm(alarm.start()) && decisions.get(active.scope()) == signed,
        "ALARM_LEDGER_UNPROVEN");
    return reply;
  }

  /** 严格前缀证明与写权一次冻结，原响应未知时只允许同一会话、同一命令查证。 */
  private MeterChannel.Result meter(Active active, SamplingChannel.Storage storage, boolean execute) {
    fields.requireField("knownQuantity");
    var scope = active.scope();
    var ready = active.candidate().ready();
    var prior = meterResults.get(scope);
    if (prior != null) return prior;
    var event = meters.get(scope);
    if (!execute) throw event == null ? new RunStartException("CHANNEL_NOT_OBSERVED", 404)
        : new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
    if (event == null) {
      var approval = MeterDispatch.approved(meterProofs.get(), scope, storage);
      var start = MeterDispatch.issue(ready, active.prepared().receipt(), decisions.get(scope).state(),
          storage, approval, active.until());
      for (var writer : start.writers()) runs.requireCurrent(scope, start.host(), writer.authority());
      event = new MeterRun(storage, approval, start);
      meters.put(scope, event);
    }
    var start = event.start();
    checkMeter(start, start.digest());
    var result = worker.advance(start);
    require(live(active), "RUN_PREPARATION_EXPIRED");
    require(result.request().equals(start.digest()) && result.nextOffset() == start.nextOffset()
        && result.stages().size() == start.writers().size(), "CHANNEL_RECEIPT_MISMATCH");
    verifyHeads(scope, start.host(), start.writers(), result.stages());
    var summary = new MeterChannel.Result(result.request(), result.nextOffset(),
        result.stages().stream().map(row -> new SamplingChannel.Stage(row.head(), row.next(), null)).toList(),
        List.of(), result.intervals().stream().map(fields::projectPayload).toList(),
        result.shifts().stream().map(fields::projectPayload).toList(),
        result.days().stream().map(fields::projectPayload).toList(), List.copyOf(result.pending()),
        result.late(), result.started(), result.observed());
    active.attachments().add(SamplingProgress.meter(runs, partitions, observations.get(), source.get(),
        ready, scope, start, result));
    meterResults.put(scope, summary);
    return summary;
  }

  public Reply checkMeter(MeterChannel.Start start, PackageDigest digest) {
    var active = sessions.get(start.receipt().commandId());
    if (active == null || !start.digest().equals(digest) || !live(active)) throw new SecurityException();
    var dispatched = meters.get(active.scope());
    if (dispatched == null || !dispatched.start().equals(start)) throw new SecurityException();
    for (var writer : start.writers()) runs.requireCurrent(active.scope(), start.host(), writer.authority());
    return new Reply(digest, null);
  }

  /** 固定会话回调仍须按申请时登记的完整槽回执匹配。任何查证只读原批，不能触发重发。 */
  public Reply callback(String operation, Call call, PackageDigest digest) {
    var active = sessions.get(call.receipt().commandId());
    if (active == null || !active.prepared().receipt().equals(call.receipt())
        || !active.prepared().reservation().session().equals(call.host())) throw new SecurityException();
    var scope = active.scope();
    var host = call.host();
    Authority owner = call.owner().authority();
    AlarmChannel.Start bound = null;
    if (AlarmPlan.RULE.equals(scope.rules())) {
      var alarm = alarms.get(scope);
      if (alarm == null || !live(active) || !alarm.start().host().equals(host)
          || !alarm.start().receipt().equals(call.receipt())) throw new SecurityException();
      var start = alarm.start();
      AlarmDispatch.requireCallback(start, owner, call.frame(), call.epoch(), call.bindings());
      if (call.frame() != null) active.candidate().compiled().partitions().requireFrame(call.frame());
      if (start.delivery() != null && owner.head().partition().equals(start.deliveryWriter().origin().partition()))
        bound = start;
    }
    if (PowerPlan.RULE.equals(scope.rules())) {
      if (!live(active)) throw new SecurityException();
      power.requireCallback(scope, owner, call.frame(), call.epoch(), call.bindings());
      if (call.frame() != null) active.candidate().compiled().partitions().requireFrame(call.frame());
    }
    if ((call.frame() != null) != operation.equals("register") || (call.proof() != null) != operation.equals("settle")
        || (call.candidate() != null) != operation.equals("original")
        || (call.epoch() != null) != operation.equals("delivery")
        || (call.bindings() != null) != operation.equals("delivery")) throw new IllegalArgumentException();
    // 旧协议的登记和结算没有独立租约字段，只能绑定原派发。换租后不得从最新行补齐写权。
    if (bound != null && !operation.equals("check")) {
      var ledger = boundAlarm(bound);
      switch (operation) {
        case "register" -> ledger.register(bound, owner, call.frame());
        case "settle" -> ledger.settle(bound, owner, call.proof());
        case "delivery" -> ledger.check(bound, owner);
        case "latest", "original" -> { return new Reply(digest, ledger.lookup(bound, owner, call.candidate())); }
        default -> throw new IllegalArgumentException();
      }
      return new Reply(digest, null);
    }
    PartitionAuthority.Attempt result = null;
    switch (operation) {
      case "check" -> runs.requireCurrent(scope, host, owner);
      case "register" -> partitions.register(scope, host, owner, call.frame());
      case "settle" -> partitions.settle(scope, host, owner, call.proof());
      case "latest" -> result = partitions.latest(scope, host, owner).orElse(null);
      case "original" -> result = partitions.original(scope, host, owner, call.candidate()).orElse(null);
      case "delivery" -> partitions.checkDelivery(scope, host, owner, call.epoch(), call.bindings());
      default -> throw new IllegalArgumentException();
    }
    return new Reply(digest, result);
  }
}
