package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.CodecRef;
import io.gewu.platform.contracts.RuntimeCommit;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.plan.SamplingValidity;
import io.gewu.platform.plan.SamplingChannel.Action;
import io.gewu.platform.plan.SamplingChannel.Phase;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.SamplingPlan;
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

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void segmentCannotBorrowAnotherReaderOrReenterAfterRevocation(boolean execute) {
    var scope = new Scope(id("plant"), id("stage-planner-v1"), id("operation"));
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var host = host(scope);
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, null, null, null, null, null, null, null, null);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    var other = new io.gewu.platform.control.domain.SampleResultPolicy.Reader(
        "tenant", "other", "plant", actor.value(), "service", Long.MAX_VALUE);
    when(auth.authorizeSampleResults(user, "plant")).thenReturn(other).thenThrow(new SecurityException());
    assertThrows(SecurityException.class, () -> commands.channel(user, scope, execute, 1L));
    assertThrows(SecurityException.class, () -> commands.channel(user, scope, execute, 2L));
    verifyNoInteractions(planner, worker, runs, mapper);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void stopDuringPlanRecheckInvalidatesThisAttemptAndBlocksFurtherPlanning(boolean segmented) {
    var scope = new Scope(id("plant"), id("stage-planner-v1"), id("operation"));
    var host = host(scope);
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, null, null, null, null, null, null, null, null);
    var candidate = prepare(scope, planner, worker);
    // 首次预留正常，在第二次完整规划的远程调用中停领。返回的原候选仍不能开启通道。
    when(planner.forOperation(user, "plant", "operation")).thenReturn(candidate).thenAnswer(call -> {
      sessions.stop(scope);
      return candidate;
    });
    sessions.start(user, scope, actor, request, input, Long.MAX_VALUE);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    for (boolean execute : List.of(true, true, false))
      assertEquals("RUN_PREPARATION_REQUIRED", assertThrows(Refused.class,
          () -> commands.channel(user, scope, execute, segmented ? 1L : null)).getMessage());
    verify(planner, times(2)).forOperation(user, "plant", "operation");
    verify(worker, never()).advance(any(SamplingChannel.Start.class));
    verify(worker, never()).completed(any());
  }

  private SamplingRuntimePlanner.Candidate prepare(Scope scope, SamplingRuntimePlanner planner,
                                                    WorkerPreparationAuthority worker) {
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
    var codec = ManagedRunSample.codec;
    var format = new CodecRef(ManagedRunSample.sdk, codec.declaration(), codec.valueSchemaDigest());
    var partition = new RuntimeCommit.Partition(scope.space(), scope.run(), id("v1"), id("source"), id("p0"));
    var initial = new RuntimeCommit.Boundary(partition, 0, 0, digest("base"));
    var origin = new Origin(initial, Map.of("input", 0L), format, digest("checkpoint"),
        digest("inbox"), digest("delivery"), List.of());
    var receipt = new WorkerPreparation.Receipt("command", first.workerId(), first.sessionId(),
        "operation", digest("command").value(), WorkerPreparation.Receipt.OPERATORS_PREPARED);
    when(ready.command().workerId()).thenReturn(receipt.workerId());
    when(ready.command().sessionId()).thenReturn(receipt.sessionId());
    when(ready.command().runId()).thenReturn(receipt.runId());
    when(ready.command().digest()).thenReturn(receipt.commandDigest());
    when(ready.current().state().run().fingerprint()).thenReturn(digest("plan").value());
    when(prepared.receipt()).thenReturn(receipt);
    when(prepared.reservation().session()).thenReturn(first);
    when(prepared.origins()).thenReturn(List.of(origin));
    when(worker.format(any(Key.class))).thenReturn(format);
    when(worker.reserve(any(Reserve.class))).thenReturn(prepared);
    when(worker.origins(any(Key.class))).thenReturn(prepared);
    var grant = new Grant(new Slot(id("source"), id("p0")), first, 1, id("permit"), origin.initial());
    var signed = new State(1, null, null, List.of(grant), false);
    when(runs.execute(eq(actor), any())).thenAnswer(call ->
        new Decision(actor, call.getArgument(1), "START", signed, List.of()));
    when(auth.authorizeSampleResults(user, "plant")).thenReturn(new io.gewu.platform.control.domain.SampleResultPolicy.Reader(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE));
    return candidate;
  }

  /** 模拟派发丢响应。规划、观测和远端为夹具，命令权限、原派发、逐头核账与重提走正式实现。 */
  @Test void lostDispatchCanOnlyReadItsOriginalUntilFullyVerified() {
    var scope = new Scope(id("plant"), id("stage-planner-v1"), id("operation"));
    var host = host(scope);
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var partitions = mock(PartitionAuthority.class);
    var store = new SamplingChannel.Storage("plant", "operation", digest("plan").value(),
        "cluster", "topic", 0, 0, "journal", "journal-id", 15000, null, 2, 16777216, 3L);
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, partitions, () -> null,
        () -> null, null, () -> new SamplingChannel.Storage[]{store}, null, null, null);
    var candidate = prepare(scope, planner, worker);
    when(planner.forOperation(user, "plant", "operation")).thenReturn(candidate);
    sessions.start(user, scope, actor, request, input, Long.MAX_VALUE);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    var description = mock(SamplingPlan.Description.class);
    var graph = candidate.compiled().graph();
    try (var plan = mockStatic(SamplingPlan.class);
         var protection = mockStatic(SamplingProtection.class);
         var live = mockStatic(SamplingLive.class);
         var progress = mockStatic(SamplingProgress.class)) {
      plan.when(() -> SamplingPlan.compile(graph)).thenReturn(description);
      when(worker.advance(any(SamplingChannel.Start.class)))
          .thenThrow(new RunStartException("WORKER_PREPARATION_RESULT_UNKNOWN", 503));
      assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN", assertThrows(RunStartException.class,
          () -> commands.channel(user, scope, true, 1L)).code());
      var sent = org.mockito.ArgumentCaptor.forClass(SamplingChannel.Start.class);
      verify(worker).advance(sent.capture());
      var start = sent.getValue();
      var writer = start.writers().get(0);
      var head = new RuntimeCommit.Boundary(writer.origin().partition(), 1, 1, digest("head"));
      var proof = new PartitionAuthority.Attempt(writer.origin(), head, Map.of("input", 0L),
          Map.of("input", 1L), RuntimeCommit.Outcome.COMMITTED);
      when(partitions.latest(scope, first, writer.authority())).thenReturn(Optional.of(proof));
      when(partitions.original(scope, first, writer.authority(), head)).thenReturn(Optional.of(proof));
      var ok = result(start, head, 1, 1);
      when(worker.completed(start))
          .thenThrow(new RunStartException("CHANNEL_RESULT_UNKNOWN", 503))
          .thenThrow(new RunStartException("CHANNEL_RESULT_UNKNOWN", 503))
          .thenReturn(result(start, head, 1, 4), result(start, writer.origin(), 1, 1),
              result(start, head, 2, 1), ok);
      for (boolean execute : List.of(false, true)) {
        assertEquals("CHANNEL_RESULT_UNKNOWN", assertThrows(RunStartException.class,
            () -> commands.channel(user, scope, execute, 1L)).code());
        assertEquals("CHANNEL_SEGMENT_CONFLICT", assertThrows(Refused.class,
            () -> commands.channel(user, scope, true, 2L)).getMessage());
      }
      for (int i = 0; i < 3; i++)
        assertEquals("CHANNEL_RECEIPT_MISMATCH", assertThrows(Refused.class,
            () -> commands.channel(user, scope, false, 1L)).getMessage());
      progress.verifyNoInteractions();

      assertEquals(ok.summary(), commands.channel(user, scope, false, 1L));
      assertEquals(ok.summary(), commands.channel(user, scope, true, 1L));
      var ready = candidate.ready();
      progress.verify(() -> SamplingProgress.record(eq(runs), eq(partitions), isNull(), isNull(),
          eq(ready), eq(scope), eq(start), eq(ok), any()));
      verify(partitions).original(scope, first, writer.authority(), head);
      sessions.stop(scope);
      assertEquals("RUN_PREPARATION_REQUIRED", assertThrows(Refused.class,
          () -> commands.channel(user, scope, false, 1L)).getMessage());
      verify(worker, times(6)).completed(start);
      verify(worker, times(1)).advance(any(SamplingChannel.Start.class));
    }
  }

  private void checkValidityProof(SamplingChannel.Start firstStart) {
    var storage = new SamplingChannel.Storage("plant", "operation", digest("plan").value(),
        "cluster", "topic", 0, 0, "journal", "journal-id", 15000, null, 2, 16777216, 9L, true, "a".repeat(64));
    var start = new SamplingChannel.Start(firstStart.host(), firstStart.receipt(), storage, firstStart.writers(),
        List.of(), firstStart.until(), firstStart.segment());
    var origin = start.writers().get(0).origin();
    var profile = new SamplingValidity.Profile("kafka.cluster.topic", "snapshot", "relation", "group",
        origin.partition().stageId().value(), java.util.Set.of("a", "b"), 15000);
    var view = new SamplingChannel.Resident(start.digest(), 1, Phase.READY, 1L, 200L, 0L, 0,
        List.of(new SamplingChannel.Stage(origin, 0, null)), List.of(), null);
    var progress = new SamplingValidity.Progress(start.digest().value(), 1, "snapshot", profile.source(),
        0, 0, 0, digest("inlet").value(), profile.stage(), 0, origin.frameDigest().value(), 2, 0,
        null, 1, digest("clock").value(), 101, 110, 150, 0);
    var report = SamplingValidity.report(start, 100, progress, null);
    SamplingValidity.verify(start, profile, view, report);
    for (var invalid : List.of(SamplingValidity.report(start, 150, progress, null),
        SamplingValidity.report(start, 100, progress, new SamplingValidity.Expiry(1, 99, 100, "UNKNOWN")),
        new SamplingValidity.Report(new SamplingValidity.Clock("wrong", "operation", "a".repeat(64),
            100, 15000, report.validity().proofSha256()), progress, null))) {
      assertThrows(IllegalArgumentException.class, () -> SamplingValidity.verify(start, profile, view, invalid));
    }
  }

  @Test void lostResidentOperationsOnlyReadTheOriginalGeneration() {
    var scope = new Scope(id("plant"), id("stage-planner-v1"), id("operation"));
    var host = host(scope);
    var planner = mock(SamplingRuntimePlanner.class);
    var worker = mock(WorkerPreparationAuthority.class);
    var partitions = mock(PartitionAuthority.class);
    var storage = new SamplingChannel.Storage("plant", "operation", digest("plan").value(),
        "cluster", "topic", 0, 0, "journal", "journal-id", 15000, null, 2, 16777216, 9L, true);
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, partitions, () -> null,
        () -> null, null, () -> new SamplingChannel.Storage[]{storage}, null, null, null);
    var candidate = prepare(scope, planner, worker);
    when(planner.forOperation(user, "plant", "operation")).thenReturn(candidate);
    sessions.start(user, scope, actor, request, input, Long.MAX_VALUE);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    var sink = mock(SamplingPlan.Node.class);
    when(sink.role()).thenReturn(ExecutionPlan.Role.SINK);
    when(sink.stageId()).thenReturn("source");
    when(sink.writes()).thenReturn(List.of(new SamplingPlan.Access("A", "digest", "result.publish", "7")));
    var description = new SamplingPlan.Description(List.of(sink), List.of());
    var graph = candidate.compiled().graph();
    var actions = new ArrayList<Action>();
    var starts = new ArrayList<SamplingChannel.Start>();
    var state = new java.util.concurrent.atomic.AtomicReference<Phase>(Phase.READY);
    when(worker.resident(any(), any())).thenAnswer(call -> {
      SamplingChannel.Start start = call.getArgument(0);
      Action action = call.getArgument(1);
      actions.add(action);
      if (action != Action.READ) {
        starts.add(start);
        state.set(action == Action.QUIESCE ? Phase.STOPPED : Phase.READY);
        throw new RunStartException("WORKER_PREPARATION_RESULT_UNKNOWN", 503);
      }
      return receipt(start, state.get(), "7", 0, 4L);
    });

    try (var plan = mockStatic(SamplingPlan.class); var protection = mockStatic(SamplingProtection.class)) {
      plan.when(() -> SamplingPlan.compile(graph)).thenReturn(description);
      assertThrows(RunStartException.class, () -> commands.resident(user, scope, Action.READ, 1));
      assertThrows(Refused.class, () -> commands.resident(user, scope, Action.VALIDITY, 1));
      assertThrows(Refused.class, () -> commands.channel(user, scope, true, 1L));
      assertThrows(Refused.class, () -> commands.channel(user, scope, true, null));
      assertTrue(actions.isEmpty());
      for (var action : List.of(Action.START, Action.QUIESCE, Action.REOPEN)) {
        assertEquals(503, assertThrows(RunStartException.class,
            () -> commands.resident(user, scope, action, 1)).status());
        var row = (SamplingChannel.Resident) commands.resident(user, scope, Action.READ, 1);
        assertEquals(action == Action.REOPEN ? 2 : 1, row.generation());
        assertEquals(state.get(), row.phase());
        assertEquals(row, commands.resident(user, scope, action, 1));
      }
      assertEquals(List.of(Action.START, Action.QUIESCE, Action.REOPEN),
          actions.stream().filter(a -> a != Action.READ).toList());
      assertEquals(starts.get(0), starts.get(1));
      assertEquals(5, starts.get(2).segment().from());
      assertEquals(starts.get(0).writers(), starts.get(2).writers());
      assertThrows(Refused.class, () -> commands.resident(user, scope, Action.QUIESCE, 1));
      assertThrows(Refused.class, () -> commands.resident(user, scope, Action.START, 1));
      assertThrows(Refused.class, () -> commands.resident(user, scope, Action.REOPEN, 2));
      var firstStart = starts.get(0);
      checkValidityProof(firstStart);
      for (var bad : List.of(receipt(firstStart, Phase.STOPPED, "7", 0, 3L),
          receipt(firstStart, Phase.READY, "8", 0, 4L),
          receipt(firstStart, Phase.READY, "7", -1, 4L),
          receipt(firstStart, Phase.STOPPED, "7", 1, 4L))) {
        assertThrows(Refused.class, () -> ResidentChecks.verify(firstStart, description, bad));
      }
      var valid = receipt(firstStart, Phase.READY, "7", 0, 4L).view();
      for (var targets : List.of(List.<SamplingChannel.Destination>of(),
          List.of(valid.targets().get(0), valid.targets().get(0)))) {
        var bad = new SamplingChannel.Resident(valid.request(), 1, Phase.READY, 1L, 2L,
            5L, 1L, valid.stages(), targets, null);
        assertThrows(Refused.class, () -> ResidentChecks.verify(firstStart, description,
            new SamplingChannel.ResidentReceipt(bad, null)));
      }
      sessions.stop(scope);
      for (var action : Action.values())
        assertThrows(Refused.class, () -> commands.resident(user, scope, action, 2));
      assertEquals(3, starts.size());
      verify(worker, never()).advance(any(SamplingChannel.Start.class));
    }
  }

  private SamplingChannel.ResidentReceipt receipt(SamplingChannel.Start start, Phase phase, String revision,
                                                   int confirmed, Long last) {
    var head = start.writers().get(0).origin();
    var row = new SamplingChannel.Destination("A", revision, 0, 0, 0, 0, 0, confirmed, 0, false);
    var view = new SamplingChannel.Resident(start.digest(), start.segment().number(), phase, 1L, 2L,
        5L, 1L, List.of(new SamplingChannel.Stage(head, 0, null)), List.of(row), null);
    var ingress = new PartitionCommit.Partition(id("plant"), id("operation"), id("v1"), id("channel-ingress"), id("p0"));
    var seal = new SamplingChannel.Seal(new PartitionCommit.Boundary(ingress, 1, 1, digest("raw")), last,
        List.of(new SamplingChannel.Settlement("A", "7", head, 0, 0, 0)));
    return new SamplingChannel.ResidentReceipt(view, phase == Phase.STOPPED ? seal : null);
  }

  private SamplingChannel.Result result(SamplingChannel.Start start, RuntimeCommit.Boundary head,
                                        long next, long offset) {
    return new SamplingChannel.Result(start.digest(), offset, List.of(new SamplingChannel.Stage(head, next, null)),
        List.of(), null, List.of(), 0, 1, 2,
        List.of(new SamplingChannel.Lane("branch", 0, "device", offset, 1L, null, false, false)));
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
