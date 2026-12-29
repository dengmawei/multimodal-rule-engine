package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.control.application.SamplingRuntimeWire.*;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static io.gewu.platform.control.application.ManagedRunSample.actor;
import static io.gewu.platform.control.application.ManagedRunSample.digest;
import static io.gewu.platform.control.application.ManagedRunSample.first;
import static io.gewu.platform.control.application.ManagedRunSample.id;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 从正式控制命令入口验证路由。持久决定查证与首次 Worker 预留必须分离。 */
class ManagedStartDispatchTest {
  private final Clock clock = Clock.systemUTC();
  private final RunPreparationAuthority auth = mock(RunPreparationAuthority.class);
  private final RunTransferMapper mapper = mock(RunTransferMapper.class);
  private final ManagedRunLifecycle runs = mock(ManagedRunLifecycle.class);
  private final Identity request = id("prepare");
  private final String user = "caller";
  private final ManagedRunCommands.Confirmation input = new ManagedRunCommands.Confirmation(
      "0", Operation.START, "v1", digest("plan").value(), true);

  private ManagedRunHost host(Scope scope) {
    var grant = new ManagedRunHost.Policy("tenant", "org", "plant", "service", actor.value(),
        scope.rules().value(), scope.run().value(), Long.MAX_VALUE, Set.of(Operation.START));
    when(auth.authorizeObservation(user, "plant")).thenReturn(new SampleObservation.Viewer(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE));
    when(auth.authorize(user, "plant")).thenReturn(new RunStart.Actor(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE));
    return new ManagedRunHost(() -> new ManagedRunHost.Policy[]{grant}, clock);
  }

  @ParameterizedTest
  @ValueSource(strings = {"stage-planner-v1", "managed-window-timely-v1", "managed-group-alarm-v1",
      "managed-meter-reports-v1", "managed-power-integral-v1"})
  void dispatchesOnceThenUsesTheOriginalDecision(String rule) {
    var scope = new Scope(id("plant"), id(rule), id("operation"));
    var sessions = mock(SamplingRuntimeSessions.class);
    var commands = new ManagedRunCommands(auth, host(scope), runs, mapper, clock, sessions);
    var command = new Command(scope, request, 0, Operation.START, id("v1"), digest("plan"), first, null, null, true);
    var decision = new Decision(actor, command, "START", State.empty(), List.of());
    when(sessions.start(user, scope, actor, request, input, Long.MAX_VALUE)).thenReturn(decision);
    var receipt = commands.execute(user, scope, request, input);
    assertEquals("START", receipt.result());

    when(mapper.decision(scope, request.value())).thenReturn(ControlJson.write(decision));
    when(runs.execute(actor, command)).thenReturn(decision);
    assertEquals(receipt, commands.lookup(user, scope, request));
    assertEquals(receipt, commands.execute(user, scope, request, input));
    var changed = new ManagedRunCommands.Confirmation("0", Operation.START, "v1", digest("other").value(), true);
    assertEquals("COMMAND_CONFLICT", assertThrows(Refused.class,
        () -> commands.execute(user, scope, request, changed)).getMessage());
    verify(sessions).start(user, scope, actor, request, input, Long.MAX_VALUE);
    verifyNoMoreInteractions(sessions);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void missingSessionRefusesBeforeReplanningButAfterAuthorization(boolean execute) {
    var scope = new Scope(id("plant"), id("stage-planner-v1"), id("operation"));
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var host = host(scope);
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, null, null, null, null, null, null, null, null);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    var reader = new io.gewu.platform.control.domain.SampleResultPolicy.Reader(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE);
    when(auth.authorizeSampleResults(user, "plant")).thenReturn(reader);
    assertEquals("RUN_PREPARATION_REQUIRED", assertThrows(Refused.class,
        () -> commands.channel(user, scope, execute)).getMessage());
    verify(auth).authorizeObservation(user, "plant");
    verify(auth, times(execute ? 1 : 0)).authorize(user, "plant");
    verify(auth).authorizeSampleResults(user, "plant");

    // 撤销样本权限，或者主体不同，均不得借缺会话错误推测本机槽位。
    var other = new io.gewu.platform.control.domain.SampleResultPolicy.Reader(
        "tenant", "org", "plant", "other", "service", Long.MAX_VALUE);
    when(auth.authorizeSampleResults(user, "plant")).thenReturn(other).thenThrow(new SecurityException());
    assertThrows(SecurityException.class, () -> commands.channel(user, scope, execute));
    assertThrows(SecurityException.class, () -> commands.channel(user, scope, execute));
    verifyNoInteractions(planner, worker, runs, mapper);
  }

