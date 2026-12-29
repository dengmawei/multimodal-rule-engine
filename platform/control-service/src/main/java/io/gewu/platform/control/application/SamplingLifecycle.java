package io.gewu.platform.control.application;

import static io.gewu.platform.control.application.SamplingProtection.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.PointRule.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.control.application.PointLifecycle.Receipt;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SamplingGate;
import io.gewu.platform.control.persistence.SamplingRuleMapper;
import io.gewu.platform.control.persistence.SamplingRuleMapper.Ticket;
import io.gewu.platform.json.WireException;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** 控制库独占命令决定。远程准备只能产生被动候选，规则行锁内一次放行全部分区。 */
public final class SamplingLifecycle {
  record Request(Scope scope, Intent intent, long retryUntilMillis) {}
  record Head(State state, SamplingGate gate, Integer partitions, List<SamplingActivation.Origin> origins) {
    Head(State state, SamplingGate gate) { this(state, gate, 1, null); }
    SamplingActivation grant() {
      return grant(null);
    }
    SamplingActivation grant(ExecutionPlan plan) {
      return new SamplingActivation(gate.host(), gate.ready(), gate.permits(), gate.validUntilMillis(),
          outputs(state.run(), plan), gate.transferDigest(), origins);
    }
    Head {
      if (partitions == null) partitions = 1;
      if ((state.status() == Status.RUNNING) != (gate != null)) throw conflict();
    }
  }
  record Preparation(Material run, IdentityProof host, String id, String operation) {
    WorkerPreparation.Command command(Scope scope) {
      return run.row(scope, operation == null ? run.owner() : operation)
          .workerCommand(id, host.workerId(), host.sessionId(), run.references());
    }
  }
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  record Settlement(Publication publication, Material release, Preparation close, String activate) {
    Settlement(Publication publication, Material release, Preparation close) {
      this(publication, release, close, null);
    }
  }
  private final SamplingRuleMapper db;
  private final TransactionTemplate tx;
  private final SamplingProtection protection;
  private final WorkerPreparationAuthority worker;
  private final String space;
  private final int partitions;

  record Ready(Head current, WorkerPreparation.Command command, PointAdmission.Host worker,
               SamplingProtection.Inputs inputs, long expiresAtMillis) {}

  String graph(String bearer, String requested, String operation) {
    var actor = authorize(bearer, requested);
    return head(Scope.of(actor), null, operation).state().graph();
  }

  /** 仅本库查证。控制决定不再指向当前运行、父槽被撤回或授权过期后禁止继续写入。 */
  boolean current(Ready ready) {
    if (ready.expiresAtMillis() <= System.currentTimeMillis()) return false;
    var frozen = ready.current();
    var state = frozen.state();
    var current = head(state.scope(), state.graph(), null);
    return frozen.gate().equals(current.gate()) && state.run().equals(current.state().run());
  }

  /** 整图签发前再核一次当前决定、固定会话、原命令与整组准备。此处不发放旧版分区许可。 */
  Ready ready(String bearer, String requested, String graph) {
    var actor = authorize(bearer, requested);
    var access = protection.access(bearer, space);
    var scope = Scope.of(actor);
    var current = head(scope, graph, null);
    var gate = current.gate();
    if (gate == null || !current.state().run().actor().equals(actor.actorId())
        || gate.validUntilMillis() <= System.currentTimeMillis()) throw denied();

    var run = current.state().run();
    long checking = System.nanoTime();
    var inputs = protection.admission(bearer, actor, access, run);
    long admitted = System.nanoTime();
    var host = worker.pointHost();
    protection.host(space, run, host, false);
    if (!gate.host().equals(host.identity())) throw new RunStartException("WORKER_SESSION_CHANGED", 409);
    var command = new Preparation(run, gate.host(), gate.commandId(), current.state().operation()).command(scope);
    var live = worker.query(command);
    if (live == null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(live.state())) throw denied();
    live.require(command);
    gate.ready().require(command, InitialUnitPreparation.Layout.from(command));

    var refreshed = refresh(bearer, actor);
    validate(refreshed, access, 0);
    if (!current.equals(head(scope, graph, null))) throw conflict();
    long expires = Math.min(gate.validUntilMillis(), Math.min(access.validUntilMillis(), refreshed.validUntilMillis()));
    if (expires <= System.currentTimeMillis()) throw denied();
    LoggerFactory.getLogger(getClass()).info("sampling-ready run={} graphAndPackagesUs={} sessionUs={}",
        current.state().operation(), (admitted - checking) / 1000, (System.nanoTime() - admitted) / 1000);
    return new Ready(current, command, host, inputs, expires);
  }

