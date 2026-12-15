package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.plan.DebugRun;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.GraphDebugSessionMapper;
import io.gewu.platform.workbench.graph.persistence.GraphDebugSessionMapper.Row;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/** 工作台固定创建意图。业务样本仅从有读取权限的单独接口返回。 */
public final class DebugSessions {
  public record Spec(String graphId, String graphRevision, String planFingerprint, DebugFixture fixture,
      String selectedNodeId, NodeSamplePlanning.Selection nodeSample) {
    public Spec {
      new Identity(graphId);
      new Revision(graphRevision);
      if (nodeSample == null || planFingerprint != null) new PackageDigest(planFingerprint);
      java.util.Objects.requireNonNull(fixture);
      if (selectedNodeId != null) new Identity(selectedNodeId);
      if (nodeSample != null && selectedNodeId == null) throw new IllegalArgumentException("DEBUG_SELECTED_OPERATOR_REQUIRED");
    }
  }

  public record View(String sessionId, String requestId, String graphId, String graphRevision,
      String snapshotDigest, String planFingerprint, String fixtureDigest, String specDigest,
      String phase, int driverCursor, String operationId, String runScope, long version, String waitReason,
      String releaseState, Long clockMillis, String selectedNodeId, String originalPlanFingerprint) {}

  public record Action(String commandId, long expectedVersion) {
    public Action {
      new Identity(commandId);
      if (expectedVersion < 0) throw new IllegalArgumentException("DEBUG_VERSION_INVALID");
    }
  }

  private final HttpPackageGraphClient permissions;
  private final GraphDraftStore drafts;
  private final GraphDebugSessionMapper sessions;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final DebugControl control;
  private final int maxActive;
  private final int unusedTtl;
  private final java.util.function.Supplier<NodeSamplePlanning> nodePlanner;

  public DebugSessions(HttpPackageGraphClient permissions, GraphDraftStore drafts, GraphDebugSessionMapper sessions,
      TransactionTemplate transaction, Clock clock, DebugControl control, int maxActive,
      java.util.function.Supplier<NodeSamplePlanning> nodePlanner, int unusedTtl) {
    this.permissions = permissions;
    this.drafts = drafts;
    this.sessions = sessions;
    this.transaction = transaction;
    this.clock = clock;
    this.control = control;
    if (maxActive < 1 || maxActive > 4096) throw new IllegalArgumentException("DEBUG_SESSION_QUOTA_INVALID");
    this.maxActive = maxActive;
    this.nodePlanner = nodePlanner;
    if (unusedTtl < 1 || unusedTtl > 86400) throw new IllegalArgumentException("DEBUG_UNUSED_TTL_INVALID");
    this.unusedTtl = unusedTtl;
  }

  public View create(String bearer, String space, String requestId, Spec spec) {
    new Identity(requestId);
    var actor = permissions.authorizeDebug(bearer, space, false);
    String json = WorkerPreparationCodec.write(spec);
    String digest = PackageDigest.ofBytes(json.getBytes(StandardCharsets.UTF_8)).value();
    var existing = sessions.byRequest(actor, requestId);
    if (existing != null) return replay(existing, digest);
    if (sessions.active(actor) >= maxActive) reclaimBudget(actor);

    var revision = new Revision(spec.graphRevision());
    var snapshot = drafts.snapshot(actor, spec.graphId(), revision);
    var plan = GraphPlanStorage.plan(snapshot.analysisJson());
    if ((plan == null && spec.nodeSample() == null) || !java.util.Objects.equals(
        plan == null ? null : plan.planFingerprint().value(), spec.planFingerprint())) {
      throw new GraphException("DEBUG_FROZEN_PLAN_REQUIRED", 409);
    }
    if (plan != null) GraphRunPreparation.verifyGraph(snapshot, revision, plan);
    var derived = spec.nodeSample() == null ? null : planner().derive(bearer,actor,spec.graphId(),revision,
        spec.selectedNodeId(),spec.nodeSample());
    String runPlan = derived == null ? spec.planFingerprint() : ExecutionPlanCodec.read(derived).planFingerprint().value();
    if (derived == null && spec.selectedNodeId() != null && plan.nodes().stream().noneMatch(node ->
        node.role() == io.gewu.platform.plan.ExecutionPlan.Role.OPERATOR
            && spec.selectedNodeId().equals(node.resolved().nodeId().value()))) {
      throw new GraphException("DEBUG_SELECTED_OPERATOR_REQUIRED", 409);
    }
    var row = new Row(UUID.randomUUID().toString(), requestId, spec.graphId(), spec.graphRevision(),
        snapshot.fingerprint().value(), runPlan, digest, spec.fixture().digest().value(), json,
        "CREATED", 0, null, null, 0, null, "NOT_ACQUIRED", spec.fixture().initialClockMillis());

    // 同请求并发创建时只保留胜出的原会话。锁等待后再次检查身份期限，失败回滚。
    return transaction.execute(status -> {
      sessions.lockSpaceBudget(actor);
      requireCurrent(actor);
      var replay = sessions.byRequest(actor, requestId);
      if (replay != null) return replay(replay, digest);
      if (sessions.active(actor) >= maxActive) throw new GraphException("DEBUG_ACTIVE_SESSION_LIMIT", 429);
      sessions.reserve(actor, row);
      if (derived != null) sessions.saveNodePlan(row.sessionId(),derived.digest().value(),derived.payload());
      var accepted = sessions.byRequest(actor, requestId);
      requireCurrent(actor);
      if (accepted == null) throw new GraphException("DEBUG_ACCEPTANCE_UNKNOWN", 503);
      return replay(accepted, digest);
    });
  }

