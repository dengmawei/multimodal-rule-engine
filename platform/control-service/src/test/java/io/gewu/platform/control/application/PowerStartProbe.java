package io.gewu.platform.control.application;

import io.gewu.platform.asset.*;
import io.gewu.platform.control.api.ManagedRunController;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.StateDescriptor;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.*;
import static io.gewu.platform.control.application.ManagedRunSample.id;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 显式复跑 PowerPublishedProbe 后读取原预留。替代外部授权、父运行存储和远端传输，不构造恢复证明。 */
class PowerStartProbe {
  private static final String USER = "Bearer " + UUID.randomUUID();
  private final io.gewu.platform.contracts.Identity actor = id("tester");
  private final RunTransferMapper mapper = mock(RunTransferMapper.class);
  private final AtomicReference<String> state = new AtomicReference<>(ControlJson.write(State.empty()));
  private final Scope scope = new Scope(id("plant"), PowerPlan.RULE, id("op-run"));
  private final RunStart.Actor owner = new RunStart.Actor("tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE);

  private ManagedRunLifecycle lifecycle(ManagedRunHost host) {
    var tx = mock(TransactionTemplate.class);
    when(tx.execute(any())).thenAnswer(call ->
        call.getArgument(0, TransactionCallback.class).doInTransaction(null));
    var decisions = new HashMap<String, String>();
    when(mapper.lock(scope)).thenAnswer(call -> state.get());
    when(mapper.replace(eq(scope), anyString())).thenAnswer(call -> {
      state.set(call.getArgument(1));
      return 1;
    });
    when(mapper.decision(eq(scope), anyString())).thenAnswer(call -> decisions.get(call.getArgument(1)));
    doAnswer(call -> {
      assertNull(decisions.put(call.getArgument(1), call.getArgument(3)));
      return null;
    }).when(mapper).record(eq(scope), anyString(), nullable(String.class), anyString());
    return new ManagedRunLifecycle(mapper, tx, host);
  }

  private SamplingRuntimePlanner planner(PowerChannel.Reserve request, InitialUnitPreparation.Ready units,
                                         HttpRunPreparationAuthority authority) {
    var command = request.command();
    var graph = command.graphId();
    var catalog = mock(AssetCatalog.class);
    var access = new AssetManagement.Access(scope.space(), false, Long.MAX_VALUE);
    var protection = new SamplingProtection(authority, catalog, mock(AssetManagement.class), null, () -> "");
    var frozen = ExecutionPlanCodec.freeze(command.plan());
    var export = new HttpRunPreparationAuthority.SamplingExport(frozen,
        new SamplingResources(List.of(request.ref()), Map.of()), new SamplingAdmission(request.proofs()));
    var publish = new RunStart.Command("publish", graph, graph, command.graphRevision(),
        command.plan().planFingerprint().value());
    when(authority.sampling(USER, owner, publish, false)).thenReturn(export);
    var parent = PointRule.Scope.of(owner);
    var before = new PointRule.State(parent, graph, 0, null, null, PointRule.Status.IDLE, null, 0, null, null);
    assertThrows(SecurityException.class, () -> protection.candidate(USER, owner, publish, before,
        new AssetManagement.Access(id("other"), false, Long.MAX_VALUE)));
    var published = protection.candidate(USER, owner, publish, before, access);
    // 测试存储定位已由 Worker 装配的原运行。引用顺序、图修订和两包代次仍由生产代码重建核对。
    var run = new PointRule.Material(command.runId(), actor.value(), published.graph(), published.revision(),
        published.fingerprint(), published.digest(), published.payload(), published.snapshotBody(), published.version());
    assertEquals(request.version().value(), run.version());
    assertEquals(2, run.references().size());
    when(authority.admission(USER, owner, run.command())).thenReturn(export);
    var ref = request.ref();
    when(catalog.heldAny(access.scope(ref), ref, new AssetCatalog.Holder(ref.spaceId(), id(run.owner()))))
        .thenReturn(request.assets());
    when(authority.acquired(any(), any())).thenReturn(false);
    assertEquals("RUN_PACKAGE_REFERENCE_INACTIVE", assertThrows(RunStartException.class,
        () -> protection.admission(USER, owner, access, run)).code());
    when(authority.acquired(any(), any())).thenReturn(true);
    var inputs = protection.admission(USER, owner, access, run);
    assertEquals(request.assets(), inputs.snapshot());

    var running = new PointRule.State(parent, graph, 2, published, run, PointRule.Status.RUNNING, null,
        1, command.workerId(), command.sessionId());
    var gate = SamplingGate.issue(running, command, request.host(), units, Long.MAX_VALUE);
    var head = new SamplingLifecycle.Head(running, gate);
    var worker = new PointAdmission.Host(request.host(), request.target().capabilities(), 1);
    var ready = new SamplingLifecycle.Ready(head, command, worker, inputs, Long.MAX_VALUE);
    var lifecycle = mock(SamplingLifecycle.class);
    when(lifecycle.graph(USER, "plant", command.runScope())).thenReturn(graph);
    when(lifecycle.ready(USER, "plant", graph)).thenReturn(ready);
    when(lifecycle.current(ready)).thenReturn(true);
    var format = new SamplingRuntimePlanner.FormatSpec(StateDescriptor.Kind.VALUE, "public-value-json", "1");
    return new SamplingRuntimePlanner(lifecycle, () -> new SamplingRuntimePlanner.Profile(
        request.capacity(), Set.of(format), Set.of("default"), true));
  }

  @Test void originalCommandAndRevocation() throws Exception {
    var dir = Path.of("../worker-service/target");
    var request = WorkerPreparationCodec.read(Files.readAllBytes(dir.resolve("power-reserve.json")),
        PowerChannel.Reserve.class);
    var proof = WorkerPreparationCodec.read(Files.readAllBytes(dir.resolve("power-prepared.json")),
        EventChannel.Prepared.class);
    var auth = mock(HttpRunPreparationAuthority.class);
    var units = WorkerPreparationCodec.read(Files.readAllBytes(dir.resolve("power-units.json")),
        InitialUnitPreparation.Ready.class);
    var planner = planner(request, units, auth);
    var grant = new ManagedRunHost.Policy("tenant", "org", "plant", "service", actor.value(),
        scope.rules().value(), scope.run().value(), Long.MAX_VALUE, Set.of(Operation.START, Operation.REVOKE));
    var clock = Clock.systemUTC();
    var host = new ManagedRunHost(() -> new ManagedRunHost.Policy[]{grant}, clock);
    var runs = lifecycle(host);
    var worker = mock(WorkerPreparationAuthority.class);
    var key = new EventChannel.Key(request.host(), request.command());
    when(worker.format(key)).thenReturn(request.format());
    when(worker.reserve(request)).thenReturn(proof);
    when(worker.origins(key)).thenReturn(null, proof);
    when(worker.query(request.command())).thenReturn(proof.receipt());
    var sessions = new SamplingRuntimeSessions(planner, worker, host, runs, null, null, null, null, null, null, null, null);
    var commands = new ManagedRunCommands(auth, host, runs, mapper, clock, sessions);
    var input = new ManagedRunCommands.Confirmation("0", Operation.START, request.version().value(),
        request.fingerprint().value(), true);
    var number = id("start-power");
    when(auth.authorizeObservation(USER, "plant")).thenReturn(new SampleObservation.Viewer(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE));
    when(auth.authorize(USER, "plant")).thenThrow(new SecurityException()).thenReturn(owner);
    assertThrows(SecurityException.class, () -> commands.execute(USER, scope, number, input));
    var wrong = new ManagedRunCommands.Confirmation("0", Operation.START, "V999", input.fingerprint(), true);
    assertEquals("PUBLISHED_PLAN_MISMATCH", assertThrows(Refused.class,
        () -> commands.execute(USER, scope, number, wrong)).getMessage());
    verifyNoInteractions(worker);
    assertEquals("PARTITION_RESTORE_MISMATCH", assertThrows(Refused.class,
        () -> commands.execute(USER, scope, number, input)).getMessage());
    assertEquals("COMMAND_NOT_OBSERVED", assertThrows(RunStartException.class,
        () -> commands.lookup(USER, scope, number)).code());

    var api = new ManagedRunController(commands);
    var post = new MockHttpServletRequest();
    post.setContent(ControlJson.write(input).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var rule = scope.rules().value();
    var run = scope.run().value();
    assertEquals(401, assertThrows(RunStartException.class,
        () -> api.confirm("plant", rule, run, number.value(), post)).status());
    post.addHeader("Authorization", USER);
    var response = api.confirm("plant", rule, run, number.value(), post);
    assertEquals(200, response.getStatusCode().value());
    var receipt = assertInstanceOf(ManagedRunCommands.Receipt.class, response.getBody());
    assertEquals("START", receipt.result());
    assertEquals(request.version().value(), receipt.atDecision().activeVersion());
    assertEquals(2, receipt.atDecision().origins().size());
    var get = new MockHttpServletRequest();
    get.addHeader("Authorization", USER);
    assertEquals(receipt, api.lookup("plant", rule, run, number.value(), get).getBody());
    assertEquals(receipt, commands.execute(USER, scope, number, input));
    assertEquals("COMMAND_CONFLICT", assertThrows(Refused.class,
        () -> commands.execute(USER, scope, number, wrong)).getMessage());
    verify(worker, times(2)).reserve(request);
    when(auth.authorizeSampleResults(USER, "plant")).thenReturn(new SampleResultPolicy.Reader(
        "tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE));
    for (boolean execute : List.of(false, true))
      assertEquals("POWER_CHANNEL_UNAVAILABLE", assertThrows(RunStartException.class,
          () -> commands.channel(USER, scope, execute)).code());
    var failed = api.failure(assertThrows(RunStartException.class,
        () -> api.activateChannel("plant", rule, run, get)));
    assertEquals("COMMAND_NOT_OBSERVED", assertThrows(RunStartException.class,
        () -> api.originalPower("plant", rule, run, "other", get)).code());
    assertEquals("POWER_CHANNEL_UNAVAILABLE", assertThrows(RunStartException.class,
        () -> api.originalPower("plant", rule, run, number.value(), get)).code());
    verify(worker, never()).advance(any(PowerChannel.Start.class));
    verify(worker, never()).original(any(PowerChannel.Start.class));
    assertEquals(409, failed.getStatusCode().value());
    assertEquals(Map.of("code", "POWER_CHANNEL_UNAVAILABLE"), failed.getBody());

    var revoke = new ManagedRunCommands.Confirmation("1", Operation.REVOKE, null, null, true);
    assertTrue(commands.execute(USER, scope, id("revoke"), revoke).atDecision().interrupted());
    assertEquals(receipt, commands.lookup(USER, scope, number));
    assertEquals("RUN_PREPARATION_REQUIRED", assertThrows(Refused.class,
        () -> commands.channel(USER, scope, true)).getMessage());
    sessions.reclaim();
    verify(worker).release(key);
    when(auth.authorizeObservation(USER, "plant")).thenThrow(new SecurityException());
    assertThrows(SecurityException.class, () -> commands.lookup(USER, scope, number));
  }
}