  public SamplingLifecycle(SamplingRuleMapper db, TransactionTemplate tx, SamplingProtection protection,
                           WorkerPreparationAuthority worker, String space) {
    this(db, tx, protection, worker, space, 1);
  }

  public SamplingLifecycle(SamplingRuleMapper db, TransactionTemplate tx, SamplingProtection protection,
                           WorkerPreparationAuthority worker, String space, int partitions) {
    if (partitions < 1 || partitions > 128) throw new IllegalArgumentException("INVALID_PARTITION_COUNT");
    this.partitions = partitions;
    this.db = db;
    this.tx = tx;
    this.protection = protection;
    this.worker = worker;
    this.space = space;
  }

  private Actor authorize(String bearer, String requested) {
    if (!space.equals(requested)) throw denied();
    return protection.authorize(bearer, space);
  }

  private static RunStartException denied() { return new RunStartException("SCOPE_DENIED", 403); }

  private Head head(Scope scope, String graph, String operation) {
    var body = graph == null ? db.byOperation(space, operation) : db.state(space, graph);
    if (body == null) {
      if (graph == null) throw new RunStartException("POINT_RUN_NOT_FOUND", 404);
      return new Head(new State(scope, graph, 0, null, null, Status.IDLE, null, 0, null, null), null);
    }
    var head = read(body.getBytes(UTF_8), Head.class);
    if (!scope.equals(head.state.scope())) throw denied();
    return head;
  }

  public Map<String, Object> versions(String bearer, String requested, String graph) {
    var actor = authorize(bearer, requested);
    var access = protection.access(bearer, space);
    var current = head(Scope.of(actor), graph, null);
    var state = current.state;
    var result = new LinkedHashMap<String, Object>();
    result.put("graphId", graph);
    result.put("controlRevision", Long.toString(state.revision()));
    result.put("published", summary(state.published()));
    result.put("run", summary(state.run()));
    result.put("operationId", state.operation());
    result.put("instance", state.status());
    result.put("ownerEpoch", Long.toString(state.epoch()));
    result.put("actions", state.actions().stream().filter(action -> !action.transfer()).toList());
    result.put("reason", state.reason());
    var plan = state.run() == null ? null : ExecutionPlanCodec.read(state.run().frozen());
    if (describe(current, result, actor.actorId(), plan) && !current.equals(head(Scope.of(actor), graph, null)))
      throw conflict();
    validate(actor, access, 0);
    return result;
  }

  private SamplingTransfer.Report boundaries(Head current, InitialUnitPreparation.Ready candidate) {
    return boundaries(current, candidate, null);
  }

  private SamplingTransfer.Report boundaries(Head current, InitialUnitPreparation.Ready candidate, ExecutionPlan plan) {
    var gate = current.gate;
    if (gate == null || gate.validUntilMillis() <= System.currentTimeMillis()) throw denied();
    var ack = current.grant(plan).ack();
    var query = new SamplingTransfer.Query(ack, candidate);
    var report = worker.boundaries(query);
    report.require(query, gate.permits());
    if (gate.validUntilMillis() <= System.currentTimeMillis()) throw denied();
    return report;
  }

  private boolean describe(Head head, Map<String,Object> row, String operator, ExecutionPlan plan) {
    var state = head.state;
    if (plan != null && SamplingProtection.auditOnly(plan)) return false;
    if (state.actions().stream().noneMatch(Action::transfer) && state.history().isEmpty()) return false;
    if (head.gate == null) return false;
    for (var action : state.actions()) if (action.transfer())
      row.put(action.name(), SamplingHandover.compare(state.run(), state.destination(action), plan));
    try {
      var report = boundaries(head, null, plan);
      row.put("transfer", SamplingHandover.project(state, report));
      if (state.run().actor().equals(operator)) row.put("actions", state.actions());
      return true;
    } catch (RuntimeException unavailable) {
      // 不完整或过期的观测不能用于展示接续位置。保留原有停止入口。
      row.put("transferUnavailable", true);
      return false;
    }
  }

  /** 运行监控仅展示已确认的控制事实。尚无分区帧时不能推断读数、交付成功或来源进度。 */
  List<Map<String, Object>> observations(String bearer, PointRunObservations.Scope viewer) {
    return observations(bearer, viewer, false);
  }

