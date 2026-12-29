package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.CodecRef;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.TransferChecks.Reservation;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.control.persistence.RunTransferMapper;
import java.time.Clock;
import java.util.*;
import static io.gewu.platform.control.client.ControlJson.read;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 运行命令只接收运维确认。历史决定与当前状态分别读取，切点责任不能解释为实时交付进度。 */
public final class ManagedRunCommands {
  public record Confirmation(String revision, Operation operation, String version, String fingerprint,
                             Boolean confirmed) {}
  public record Origin(String stage, String partition, String epoch, String inheritedSequence,
                       List<String> activeAlarms, List<String> openWindows,
                       boolean pendingDelivery, boolean pendingHandoff) {}
  public record Status(String revision, String activeVersion, boolean interrupted, List<Origin> origins,
                       List<Operation> allowedOperations) {}
  public record Receipt(String requestId, Operation operation, String requestedRevision, String requestedVersion,
                        String result, Status atDecision) {}

  private final RunPreparationAuthority auth;
  private final ManagedRunHost host;
  private final ManagedRunLifecycle runs;
  private final RunTransferMapper mapper;
  private final Clock clock;
  private final SamplingRuntimeSessions sampling;

  public ManagedRunCommands(RunPreparationAuthority auth, ManagedRunHost host, ManagedRunLifecycle runs,
                            RunTransferMapper mapper, Clock clock) {
    this(auth, host, runs, mapper, clock, null);
  }

  public ManagedRunCommands(RunPreparationAuthority auth, ManagedRunHost host, ManagedRunLifecycle runs,
                            RunTransferMapper mapper, Clock clock, SamplingRuntimeSessions sampling) {
    this.sampling = sampling;
    this.auth = auth;
    this.host = host;
    this.runs = runs;
    this.mapper = mapper;
    this.clock = clock;
  }

  private record Authorized(ManagedRunHost.Policy policy, RunStart.Actor actor, long expiresAt) {}

  private Authorized authorize(String bearer, Scope scope, boolean write) {
    var viewer = auth.authorizeObservation(bearer, scope.space().value());
    var policy = host.policy(scope, new Identity(viewer.actorId()));
    if (!viewer.tenantId().equals(policy.tenantId()) || !viewer.orgId().equals(policy.orgId())
        || !viewer.spaceId().equals(policy.spaceId()) || !viewer.serviceActor().equals(policy.serviceActor())
        || viewer.validUntilMillis() <= clock.millis()) throw new SecurityException();
    if (write) {
      var actor = auth.authorize(bearer, scope.space().value());
      if (!actor.actorId().equals(viewer.actorId()) || !actor.tenantId().equals(viewer.tenantId())
          || !actor.orgId().equals(viewer.orgId()) || !actor.spaceId().equals(viewer.spaceId())
          || !actor.serviceActor().equals(viewer.serviceActor()) || actor.validUntilMillis() <= clock.millis()
          || viewer.validUntilMillis() <= clock.millis()) throw new SecurityException();
      return new Authorized(policy, actor, Math.min(viewer.validUntilMillis(), actor.validUntilMillis()));
    }
    return new Authorized(policy, null, viewer.validUntilMillis());
  }

  /** 仅由控制端准备宿主提供，禁止用表单参数、隔离回放目录或客户端报告替代。 */
  public record Admission(Map<Identity, Proof> proofs, Target target, Assets assets,
                          PartitionPlanner.Request partitions, PartitionPlanner.Strategy strategy) {
    public Admission { proofs = Map.copyOf(proofs); }
  }

  public record Handoff(CodecRef codec, List<Branch> calendars, Reservation reservation,
                        Map<Slot, Cut> cuts, Map<Slot, Image> restored, long restoreBytes) {
    public Handoff {
      calendars = List.copyOf(calendars);
      cuts = Map.copyOf(cuts);
      restored = Map.copyOf(restored);
    }
  }

