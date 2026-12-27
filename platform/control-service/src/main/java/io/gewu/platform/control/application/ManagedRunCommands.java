package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.RunStartException;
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

  public ManagedRunCommands(RunPreparationAuthority auth, ManagedRunHost host, ManagedRunLifecycle runs,
                            RunTransferMapper mapper, Clock clock) {
    this.auth = auth;
    this.host = host;
    this.runs = runs;
    this.mapper = mapper;
    this.clock = clock;
  }

  private ManagedRunHost.Policy authorize(String bearer, Scope scope, boolean write) {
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
    }
    return policy;
  }

  public Status current(String bearer, Scope scope) {
    var policy = authorize(bearer, scope, false);
    var body = mapper.current(scope);
    if (body == null) throw new RunStartException("MANAGED_RUN_NOT_FOUND", 404);
    var state = read(body.getBytes(UTF_8), State.class);
    var actions = policy.operations().stream().filter(op -> !state.interrupted()
        && (op == Operation.START) == (state.plan() == null)
        && (op != Operation.ROLLBACK || state.previous() != null)).sorted().toList();
    return project(state, actions);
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
    var policy = authorize(bearer, scope, false);
    var decision = original(scope, new Identity(policy.actorId()), request);
    if (decision == null) throw new RunStartException("COMMAND_NOT_OBSERVED", 404);
    return receipt(decision);
  }

  public Receipt execute(String bearer, Scope scope, Identity request, Confirmation input) {
    var actor = new Identity(authorize(bearer, scope, true).actorId());
    if (!Boolean.TRUE.equals(input.confirmed()) || input.operation() == null || input.revision() == null)
      throw new RunStartException("OPERATOR_CONFIRMATION_REQUIRED", 400);
    var prior = original(scope, actor, request);
    Command command;
    if (prior != null) command = prior.command();
    else if (input.operation() == Operation.REVOKE)
      command = new Command(scope, request, Long.parseLong(input.revision()), Operation.REVOKE, null, null,
          null, null, null, true);
    else command = host.command(scope, actor, request);

    require(input.equals(new Confirmation(Long.toString(command.revision()), command.operation(),
        version(command), command.fingerprint() == null ? null : command.fingerprint().value(), true)), "COMMAND_CONFLICT");
    return receipt(runs.execute(actor, command));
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