  List<Map<String, Object>> observations(String bearer, PointRunObservations.Scope viewer, boolean allowed) {
    return observations(bearer, viewer, allowed, null);
  }

  List<Map<String, Object>> observations(String bearer, PointRunObservations.Scope viewer, boolean allowed,
                                         ManagedSamplingObservations.Batch managed) {
    if (!space.equals(viewer.space())) return List.of();
    var scope = new Scope(viewer.tenant(), viewer.org(), space, viewer.service());
    boolean writable;
    String operator = null;
    try {
      var actor = authorize(bearer, space);
      writable = scope.equals(Scope.of(actor));
      if (writable) operator = actor.actorId();
    } catch (RunStartException denied) {
      writable = false;
    }

    var rows = new ArrayList<Map<String, Object>>();
    var bodies = db.runs(space);
    var observed = new HashSet<String>();
    for (var body : bodies) {
      var head = read(body.getBytes(UTF_8), Head.class);
      var state = head.state;
      if (!scope.equals(state.scope())) continue;
      var run = state.run();
      var row = new LinkedHashMap<String, Object>();
      row.put("operationId", state.operation());
      row.put("runScope", state.operation());
      row.put("graphId", state.graph());
      row.put("title", state.graph());
      row.put("groupId", evidence(run).snapshots().get(0).groupId().value());
      row.put("version", run.version());
      row.put("latestVersion", state.published().version());
      row.put("ownerEpoch", Long.toString(state.epoch()));
      row.put("controlRevision", Long.toString(state.revision()));
      row.put("instance", state.status().name());
      row.put("observedAt", java.time.Instant.now().toString());
      row.put("actions", writable ? state.actions().stream().filter(action -> !action.transfer()).toList() : List.of());
      boolean expired = head.gate != null && head.gate.validUntilMillis() <= System.currentTimeMillis();
      row.put("calculation", head.gate == null ? state.status().name() : expired ? "BLOCKED" : "WAITING");
      row.put("cause", expired ? "EXECUTION_PERMIT_REVOKED" : head.gate == null ? state.status().name() : "WAITING_INPUT");
      row.put("commit", "NONE");
      row.put("delivery", "NONE");
      for (var field : List.of("changes", "history", "nodes", "edges", "members", "queues", "sources",
          "deliveries", "frames", "recovery")) row.put(field, List.of());
      var plan = ExecutionPlanCodec.read(run.frozen());
      // 只取父运行冻结的规则，不使用业务图名或当前发布版。保留尚未混入旧帧的父级摘要。
      if (managed != null) managed.include(plan.rules(), row, run.revision(), run.fingerprint());
      boolean audit = SamplingProtection.auditOnly(plan);
      if (managed != null && audit && !expired && head.gate != null && managed.audit(plan.rules(), head, row))
        observed.add(body);
      if (head.gate == null || expired || audit) {
        if (expired) row.put("eventExpired", true);
        rows.add(row);
        continue;
      }

      try {
        // 诊断、交接与每帧投影共用这条父运行的冻结计划，不跨请求缓存。
        var report = report(head, null, plan);
        observed.add(body);
        describe(head, row, operator, plan);
        row.put("graphRevision", run.revision());
        row.put("planFingerprint", run.fingerprint());
        if (report.frames().isEmpty()) rows.add(row);
        for (var frame : report.frames())
          rows.add(SamplingObservation.project(row, run, plan, frame, System.currentTimeMillis(), allowed));
      } catch (RuntimeException unavailable) {
        // 缺少当前会话的对端证明时不沿用上次正常值。控制面仍可显示本次生命周期。
        rows.removeIf(item -> state.operation().equals(item.get("operationId")));
        row.put("eventExpired", true);
        row.put("cause", "WORKER_EVIDENCE_UNAVAILABLE");
        row.put("calculation", "STALE");
        rows.add(row);
      }
    }
    // 所有远端读取完成后批量复核，避免在每一条运行记录上单独回查控制库。
    if (managed != null) managed.apply(rows);
    if (!observed.isEmpty() && !new HashSet<>(db.runs(space)).containsAll(observed)) throw conflict();
    return rows;
  }

  /** 请求绑定原激活摘要，读取后复核控制库决定，拒绝换主、撤销或旧会话的迟到回包。 */
  private RunDiagnostics.Report report(Head current, DiagnosticCapture.Target target) {
    return report(current, target, null);
  }