  /**
   * 在线发布前重新取权威修订，授权、取图和分区编译均在事务外。只有已持有包、写权、防环证明及
   * 固定会话预留的控制宿主才可调用。held 仅复核本地持有状态，不能在控制行锁内再发 RPC。
   * 返回值由准备宿主持有至决定查明或预留撤回。缺图或过期均不登记命令。
   */
  public AutoCloseable publish(String bearer, Command command, RunStart.Command graph,
                               Admission input, Handoff handoff, java.util.function.BooleanSupplier held) {
    var scope = command.scope();
    var authorized = authorize(bearer, scope, true);
    var policy = authorized.policy();
    require(command.operation() != Operation.REVOKE && command.confirmed()
        && policy.operations().contains(command.operation())
        && command.request().value().equals(graph.requestId())
        && scope.rules().value().equals(graph.graphId()), "RUN_PREPARATION_REQUIRED");
    var actor = authorized.actor();

    var frozen = auth.plan(bearer, actor, graph);
    var plan = ExecutionPlanCodec.read(RunStart.Spec.from(graph, frozen).frozen());
    var compiled = OperatorPlanAdmission.compile(plan, input.proofs(), input.target(), input.assets(),
        input.partitions(), input.strategy());
    var sdk = new PackageDigest(command.target().sdkDigest());
    var prepared = Plan.freeze(scope, command.version(), compiled, sdk, handoff.codec(), handoff.calendars());
    require(prepared.fingerprint().equals(command.fingerprint())
        && command.target().equals(handoff.reservation().session())
        && prepared.fingerprint().equals(handoff.reservation().fingerprint())
        && prepared.packages().equals(handoff.reservation().packages()), "RUN_PREPARATION_MISMATCH");

    var proof = new ManagedRunLifecycle.Evidence(compiled, sdk, handoff.codec(), handoff.calendars(),
        handoff.reservation(), handoff.cuts(), handoff.restored(), handoff.restoreBytes());
    return host.prepare(new Identity(actor.actorId()), command, proof,
        () -> authorized.expiresAt() > clock.millis() && held.getAsBoolean());
  }

  public Object channel(String bearer, Scope scope, boolean execute) {
    return channel(bearer, scope, execute, null);
  }

  public Object channel(String bearer, Scope scope, boolean execute, Long segment) {
    return channel(bearer, scope, execute, segment, null);
  }

  public Object resident(String bearer, Scope scope, SamplingChannel.Action operation, long generation) {
    if (operation == null || generation <= 0) throw new IllegalArgumentException("CHANNEL_GENERATION_REQUIRED");
    return channel(bearer, scope, operation != SamplingChannel.Action.READ
        && operation != SamplingChannel.Action.VALIDITY, generation, operation);
  }

  public record ChannelApproval(String rule, String run, String graphId, String graphRevision, String version,
                                String compiledFingerprint, String requestId, String mode, boolean canStart) {}

  /** 只有原主体可读取本次运行。回查持久决定，避免把旧会话的内存记录当成当前 START。 */
  public ChannelApproval channelApproval(String bearer, Scope scope) {
    return authorizedChannel(bearer, scope, false, policy -> {
      var view = sampling.approval(bearer, scope, policy);
      var decision = original(scope, new Identity(policy.actorId()), new Identity(view.requestId()));
      require(decision != null && decision.command().operation() == Operation.START
          && "START".equals(decision.result())
          && decision.command().version().value().equals(view.version())
          && decision.command().fingerprint().value().equals(view.compiledFingerprint())
          && decision.state().equals(readCurrent(scope)), "RUN_PREPARATION_REQUIRED");
      return view;
    });
  }

  private <T> T authorizedChannel(String bearer, Scope scope, boolean execute,
                                  java.util.function.Function<ManagedRunHost.Policy, T> action) {
    var policy = authorize(bearer, scope, execute).policy();
    require(sampling != null && policy.operations().contains(Operation.START), "CHANNEL_APPROVAL_REQUIRED");
    var reader = auth.authorizeSampleResults(bearer, scope.space().value());
    if (!policy.actorId().equals(reader.actorId()) || !policy.tenantId().equals(reader.tenantId())
        || !policy.orgId().equals(reader.orgId()) || !policy.spaceId().equals(reader.spaceId())
        || !policy.serviceActor().equals(reader.serviceActor()) || reader.validUntilMillis() <= clock.millis())
      throw new SecurityException();
    var result = action.apply(policy);
    if (reader.validUntilMillis() <= clock.millis()) throw new SecurityException();
    authorize(bearer, scope, false);
    return result;
  }

  private Object channel(String bearer, Scope scope, boolean execute, Long segment, SamplingChannel.Action operation) {
    var result = authorizedChannel(bearer, scope, execute, policy -> operation == null
        ? sampling.advance(bearer, scope, policy, execute, segment)
        : sampling.advance(bearer, scope, policy, execute, segment, operation));
    return result instanceof io.gewu.platform.plan.SamplingChannel.Result samplingResult
        ? samplingResult.summary() : result;
  }

