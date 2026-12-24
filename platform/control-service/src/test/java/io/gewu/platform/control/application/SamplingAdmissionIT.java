package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.control.api.SamplingLifecycleController;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import io.gewu.platform.control.client.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.persistence.SamplingRuleMapper;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 由独立脚本创建空控制库和资产库。工作台、包服务和固定 Worker 应答由本测试注入。 */
class SamplingAdmissionIT {
  private static final String TOKEN = "Bearer " + "A".repeat(36);
  private static final String SPACE = "plant";
  private final Identity space = new Identity(SPACE);
  private final AssetManagement.Access access = new AssetManagement.Access(space, true, Long.MAX_VALUE);
  private final IdentityProof host = new IdentityProof("worker", "session", "sha256:" + "b".repeat(64));
  private final HttpRunPreparationAuthority auth = mock(HttpRunPreparationAuthority.class);
  private final WorkerPreparationAuthority worker = mock(WorkerPreparationAuthority.class);
  private final AtomicInteger slots = new AtomicInteger(1);
  private final AtomicBoolean revoked = new AtomicBoolean();
  private final AtomicBoolean partial = new AtomicBoolean();
  private final AtomicBoolean revokeOnReady = new AtomicBoolean();
  private final AtomicBoolean expireOnReady = new AtomicBoolean();
  private final AtomicBoolean expire = new AtomicBoolean();
  private String fingerprint;
  private SamplingLifecycle service;
  private SamplingRuleMapper db;

  private static Properties settings(String role) throws Exception {
    var properties = new Properties();
    try (var stream = Files.newInputStream(Path.of(System.getenv("SAMPLING_PROBE"), role + ".properties"))) {
      properties.load(stream);
    }
    return properties;
  }

  private static String sample(String name) throws Exception {
    return Files.readString(Path.of("src/test/resources/point-dependencies/scoped-" + name + ".json")).strip();
  }

  private SamplingResources seed(AssetCatalog catalog) throws Exception {
    var assets = catalog.management();
    var stream = new DataStreamJsonCodec().readStream(Files.readString(Path.of(
        "../contract-json/src/test/resources/source-catalog/v1/local/stream.json"))
        .replace("plant-a", SPACE).replace("kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ", "sensors")
        .replace("pump-pressure", "pumps"));
    var group = new Identity("G1");
    var grant = new AssetCatalog.Grant(new ReadScope(space, Set.of(group)), true, true);
    catalog.register(grant, stream, new Identity("device"), Map.of(
        "properties.inlet", new Identity("raw.inlet"), "properties.outlet", new Identity("raw.outlet")));
    assets.template(access, "pump", "0", "泵", List.of(new Spec("pump.inlet", "入口", "inlet", "FLOAT64", "MPa"),
        new Spec("pump.outlet", "出口", "outlet", "FLOAT64", "MPa")));
    assets.asset(access, "P101", "0", "泵", "pump", "1",
        List.of(new Inherited("pump.inlet", "P101.inlet"), new Inherited("pump.outlet", "P101.outlet")));
    var origin = new Origin(SPACE, "pumps", "1", "1", "sensors");
    assets.bind(access, "P101", "1", "P101.inlet", origin, "raw.inlet", "device", "properties.inlet");
    assets.bind(access, "P101", "2", "P101.outlet", origin, "raw.outlet", "device", "properties.outlet");
    assets.members(access, "G1", "0", List.of("P101"));
    var selection = new RoleSelection(Map.of(new Identity("inlet"), new Identity("pump.inlet"),
        new Identity("outlet"), new Identity("pump.outlet")), Map.of(),
        Map.of(new Identity("P101"), new MultiRoleSnapshot.Member(new Identity("pump"), Map.of())));
    var ref = catalog.management().freezeRoles(access, group, new Revision("1"), new Revision("1"), selection);

    return new SamplingResources(List.of(ref), Map.of("point", new SamplingResources.Selection(
        assets.directory(access).directoryRevision(), sample("target"), List.of(), List.of("P101"))));
  }