  private RunDiagnostics.Report report(Head current, DiagnosticCapture.Target target, ExecutionPlan plan) {
    var gate = current.gate;
    if (gate == null || gate.validUntilMillis() <= System.currentTimeMillis()) throw denied();
    var ack = current.grant(plan).ack();
    var query = target == null ? new RunDiagnostics.Query(ack, null, null, null)
        : new RunDiagnostics.Query(ack, target.groupId(), target.nodeId(), target.eventId());
    var report = worker.diagnostics(query);
    if (!ack.equals(report.activation()) || (target == null) != (report.sample() == null)
        || target != null && !current.equals(head(current.state.scope(), null, current.state.operation()))) throw conflict();
    if (gate.validUntilMillis() <= System.currentTimeMillis()) throw denied();
    for (var frame : report.frames()) gate.require(gate.host(), frame.owner(), System.currentTimeMillis());
    return report;
  }

  /** 查回原尝试在 Worker 已确认的进度，不触发交付驱动或发送新请求。 */
  Map<String,String> inspect(PointRunObservations.Scope scope, String operation, Map<String,String> query) {
    if (!space.equals(scope.space())) throw denied();
    var actor = new Scope(scope.tenant(), scope.org(), space, scope.service());
    var current = head(actor, null, operation);
    var state = current.state;
    var plan = ExecutionPlanCodec.read(state.run().frozen());
    var report = report(current, null, plan);
    if (!current.equals(head(actor, null, operation))) throw conflict();

    for (var frame : report.frames()) {
      if (!frame.groupId().equals(query.get("groupId"))) continue;
      var row = SamplingObservation.project(Map.of(), state.run(), plan, frame, System.currentTimeMillis(), false);
      if (Boolean.TRUE.equals(row.get("eventExpired"))) throw conflict();
      for (var progress : frame.deliveries()) {
        if (progress.state() == ResultDelivery.State.PENDING) continue;
        var item = PointRunView.deliveryIdentity(new PartitionDelivery.Status(progress, null, PartitionDelivery.Hold.NONE));
        var expected = new HashMap<>(item);
        expected.remove("state");
        expected.remove("receiptId");
        expected.putAll(Map.of("spaceId", space, "operationId", state.operation(), "runScope", state.operation(),
            "version", state.run().version(), "ownerEpoch", Long.toString(state.epoch()), "groupId", frame.groupId()));
        if (!expected.equals(query)) continue;
        expected.putAll(item);
        return expected;
      }
    }
    throw PointRunObservations.missing();
  }

  DiagnosticCapture.Sample capture(PointRunObservations.Scope scope, DiagnosticCapture.Target target) {
    if (!space.equals(scope.space())) throw denied();
    var current = head(new Scope(scope.tenant(), scope.org(), space, scope.service()), null, target.operationId());
    var state = current.state;
    if (!state.graph().equals(target.graphId()) || !state.operation().equals(target.runScope())
        || !state.run().version().equals(target.version()) || !Long.toString(state.epoch()).equals(target.ownerEpoch()))
      throw conflict();

    var report = report(current, target);
    if (report.frames().size() != 1) throw conflict();
    var frame = report.frames().get(0);
    var row = report.sample();
    long now = System.currentTimeMillis();
    if (!frame.sampleAvailable() || !frame.nodeId().equals(target.nodeId()) || !frame.groupId().equals(target.groupId())
        || !frame.eventId().equals(target.eventId()) || frame.observedAt() > now || frame.validUntil() <= now
        || frame.nextDueAt() != null && frame.nextDueAt() <= now) throw conflict();

    var plan = ExecutionPlanCodec.read(state.run().frozen());
    var source = plan.nodes().stream().filter(n -> n.role() == ExecutionPlan.Role.SOURCE
        && n.resolved().nodeId().value().equals(row.sourceNodeId())).findFirst().orElseThrow(SamplingLifecycle::denied);
    if (source.resourceSnapshots().values().stream().noneMatch(r -> r.description().values().containsKey(row.assetId())
        && evidence(state.run()).snapshots().stream().anyMatch(ref -> ref.groupId().value().equals(frame.groupId())
            && ref.contentDigest().equals(r.contentDigest())))) throw denied();
    return new DiagnosticCapture.Sample(Long.toString(frame.head().commitSeq()), row);
  }