  public View get(String bearer, String space, String id, boolean requestLookup) {
    new Identity(id);
    var actor = permissions.authorizeDebug(bearer, space, false);
    sessions.expireUnused(actor,unusedTtl);
    var row = require(requestLookup ? sessions.byRequest(actor, id) : sessions.bySession(actor, id));
    if (unusedExpired(row)) return view(row);
    var binding = binding(actor, row, spec(row));
    try {
      return observe(actor, row, binding, control.status(bearer, binding));
    } catch (GraphException missing) {
      if (unstarted(row, missing)) return view(row);
      throw missing;
    }
  }

  public Spec inputs(String bearer, String space, String id) {
    new Identity(id);
    var actor = permissions.authorizeDebug(bearer, space, true);
    return spec(require(sessions.bySession(actor, id)));
  }

  private static Spec spec(Row row) {
    byte[] bytes = row.specJson().getBytes(StandardCharsets.UTF_8);
    if (!PackageDigest.ofBytes(bytes).value().equals(row.specDigest())) throw new GraphException("DEBUG_SPEC_CORRUPT", 502);
    var spec = WorkerPreparationCodec.read(bytes, Spec.class);
    if (!row.graphId().equals(spec.graphId()) || !row.graphRevision().equals(spec.graphRevision())
        || spec.nodeSample() == null && !row.planFingerprint().equals(spec.planFingerprint())
        || !row.fixtureDigest().equals(spec.fixture().digest().value())) {
      throw new GraphException("DEBUG_SPEC_CORRUPT", 502);
    }
    return spec;
  }