  private Intent intent(String id, Action action, String revision) {
    return new Intent(id, action, revision, "pressure", "7", fingerprint, null, null, null, null);
  }

  private SamplingLifecycle.Head head() {
    return ControlJson.read(db.state(SPACE, "pressure").getBytes(UTF_8), SamplingLifecycle.Head.class);
  }

  private Intent operation(String id, Action action) {
    var state = head().state();
    return new Intent(id, action, Long.toString(state.revision()), null, null, null, state.operation(),
        state.operation(), state.run().version(), Long.toString(state.epoch()));
  }

  private Receipt receipt(Command command, String phase) {
    return new Receipt(command.commandId(), host.workerId(), host.sessionId(), command.runId(), command.digest(), phase);
  }

  private void configure(SamplingResources resources) throws Exception {
    var payload = sample("pressure");
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(payload.getBytes(UTF_8)), payload);
    var plan = ExecutionPlanCodec.read(frozen);
    fingerprint = plan.planFingerprint().value();
    var capabilities = new HashSet<String>();
    plan.nodes().forEach(n -> capabilities.addAll(n.resolved().requiredCapabilities()));

    when(auth.authorize(TOKEN, SPACE)).thenAnswer(i -> new RunStart.Actor(
        "tenant", "org", SPACE, "operator", "service", expire.get() ? 1 : Long.MAX_VALUE));
    when(auth.authorizeAssets(TOKEN, SPACE)).thenReturn(access);
    when(auth.sampling(eq(TOKEN), any(), any(), anyBoolean()))
        .thenReturn(new HttpRunPreparationAuthority.SamplingExport(frozen, resources));
    when(auth.acquired(any(), any())).thenAnswer(i -> !revoked.get());
    when(worker.identity()).thenReturn(host);
    when(worker.pointHost()).thenAnswer(i -> new PointAdmission.Host(host, capabilities, slots.get()));
    when(worker.prepare(any())).thenAnswer(i -> receipt(i.getArgument(0), Receipt.OPERATORS_PREPARED));
    when(worker.query(any())).thenAnswer(i -> receipt(i.getArgument(0), Receipt.OPERATORS_PREPARED));
    when(worker.close(any())).thenAnswer(i -> receipt(i.getArgument(0), Receipt.CLOSED));
    when(worker.prepareUnits(any())).thenAnswer(i -> {
      Command command = i.getArgument(0);
      if (revokeOnReady.get()) revoked.set(true);
      if (expireOnReady.get()) expire.set(true);
      var layout = InitialUnitPreparation.Layout.from(command);
      assertTrue(layout.units().size() > 1);
      return new InitialUnitPreparation.Ready(command.commandId(), command.sessionId(), command.digest(),
          partial.get() ? host.sdkDigest() : layout.digest());
    });
  }

  @Test void publicationAndExclusiveGate() throws Exception {
    try (var control = ControlPersistence.dataSource(settings("control"));
         var asset = ControlPersistence.dataSource(settings("asset"))) {
      var catalog = new AssetCatalog(asset);
      var assets = catalog.management();
      var resources = seed(catalog);
      configure(resources);
      db = new SqlSessionTemplate(ControlPersistence.sessions(control)).getMapper(SamplingRuleMapper.class);
      var protection = new SamplingProtection(auth, catalog, assets, new PointDependencyGuard(assets),
          () -> SPACE + "/worker/" + host.sdkDigest());
      service = new SamplingLifecycle(db, new TransactionTemplate(new DataSourceTransactionManager(control)),
          protection, worker, SPACE);

      var command = new RunStart.Command("preview", "pressure", "pressure", "7", fingerprint);
      assertEquals("PUBLISHABLE", service.preview(TOKEN, SPACE, command, PointAdmission.Phase.PUBLISH).code());
      assertNull(db.state(SPACE, "pressure"));
      assets.members(access, "other", "0", List.of("P101"));
      assertEquals("STALE_DIRECTORY", service.submit(TOKEN, SPACE, intent("stale", Action.PUBLISH, "0"), 0).reason());
      var selected = resources.outputs().get("point");
      var updated = new SamplingResources(resources.snapshots(), Map.of("point", new SamplingResources.Selection(
          assets.directory(access).directoryRevision(), selected.targetJson(), selected.excluded(), selected.create())));
      var frozen = auth.sampling(TOKEN, null, command, false).frozen();
      when(auth.sampling(eq(TOKEN), any(), any(), anyBoolean())).thenReturn(
          new HttpRunPreparationAuthority.SamplingExport(frozen, updated));

      var publish = intent("publish", Action.PUBLISH, "0");
      var published = service.submit(TOKEN, SPACE, publish, 0);
      assertEquals("CONFIRMED", published.phase(), published.reason());
      assertEquals("IDLE", published.instance());
      assertNull(head().gate());
      var owner = SamplingProtection.evidence(head().state().published()).publication();
      assertEquals("BOUND", assets.production().query(access, owner));
      assertEquals(published, service.query(TOKEN, SPACE, "publish", null, "pressure"));
      assertThrows(RunStartException.class, () -> service.submit(TOKEN, SPACE, intent("publish", Action.START, "1"), 0));

      slots.set(0);
      assertEquals("WAITING_CAPACITY", service.preview(TOKEN, SPACE, command, PointAdmission.Phase.START).code());
      assertEquals("WAITING_CAPACITY", service.submit(TOKEN, SPACE, intent("manual", Action.START, "1"), 0).reason());
      assertEquals("RETRY_EXPIRED", service.submit(TOKEN, SPACE, intent("timeout", Action.START, "1"),
          System.currentTimeMillis() + 300).reason());
      verify(worker, never()).prepare(any());
      slots.set(1);
      partial.set(true);
      assertEquals("PARTITIONS_INCOMPLETE", service.submit(TOKEN, SPACE, intent("partial", Action.START, "1"), 0).reason());
      partial.set(false);
      revokeOnReady.set(true);
      assertEquals("RUN_PACKAGE_REFERENCE_INACTIVE",
          service.submit(TOKEN, SPACE, intent("revoked", Action.START, "1"), 0).reason());
      revokeOnReady.set(false);
      revoked.set(false);
      expireOnReady.set(true);
      assertEquals("SCOPE_DENIED", service.submit(TOKEN, SPACE, intent("expired", Action.START, "1"), 0).reason());
      expireOnReady.set(false);
      expire.set(false);
      assertNull(head().gate());

      var start = intent("start", Action.START, "1");
      slots.set(0);
      var delayed = CompletableFuture.runAsync(() -> slots.set(1),
          CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS));
      // 模拟 Worker 已安装整组许可后丢弃响应。查证只能重放同一个安装决定。
      var installed = new AtomicReference<SamplingActivation>();
      when(worker.activate(any())).thenAnswer(call -> {
        var activation = call.getArgument(0, SamplingActivation.class);
        assertEquals(1, activation.outputs().size());
        var output = activation.outputs().get(0);
        assertEquals("P101.dp", output.point().businessPointId().value());
        assertEquals(2, output.upstream().size());
        if (installed.compareAndSet(null, activation)) throw new RunStartException("ACTIVATION_UNKNOWN", 503);
        assertEquals(installed.get(), activation);
        return activation.ack();
      });
      var lost = assertThrows(RunStartException.class,
          () -> service.submit(TOKEN, SPACE, start, System.currentTimeMillis() + 20000));
      assertEquals("ACTIVATION_UNKNOWN", lost.code());
      assertNotNull(db.ticket(SPACE, "start").settlementBody());
      var started = service.query(TOKEN, SPACE, "start", null, "pressure");
      assertNull(db.ticket(SPACE, "start").settlementBody());
      doAnswer(i -> i.getArgument(0, SamplingActivation.class).ack()).when(worker).activate(any());
      delayed.join();
      assertEquals("RUNNING", started.instance(), started.reason());
      assertEquals(started, service.query(TOKEN, SPACE, "start", null, "pressure"));
      var mvc = MockMvcBuilders.standaloneSetup(new SamplingLifecycleController(service)).build();
      var response = mvc.perform(get("/api/control/spaces/plant/point-rules/pressure/commands/start")
          .header("Authorization", TOKEN)).andExpect(status().isOk()).andReturn().getResponse();
      assertTrue(response.getContentAsString().contains(started.effectiveOperation()));
      var view = service.observations(TOKEN, new PointRunObservations.Scope("tenant", "org", SPACE, "service"));
      assertEquals("WAITING", view.get(0).get("calculation"));
      assertEquals(started.effectiveOperation(), view.get(0).get("operationId"));
      assertEquals("CONTROL_REVISION_CONFLICT", service.submit(TOKEN, SPACE, intent("late", Action.START, "1"), 0).reason());
      var gate = head().gate();
      assertTrue(gate.permits().size() > 1);
      var first = gate.permits().get(0);
      var commits = new AtomicInteger();
      service.withPermit(TOKEN, host, first, commits::incrementAndGet);
      revoked.set(true);
      assertThrows(RunStartException.class, () -> service.withPermit(TOKEN, host, first, commits::incrementAndGet));
      revoked.set(false);
      assertEquals("ACTIVATION_NOT_GRANTED", service.submit(TOKEN, SPACE, operation("activate", Action.ACTIVATE), 0).reason());
      assertEquals("PAUSED", service.submit(TOKEN, SPACE, operation("pause", Action.PAUSE), 0).instance());
      assertNull(head().gate());
      assertEquals("RUNNING", service.submit(TOKEN, SPACE, operation("resume", Action.RESUME), 0).instance());
      assertEquals(2, head().gate().permits().get(0).ownerEpoch());
      assertThrows(RunStartException.class, () -> service.withPermit(TOKEN, host, first, commits::incrementAndGet));
      assertEquals(1, commits.get());
      assertEquals("STOPPED", service.submit(TOKEN, SPACE, operation("stop", Action.STOP), 0).instance());
      assertNull(head().gate());
      assertEquals("BOUND", assets.production().query(access, owner));
      assertEquals(started, service.query(TOKEN, SPACE, "start", null, "pressure"));

      // 让两个不同请求都拿到完整准备凭据，再竞争同一修订。失败方的关闭不得触及胜者。
      var barrier = new CyclicBarrier(2);
      doAnswer(call -> {
        Command wire = call.getArgument(0);
        var layout = InitialUnitPreparation.Layout.from(wire);
        barrier.await(30, TimeUnit.SECONDS);
        return new InitialUnitPreparation.Ready(wire.commandId(), wire.sessionId(), wire.digest(), layout.digest());
      }).when(worker).prepareUnits(any());
      var pool = Executors.newFixedThreadPool(2);
      try {
        var left = pool.submit(() -> service.submit(TOKEN, SPACE, intent("left", Action.START, "5"), 0));
        var right = pool.submit(() -> service.submit(TOKEN, SPACE, intent("right", Action.START, "5"), 0));
        var results = List.of(left.get(60, TimeUnit.SECONDS), right.get(60, TimeUnit.SECONDS));
        assertEquals(1, results.stream().filter(r -> "CONFIRMED".equals(r.phase())).count());
        assertEquals(1, results.stream().filter(r -> "CONTROL_REVISION_CONFLICT".equals(r.reason())).count());
        var winner = results.stream().filter(r -> "CONFIRMED".equals(r.phase())).findFirst().orElseThrow();
        assertEquals(winner.effectiveOperation(), head().state().operation());
        assertNotEquals(started.effectiveOperation(), winner.effectiveOperation());
        assertThrows(RunStartException.class, () -> service.withPermit(TOKEN, host, first, commits::incrementAndGet));
        assertEquals("STOPPED", service.submit(TOKEN, SPACE, operation("finish", Action.STOP), 0).instance());
      } finally {
        pool.shutdownNow();
      }
    }
  }
}