  /** 预览不登记命令或保留槽位。启动只核实原发布的引用，不让草稿替换它。 */
  public PointAdmission.Decision preview(String bearer, String requested, Command command, PointAdmission.Phase phase) {
    var actor = authorize(bearer, requested);
    var state = head(Scope.of(actor), command.graphId(), null).state;
    boolean start = phase == PointAdmission.Phase.START;
    try {
      var access = protection.access(bearer, space);
      Material candidate;
      if (start) {
        candidate = state.published();
        if (candidate == null || !candidate.revision().equals(command.graphRevision())
            || !candidate.fingerprint().equals(command.planFingerprint()) || !state.actions().isEmpty()) throw conflict();
        protection.check(bearer, actor, access, candidate, false);
      } else {
        candidate = protection.candidate(bearer, actor, command, state, access);
      }
      protection.host(space, candidate, worker.pointHost(), start);
      validate(actor, access, 0);
      return decision(start ? "STARTABLE" : "PUBLISHABLE", true);
    } catch (SecurityException denied) {
      throw denied();
    } catch (RunStartException failure) {
      if (failure.status() != 409) throw failure;
      return decision(failure.code(), false);
    } catch (WireException invalid) {
      return decision(invalid.diagnostic().code(), false);
    }
  }

  private static PointAdmission.Decision decision(String code, boolean warning) {
    return new PointAdmission.Decision(code, List.of(), List.of(), List.of(), List.of(), List.of(), warning);
  }

  public Receipt query(String bearer, String requested, String request, String operation, String graph) {
    var actor = authorize(bearer, requested);
    var ticket = db.ticket(space, request);
    if (ticket == null) throw missing();
    var original = read(ticket.intentBody().getBytes(UTF_8), Request.class);
    if (!Objects.equals(graph, original.intent.graphId()) || !Objects.equals(operation, original.intent.operationId()))
      throw missing();
    return replay(bearer, actor, ticket, original);
  }

  private static RunStartException missing() { return new RunStartException("POINT_COMMAND_NOT_FOUND", 404); }

  private Receipt replay(String bearer, Actor actor, Ticket ticket, Request request) {
    if (!ticket.actorId().equals(actor.actorId()) || !request.scope.equals(Scope.of(actor))) throw denied();
    if (!ticket.intentBody().equals(write(request))) throw new RunStartException("COMMAND_ID_CONFLICT", 409);
    if (ticket.resultBody() == null) return new Receipt(request.intent, "PENDING", null, null, null, null);

    var receipt = read(ticket.resultBody().getBytes(UTF_8), Receipt.class);
    if (ticket.settlementBody() != null) {
      // 只补做已持久决定所对应的绑定或释放。任一远端结果未知时保留原持有者供原请求查证。
      var work = read(ticket.settlementBody().getBytes(UTF_8), Settlement.class);
      if (work.publication != null) {
        protection.decide(protection.access(bearer, space), work.publication,
            receipt.phase().equals("CONFIRMED") ? Decision.COMMITTED : Decision.ABORTED);
      }
      if (work.activate != null) install(bearer, actor, receipt.effectiveOperation(), work.activate);
      cleanup(ticket, request.scope, work);
    }
    return receipt;
  }

  private void install(String bearer, Actor actor, String operation, String commandId) {
    // 崩溃或回执丢失后只重装仍属当前运行的原许可。已暂停、停止或换代的历史决定不再下发。
    var body = db.byOperation(space, operation);
    if (body == null) return;
    var current = read(body.getBytes(UTF_8), Head.class);
    var gate = current.gate;
    if (gate == null || !commandId.equals(gate.commandId())) return;
    if (!Scope.of(actor).equals(current.state.scope()) || !actor.actorId().equals(current.state.run().actor())) throw denied();

    var access = protection.access(bearer, space);
    protection.check(bearer, actor, access, current.state.run(), false);
    var host = worker.pointHost();
    protection.host(space, current.state.run(), host, false);
    var refreshed = refresh(bearer, actor);
    validate(refreshed, access, 0);
    gate.require(host.identity(), gate.permits().get(0), System.currentTimeMillis());
    var grant = current.grant();
    if (!grant.ack().equals(worker.activate(grant))) throw new RunStartException("ACTIVATION_UNKNOWN", 503);
  }

  private void cleanup(Ticket ticket, Scope scope, Settlement work) {
    if (work.close != null) {
      var command = work.close.command(scope);
      var identity = worker.identity();
      if (work.close.host.equals(identity)) {
        var proof = worker.close(command);
        proof.require(command);
        if (!WorkerPreparation.Receipt.CLOSED.equals(proof.state()))
          throw new RunStartException("WORKER_CLOSE_PENDING", 503);
      } else if (!work.close.host.workerId().equals(identity.workerId())) {
        throw new RunStartException("WORKER_SESSION_CHANGED", 409);
      }
    }
    if (work.release != null) protection.release(scope, work.release);
    db.settled(space, ticket.requestId());
  }