  /** 控制面凭据在内部入口验证。即使用户知道另一会话 ID，也无法读取其冻结图。 */
  public GraphRunPreparation.Prepared preparation(String bearer, String space, String id, String graph, Revision revision,
      PackageDigest fingerprint, GraphRunPreparation normal) {
    new Identity(id);
    var actor = permissions.authorizeDebug(bearer, space, false);
    var row = require(sessions.bySession(actor, id));
    var fixed = spec(row);
    if (!fixed.graphId().equals(graph) || !fixed.graphRevision().equals(revision.value())
        || !row.planFingerprint().equals(fingerprint.value())) throw new GraphException("DEBUG_PLAN_MISMATCH", 409);
    var snapshot = drafts.snapshot(actor, graph, revision);
    if (!row.snapshotDigest().equals(snapshot.fingerprint().value())) throw new GraphException("DEBUG_SPEC_CORRUPT", 502);
    if (fixed.nodeSample() == null) return normal.forDebug(actor,graph,revision,fingerprint);
    var stored = sessions.nodePlan(id);
    if (stored == null) throw new GraphException("DEBUG_DERIVED_PLAN_MISSING",502);
    var plan = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(new PackageDigest(stored.payloadDigest()), stored.planPayload()));
    if (!plan.planFingerprint().equals(fingerprint)) throw new GraphException("DEBUG_PLAN_MISMATCH",502);
    planner().validateStored(actor,graph,revision,fixed.selectedNodeId(),fixed.nodeSample(),plan);
    return new GraphRunPreparation.Prepared(actor.tenantId(),actor.orgId(),space,graph,revision,plan,java.util.List.of());
  }

  private NodeSamplePlanning planner() {
    var planner = nodePlanner.get();
    if (planner == null) throw new GraphException("DEBUG_NODE_PLANNER_UNAVAILABLE",503);
    return planner;
  }

  public View command(String bearer, String space, String id, Action action, boolean cancel) {
    new Identity(id);
    var actor = permissions.authorizeDebug(bearer, space, false);
    sessions.expireUnused(actor,unusedTtl);
    sessions.dispatch(actor,id);
    var row = require(sessions.bySession(actor, id));
    if (unusedExpired(row)) {
      if (cancel) return view(row);
      throw new GraphException("DEBUG_SESSION_EXPIRED",410);
    }
    var spec = spec(row);
    var binding = binding(actor, row, spec);
    // 控制面负责判断原命令重试与前置修订。工作台缓存可能落后，不能在此抢先拒绝合法重试。
    var command = new DebugRun.Command(action.commandId(), action.expectedVersion(), binding, spec.fixture());
    return observe(actor, row, binding, control.command(bearer, command, cancel));
  }

  public DebugReports.Report report(String bearer, String space, String id) {
    new Identity(id);
    var actor = permissions.authorizeDebug(bearer, space, true);
    var row = require(sessions.bySession(actor, id));
    var spec = spec(row);
    if (unusedExpired(row)) return DebugReports.unusedExpired(view(row),spec.fixture());
    var binding = binding(actor, row, spec);
    DebugRun.Observation observation;
    try {
      observation = control.report(bearer, binding);
    } catch (GraphException missing) {
      if (unstarted(row, missing)) return DebugReports.pending(view(row), spec.fixture());
      throw missing;
    }
    var session = observe(actor, row, binding, observation.status());
    if (session.version() != observation.status().version()) throw new GraphException("DEBUG_REPORT_SUPERSEDED", 409);
    return DebugReports.evaluate(session, spec.fixture(), observation);
  }

  private View observe(GraphActor actor, Row row, DebugRun.Binding binding, DebugRun.Status status) {
    requireCurrent(actor);
    if (!binding.equals(status.binding())) throw new GraphException("DEBUG_CONTROL_BINDING_MISMATCH", 502);
    if (status.version() > row.controlVersion()) sessions.observe(GraphDebugSessionMapper.Owner.of(actor), status);
    var actual = require(sessions.bySession(actor, row.sessionId()));
    if (actual.controlVersion() < status.version() || actual.controlVersion() == status.version()
        && (!actual.phase().equals(status.phase()) || actual.driverCursor() != status.driverCursor()
        || !java.util.Objects.equals(actual.runScope(), status.runScope())
        || !java.util.Objects.equals(actual.operationId(), status.operationId()))) {
      throw new GraphException("DEBUG_CONTROL_EVIDENCE_MISMATCH", 502);
    }
    return view(actual);
  }

  private void requireCurrent(GraphActor actor) {
    if (actor.validUntilMillis() <= clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED", 401);
  }

  private static boolean unstarted(Row row, GraphException missing) {
    return row.controlVersion() == 0 && missing.status() == 404 && missing.code().equals("DEBUG_SESSION_NOT_FOUND");
  }
  private static boolean unusedExpired(Row row) { return "UNUSED_SESSION_EXPIRED".equals(row.waitReason()); }

  /** 额度不足时，从控制面校准旧终态。只有从未发送过命令的会话才允许工作台自行终结。 */
  private void reclaimBudget(GraphActor actor) {
    sessions.expireUnused(actor,unusedTtl);
    if (sessions.active(actor) < maxActive) return;
    for (var candidate : sessions.candidates(actor)) {
      var owner = new GraphDebugSessionMapper.Owner(actor.tenantId(),actor.orgId(),actor.spaceId(),candidate.actorId());
      sessions.checked(owner,candidate.sessionId());
      var row = require(sessions.owned(owner,candidate.sessionId()));
      var fixed = binding(actor,row,spec(row));
      try {
        var status = control.reconcile(fixed);
        if (!fixed.equals(status.binding())) throw new GraphException("DEBUG_CONTROL_BINDING_MISMATCH",502);
        sessions.observe(owner,status);
        if (sessions.active(actor) < maxActive) return;
      } catch (GraphException unknown) {
        // RPC 未到达或暂时不可达时保留原额度；继续创建不能挤掉仍有执行责任的范围。
        if (unknown.status() != 404 && unknown.status() != 503) throw unknown;
        return;
      }
    }
  }

  private static DebugRun.Binding binding(GraphActor actor, Row row, Spec spec) {
    return new DebugRun.Binding(row.sessionId(), actor.spaceId(), row.graphId(), row.graphRevision(),
        row.snapshotDigest(), row.planFingerprint(), row.fixtureDigest(), row.specDigest(), spec.selectedNodeId());
  }

  private static Row require(Row row) {
    if (row == null) throw new GraphException("DEBUG_SESSION_NOT_FOUND", 404);
    return row;
  }

  private static View replay(Row accepted, String digest) {
    if (!accepted.specDigest().equals(digest)) throw new GraphException("DEBUG_REQUEST_CONFLICT", 409);
    return view(accepted);
  }

  private static View view(Row row) {
    var spec = spec(row);
    return new View(row.sessionId(), row.requestId(), row.graphId(), row.graphRevision(), row.snapshotDigest(),
        row.planFingerprint(), row.fixtureDigest(), row.specDigest(), row.phase(), row.driverCursor(),
        row.operationId(), row.runScope(), row.controlVersion(), row.waitReason(), row.releaseState(), row.clockMillis(),
        spec.selectedNodeId(), spec.planFingerprint());
  }
}