  @Test void stopDuringPlanRecheckInvalidatesThisAttemptAndBlocksFurtherPlanning() {
    var scope = new Scope(id("plant"), id("stage-planner-v1"), id("operation"));
    var host = host(scope);
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, null, null, null, null, null, null, null, null);
    var candidate = mock(SamplingRuntimePlanner.Candidate.class, RETURNS_DEEP_STUBS);
    var ready = candidate.ready();
    var owner = new io.gewu.platform.control.domain.PointRule.Scope("tenant", "org", "plant", "service");
    when(ready.current().state().scope()).thenReturn(owner);
    when(ready.current().state().run().actor()).thenReturn(actor.value());
    when(ready.current().state().run().version()).thenReturn("v1");
    when(ready.worker().identity()).thenReturn(first);
    when(ready.expiresAtMillis()).thenReturn(Long.MAX_VALUE);
    when(ready.command().plan().rules()).thenReturn(scope.rules());
    when(ready.command().commandId()).thenReturn("command");
    var snapshot = SamplingArchiveTest.pressure();
    when(ready.inputs().snapshot()).thenReturn(snapshot);
    when(candidate.compiled().graph().rules()).thenReturn(scope.rules());
    when(candidate.compiled().space()).thenReturn(scope.space());
    when(candidate.compiled().fingerprint()).thenReturn(digest("plan"));
    when(planner.current(candidate)).thenReturn(true);

    var prepared = mock(Prepared.class, RETURNS_DEEP_STUBS);
    var origin = mock(Origin.class, RETURNS_DEEP_STUBS);
    var format = origin.format();
    when(format.packageDigest()).thenReturn(ManagedRunSample.sdk);
    when(origin.head().partition().stageId()).thenReturn(id("source"));
    when(origin.head().partition().partitionId()).thenReturn(id("p0"));
    when(prepared.receipt().state()).thenReturn(WorkerPreparation.Receipt.OPERATORS_PREPARED);
    when(prepared.reservation().session()).thenReturn(first);
    when(prepared.origins()).thenReturn(List.of(origin));
    when(worker.format(any(Key.class))).thenReturn(format);
    when(worker.reserve(any(Reserve.class))).thenReturn(prepared);
    when(worker.origins(any(Key.class))).thenReturn(prepared);
    when(runs.execute(eq(actor), any())).thenAnswer(call ->
        new Decision(actor, call.getArgument(1), "START", State.empty(), List.of()));

    // 首次预留正常，在第二次完整规划的远程调用中停领。返回的原候选仍不能开启通道。
    when(planner.forOperation(user, "plant", "operation")).thenReturn(candidate).thenAnswer(call -> {
      sessions.stop(scope);
      return candidate;
    });
    sessions.start(user, scope, actor, request, input, Long.MAX_VALUE);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    when(auth.authorizeSampleResults(user, "plant")).thenReturn(new io.gewu.platform.control.domain.SampleResultPolicy.Reader(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE));
    for (boolean execute : List.of(true, true, false))
      assertEquals("RUN_PREPARATION_REQUIRED", assertThrows(Refused.class,
          () -> commands.channel(user, scope, execute)).getMessage());
    verify(planner, times(2)).forOperation(user, "plant", "operation");
    verify(worker, never()).advance(any(io.gewu.platform.plan.SamplingChannel.Start.class));
  }

  @Test void unsupportedRuleCannotEnterTheFixedSession() {
    var scope = new Scope(id("plant"), id("unsupported"), id("operation"));
    var sessions = mock(SamplingRuntimeSessions.class);
    var commands = new ManagedRunCommands(auth, host(scope), runs, mapper, clock, sessions);
    assertEquals("RUN_PREPARATION_REQUIRED", assertThrows(Refused.class,
        () -> commands.execute(user, scope, request, input)).getMessage());
    verifyNoInteractions(sessions, runs);
  }

  @ParameterizedTest
  @ValueSource(strings = {"managed-window-timely-v1", "managed-group-alarm-v1", "managed-meter-reports-v1",
      "managed-power-integral-v1"})
  void auditOnlyRequestCannotReserveASamplingPlan(String rule) {
    var scope = new Scope(id("plant"), id(rule), id("operation"));
    var plan = mock(ExecutionPlan.class);
    when(plan.rules()).thenReturn(scope.rules());
    assertTrue(SamplingProtection.auditOnly(plan));
    when(plan.rules()).thenReturn(id("stage-planner-v1"));
    assertFalse(SamplingProtection.auditOnly(plan));

    var host = host(scope);
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var candidate = mock(SamplingRuntimePlanner.Candidate.class, RETURNS_DEEP_STUBS);
    when(planner.forOperation(user, "plant", "operation")).thenReturn(candidate);
    when(candidate.compiled().graph().rules()).thenReturn(id("stage-planner-v1"));
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, null, null, null, null, null, null, null, null);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    assertEquals("PUBLISHED_PLAN_MISMATCH", assertThrows(Refused.class,
        () -> commands.execute(user, scope, request, input)).getMessage());
    verifyNoInteractions(worker, runs);
  }
}