  public Receipt submit(String bearer, String requested, Intent intent, long retryUntil) {
    var actor = authorize(bearer, requested);
    var scope = Scope.of(actor);
    var request = new Request(scope, intent, retryUntil);
    var prior = db.ticket(space, intent.requestId());
    if (prior != null) return replay(bearer, actor, prior, request);

    var before = head(scope, intent.graphId(), intent.operationId());
    var ticket = new Ticket(space, intent.requestId(), actor.actorId(), write(request), null, null);
    try {
      db.reserve(ticket);
    } catch (DuplicateKeyException raced) {
      return replay(bearer, actor, db.ticket(space, intent.requestId()), request);
    }

    try {
      execute(bearer, actor, before, request);
    } catch (RunStartException refused) {
      reject(intent, refused.code());
    } catch (SecurityException denied) {
      reject(intent, "SCOPE_DENIED");
    } catch (WireException invalid) {
      reject(intent, invalid.diagnostic().code());
    } catch (RuntimeException unknown) {
      // 提交回执可能已丢失。条件拒绝不能覆盖原决定，也不能释放已生效候选。
      LoggerFactory.getLogger(getClass()).warn("采样准备待核对 {}", unknown.getClass().getSimpleName());
      reject(intent, "POINT_PREPARATION_FAILED");
    }
    return replay(bearer, actor, db.ticket(space, intent.requestId()), request);
  }

  private void execute(String bearer, Actor actor, Head before, Request request) {
    var intent = request.intent;
    var action = intent.action();
    var state = before.state;
    long started = System.nanoTime();
    if (action.transfer() && !state.actions().contains(action))
      throw new RunStartException("ACTIVATION_NOT_GRANTED", 403);
    state.require(intent);
    boolean transfer = action.transfer();
    if ((transfer || action == Action.RESUME) && !actor.actorId().equals(state.run().actor())) throw denied();
    boolean publish = action == Action.PUBLISH;
    boolean start = action == Action.START;
    boolean activate = start || action == Action.RESUME || transfer;
    boolean reserve = false;
    long deadline = request.retryUntilMillis;
    if (deadline != 0 && (!activate || transfer || deadline > actor.validUntilMillis()
        || deadline > System.currentTimeMillis() + 30000)) throw new RunStartException("RETRY_NOT_AUTHORIZED", 403);
    validate(actor, null, deadline);

    Material acquired = null;
    Preparation preparation = null;
    Access access = null;
    if (publish || activate) {
      access = protection.access(bearer, space);
      if (publish) {
        var command = new Command(intent.requestId(), state.graph(), state.graph(),
            intent.graphRevision(), intent.planFingerprint());
        acquired = protection.candidate(bearer, actor, command, state, access);
        var publication = evidence(acquired).publication();
        reserve = publication != null && intent.requestId().equals(publication.requestId());
      } else if (transfer) {
        var destination = state.destination(action);
        if (!SamplingHandover.compare(state.run(), destination).compatible())
          throw new RunStartException("POINT_STATE_INCOMPATIBLE", 409);
        protection.check(bearer, actor, access, state.run(), false);
        acquired = destination.forRun(actor.actorId());
      } else {
        if (start) protection.check(bearer, actor, access, state.published(), false);
        acquired = start ? state.published().forRun(actor.actorId()) : state.run();
      }
      var host = awaitHost(bearer, actor, acquired, activate, deadline);
      if (transfer && !before.gate.host().equals(host)) throw new RunStartException("WORKER_SESSION_CHANGED", 409);
      if (activate) preparation = new Preparation(acquired, host, "prepare-" + UUID.randomUUID(),
          start ? acquired.owner() : state.operation());

      // 跨库调用前记下失败时要中止的原预留、独立引用和被动会话。恢复失败仍由暂停实例持有引用。
      var abort = new Settlement(reserve ? evidence(acquired).publication() : null,
          publish || start || transfer ? acquired : null, preparation);
      if (db.stage(space, intent.requestId(), write(abort)) != 1) throw conflict();
      if (publish || start || transfer) protection.acquire(bearer, request.scope, access, acquired, reserve);
    }

    InitialUnitPreparation.Ready ready = null;
    if (activate) {
      var command = preparation.command(request.scope);
      WorkerPreparation.Receipt receipt;
      try {
        receipt = worker.prepare(command);
      } catch (RunStartException failure) {
        if (!"WORKER_COMMAND_CAPACITY".equals(failure.code())) throw failure;
        // 容量检查后可能被抢占。Worker 明确未接单时无需写关闭墓碑，释放本次新申请的引用。
        var cleanup = new Settlement(null, start || transfer ? acquired : null, null);
        if (db.stage(space, intent.requestId(), write(cleanup)) != 1) throw conflict();
        throw new RunStartException("WAITING_CAPACITY", 409);
      }
      receipt.require(command);
      if (!WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(receipt.state())) throw conflict();
      ready = worker.prepareUnits(command);
      try {
        ready.require(command, InitialUnitPreparation.Layout.from(command));
      } catch (IllegalArgumentException partial) {
        throw new RunStartException("PARTITIONS_INCOMPLETE", 409);
      }
    }

    if (acquired != null) {
      access = protection.access(bearer, space);
      protection.check(bearer, actor, access, acquired, publish, reserve);
      var host = worker.pointHost();
      protection.host(space, acquired, host, false);
      if (activate) {
        if (!preparation.host.equals(host.identity())) throw new RunStartException("WORKER_SESSION_CHANGED", 409);
        var command = preparation.command(request.scope);
        var live = worker.query(command);
        if (live == null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(live.state())) throw conflict();
        live.require(command);
      }
    }
    if (state.revision() == 0) db.ensure(space, state.graph(), write(before));

    // 先冻结整个会话。若停止或另一条命令已决定，清理候选会释放本轮屏障。
    if (transfer && !before.equals(head(request.scope, state.graph(), null))) throw conflict();
    var frozen = transfer ? boundaries(before, ready) : null;
    var current = refresh(bearer, actor);
    commit(before, request, acquired, preparation, ready, current, access, frozen, started);
  }