  /** 先查原号的持久 START 决定，再按当前主体和样本字段权只读原批。命令成功不替代计算确认。 */
  public PowerDispatch.Summary originalPower(String bearer, Scope scope, Identity request) {
    var receipt = lookup(bearer, scope, request);
    require(PowerPlan.RULE.equals(scope.rules()) && receipt.operation() == Operation.START
        && "START".equals(receipt.result()), "POWER_START_REQUIRED");
    var result = channel(bearer, scope, false);
    if (!(result instanceof PowerDispatch.Summary summary) || !summary.requestId().equals(request.value()))
      throw new RunStartException("CHANNEL_RECEIPT_MISMATCH", 409);
    return summary;
  }

  public Status current(String bearer, Scope scope) {
    var policy = authorize(bearer, scope, false).policy();
    var state = readCurrent(scope);
    var actions = policy.operations().stream().filter(op -> !state.interrupted()
        && (op == Operation.START) == (state.plan() == null)
        && (op != Operation.ROLLBACK || state.previous() != null)).sorted().toList();
    return project(state, actions);
  }

  private State readCurrent(Scope scope) {
    var body = mapper.current(scope);
    if (body == null) throw new RunStartException("MANAGED_RUN_NOT_FOUND", 404);
    return read(body.getBytes(UTF_8), State.class);
  }

  private Decision original(Scope scope, Identity actor, Identity request) {
    var body = mapper.decision(scope, request.value());
    if (body == null) return null;
    var value = read(body.getBytes(UTF_8), Decision.class);
    if (!actor.equals(value.actor()) || !scope.equals(value.command().scope())
        || !request.equals(value.command().request())) throw new SecurityException();
    return value;
  }

  public Receipt lookup(String bearer, Scope scope, Identity request) {
    var policy = authorize(bearer, scope, false).policy();
    var decision = original(scope, new Identity(policy.actorId()), request);
    if (decision == null) throw new RunStartException("COMMAND_NOT_OBSERVED", 404);
    return receipt(decision);
  }

  public Receipt execute(String bearer, Scope scope, Identity request, Confirmation input) {
    var authorized = authorize(bearer, scope, true);
    var actor = new Identity(authorized.actor().actorId());
    if (!Boolean.TRUE.equals(input.confirmed()) || input.operation() == null || input.revision() == null)
      throw new RunStartException("OPERATOR_CONFIRMATION_REQUIRED", 400);
    var prior = original(scope, actor, request);
    Command command;
    if (prior != null) command = prior.command();
    else if (sampling != null && input.operation() == Operation.START
        && ("stage-planner-v1".equals(scope.rules().value())
            || EventPlan.RULE.equals(scope.rules()) || AlarmPlan.RULE.equals(scope.rules())
            || MeterPlan.RULE.equals(scope.rules()) || PowerPlan.RULE.equals(scope.rules())))
      return receipt(sampling.start(bearer, scope, actor, request, input, authorized.expiresAt()));
    else if (input.operation() == Operation.REVOKE)
      command = new Command(scope, request, Long.parseLong(input.revision()), Operation.REVOKE, null, null,
          null, null, null, true);
    else command = host.command(scope, actor, request);

    require(input.equals(new Confirmation(Long.toString(command.revision()), command.operation(),
        version(command), command.fingerprint() == null ? null : command.fingerprint().value(), true)), "COMMAND_CONFLICT");
    var decision = runs.execute(actor, command);
    if (sampling != null && command.operation() == Operation.REVOKE && decision.state().interrupted())
      sampling.stop(scope);
    return receipt(decision);
  }

  private static String version(Command command) {
    return command.version() == null ? null : command.version().value();
  }

  private static Receipt receipt(Decision decision) {
    var cmd = decision.command();
    return new Receipt(cmd.request().value(), cmd.operation(), Long.toString(cmd.revision()), version(cmd),
        decision.result(), project(decision.state(), List.of()));
  }

  private static Status project(State state, List<Operation> actions) {
    var origins = state.grants().stream().map(grant -> {
      var point = grant.origin();
      return new Origin(grant.slot().stage().value(), grant.slot().partition().value(),
          Long.toString(grant.epoch()), Long.toString(point.head().commitSeq()),
          point.alarms().stream().map(Identity::value).sorted().toList(),
          point.windows().stream().map(Identity::value).sorted().toList(),
          point.pendingDelivery(), point.pendingHandoff());
    }).toList();
    return new Status(Long.toString(state.revision()), state.plan() == null ? null : state.plan().version().value(),
        state.interrupted(), origins, actions);
  }
}