  private IdentityProof awaitHost(String bearer, Actor actor, Material candidate, boolean capacity, long deadline) {
    while (true) {
      validate(actor, null, deadline);
      var host = worker.pointHost();
      try {
        protection.host(space, candidate, host, capacity);
        return host.identity();
      } catch (RunStartException unavailable) {
        if (deadline == 0 || !"WAITING_CAPACITY".equals(unavailable.code())) throw unavailable;
      }

      // 只在本次显式授权窗口内等容量，不保存凭据或在重启后自动重试。
      try {
        Thread.sleep(Math.min(250, Math.max(1, deadline - System.currentTimeMillis())));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new RunStartException("RETRY_INTERRUPTED", 409);
      }
      refresh(bearer, actor);
    }
  }

  private Actor refresh(String bearer, Actor original) {
    var current = authorize(bearer, space);
    if (!Scope.of(original).equals(Scope.of(current)) || !original.actorId().equals(current.actorId())
        || original.validUntilMillis() <= System.currentTimeMillis()) throw denied();
    return new Actor(current.tenantId(), current.orgId(), space, current.actorId(), current.serviceActor(),
        Math.min(current.validUntilMillis(), original.validUntilMillis()));
  }

  private static void validate(Actor actor, Access access, long deadline) {
    long now = System.currentTimeMillis();
    if (now >= actor.validUntilMillis()) throw denied();
    if (access != null) access.check(false);
    if (deadline != 0 && now >= deadline) throw new RunStartException("RETRY_EXPIRED", 409);
  }

  private void commit(Head before, Request request, Material acquired, Preparation preparation,
                      InitialUnitPreparation.Ready ready, Actor actor, Access access,
                      SamplingTransfer.Report frozen, long started) {
    var intent = request.intent;
    var previous = before.state;
    var next = frozen == null ? previous.transition(intent, acquired, preparation == null ? null : preparation.host)
        : previous.transfer(intent, acquired, preparation.host, SamplingHandover.seal(previous, frozen, intent.action()));
    int count = intent.action() == Action.START ? partitions : before.partitions;
    var gate = before.gate;
    if (preparation != null) {
      gate = SamplingGate.issue(next, preparation.command(request.scope), preparation.host, ready,
          Math.min(actor.validUntilMillis(), access.validUntilMillis()), count, frozen == null ? null : frozen.digest());
    } else if (next.status() != Status.RUNNING) gate = null;
    var origins = frozen == null ? before.origins
        : before.grant().stateOrigins(ExecutionPlanCodec.read(previous.run().frozen()));
    var result = new Head(next, gate, count, intent.action() == Action.START ? null : origins);
    var receipt = new Receipt(intent, "CONFIRMED", null, next.status().name(),
        Long.toString(next.revision()), next.operation(), frozen == null ? null : next.run().version(), null,
        frozen == null ? null : frozen.cuts().stream().map(c -> SamplingHandover.position(c.head())).toList());
    var close = before.gate != null && (gate == null || frozen != null)
        ? new Preparation(previous.run(), before.gate.host(), before.gate.commandId(), previous.operation()) : null;
    var work = switch (intent.action()) {
      case PUBLISH -> {
        var publication = evidence(acquired).publication();
        yield new Settlement(publication != null && intent.requestId().equals(publication.requestId())
            ? publication : null, previous.published(), null);
      }
      case ACTIVATE, ROLLBACK -> new Settlement(null, previous.run(), close, preparation.id);
      case STOP -> new Settlement(null, previous.run(), close);
      case PAUSE -> new Settlement(null, null, close);
      // 事件的父槽仅持有原包，不分发旧采样许可。分区写权必须经过独立的 v2 原点签发。
      case START, RESUME -> new Settlement(null, null, null,
          SamplingProtection.auditOnly(ExecutionPlanCodec.read(next.run().frozen())) ? null : preparation.id);
      default -> null;
    };

    tx.executeWithoutResult(status -> {
      if (db.lock(space, previous.graph()) != previous.revision()) throw conflict();
      validate(actor, access, request.retryUntilMillis);
      if (frozen != null && (before.gate.validUntilMillis() <= System.currentTimeMillis()
          || System.nanoTime() - started >= 30_000_000_000L)) throw new RunStartException("POINT_TRANSFER_TIMEOUT", 409);
      if (db.update(space, next.graph(), next.operation(), next.revision(), write(result)) != 1
          || db.finish(space, intent.requestId(), write(receipt), ready == null ? null : write(result.gate),
              work == null ? null : write(work)) != 1) throw conflict();
      validate(actor, access, request.retryUntilMillis);
    });
  }

  /** 正式提交方在同一规则行锁内使用许可。暂停、停止、换代或任一依赖撤权后，旧凭据全部失效。 */
  public void withPermit(String bearer, IdentityProof host, PartitionCommit.Permit permit, Runnable append) {
    var key = permit.partition();
    var actor = authorize(bearer, key.spaceId().value());
    var head = head(Scope.of(actor), null, key.runScope().value());
    if (head.gate == null || !head.state.run().actor().equals(actor.actorId())) throw denied();
    head.gate.require(host, permit, System.currentTimeMillis());

    var access = protection.access(bearer, space);
    protection.check(bearer, actor, access, head.state.run(), false);
    var current = worker.pointHost();
    protection.host(space, head.state.run(), current, false);
    var command = new Preparation(head.state.run(), host, head.gate.commandId(), head.state.operation())
        .command(head.state.scope());
    var live = worker.query(command);
    if (live == null || !WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(live.state())) throw denied();
    live.require(command);
    var refreshed = refresh(bearer, actor);

    tx.executeWithoutResult(status -> {
      if (db.lock(space, head.state.graph()) != head.state.revision()) throw conflict();
      validate(refreshed, access, 0);
      head.gate.require(current.identity(), permit, System.currentTimeMillis());
      append.run();
      validate(refreshed, access, 0);
      head.gate.require(current.identity(), permit, System.currentTimeMillis());
    });
  }

  private void reject(Intent intent, String reason) {
    var receipt = new Receipt(intent, "REJECTED", reason, null, null, null);
    db.reject(space, intent.requestId(), write(receipt));
  }

  public void expire() {
    for (var ticket : db.abandoned(space)) {
      var request = read(ticket.intentBody().getBytes(UTF_8), Request.class);
      reject(request.intent, "PREPARATION_EXPIRED");
    }
    // 释放本地已知的包、快照和会话不需要用户令牌。写权决定及许可安装只能由原请求重新核权。
    for (var ticket : db.due(space)) {
      try {
        var work = read(ticket.settlementBody().getBytes(UTF_8), Settlement.class);
        if (work.publication == null && work.activate == null) {
          var request = read(ticket.intentBody().getBytes(UTF_8), Request.class);
          cleanup(ticket, request.scope, work);
        }
      } catch (RuntimeException unavailable) {
        LoggerFactory.getLogger(getClass()).warn("采样引用释放待重试 {}", unavailable.getClass().getSimpleName());
      }
    }
  }
}
