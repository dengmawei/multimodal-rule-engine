package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.lifecycle.application.PackageRemovalCoordinator;
import io.gewu.platform.packages.preview.domain.PreviewGrantStore;
import io.gewu.platform.packages.preview.domain.PreviewRead;
import io.gewu.platform.packages.preview.persistence.*;
import io.gewu.platform.packages.planning.PlanningReadStore.Owner;
import io.gewu.platform.packages.planning.persistence.*;
import io.gewu.platform.packages.references.domain.*;
import io.gewu.platform.packages.references.persistence.*;
import io.gewu.platform.packages.validation.T05PackageFixture;
import io.gewu.platform.packages.validation.ValidationProfile;
import io.gewu.platform.verifier.ProcessSupervisor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** 真实包安装和引用边界测试。测试服务扮演图持有方，不冒充已完成工作台跨服务保存。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS) @Timeout(120)
class GraphReferenceExternalIT {
  @TempDir Path temp;
  final Scope scope = new Scope("graph-reference-test", "org-" + id());
  final AuditActor actor = new AuditActor("graph-author", "graph-workbench");
  ExternalEnvironment env; InstallationMapper installations; InstallationStore catalog;
  GraphReferenceMapper mapper; MyBatisGraphReferenceStore store;
  RunReferenceMapper runMapper;
  PlanningReadMapper reads;
  MyBatisCatalogLifecycleStore lifecycle; MyBatisPackageRemovalStore removals; MyBatisPreviewGrantStore previews;
  final List<Map<String,String>> facts = new ArrayList<>();
  static String id() { return UUID.randomUUID().toString(); }
  @BeforeAll void setup() throws Exception {
    env = new ExternalEnvironment(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try (var connection = env.ds.getConnection()) {
      var runner = new ScriptRunner(connection); runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      for (String migration : List.of("V015__package_graph_references.sql", "V016__graph_reference_operator_type_length.sql", "V021__operator_version_decisions.sql",
          "V017__package_planning_read.sql", "V018__package_run_references.sql", "V019__package_recovery_references.sql",
          "V020__package_run_recovery_origin.sql"))
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/db/migration/" + migration), StandardCharsets.UTF_8)) { runner.runScript(reader); }
    }
    var sessions = new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    installations = sessions.getMapper(InstallationMapper.class);
    catalog = new MyBatisInstallationStore(installations, env.mapper, env.tx);
    mapper = sessions.getMapper(GraphReferenceMapper.class);
    runMapper = sessions.getMapper(RunReferenceMapper.class);
    reads = sessions.getMapper(PlanningReadMapper.class);
    store = new MyBatisGraphReferenceStore(mapper, installations, env.mapper, env.tx, Clock.systemUTC());
    lifecycle = new MyBatisCatalogLifecycleStore(sessions.getMapper(CatalogLifecycleMapper.class), installations, env.mapper, env.tx);
    removals = new MyBatisPackageRemovalStore(sessions.getMapper(PackageRemovalMapper.class), installations, env.mapper, env.tx);
    previews = new MyBatisPreviewGrantStore(sessions.getMapper(PreviewGrantMapper.class), installations, env.mapper, env.tx);
  }
  @AfterAll void close() throws Exception {
    if (env == null) return;
    try { Files.writeString(Path.of("target/graph-reference-facts.json"), tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(facts)); }
    finally { env.close(); }
  }
  Installation installed() throws Exception { return T08InstalledFixture.install(env, catalog, scope, actor, temp); }
  GraphReferenceStore.Acquire request(Installation row) {
    return new GraphReferenceStore.Acquire(id(), id(), id(), row.digest(),
        new ManifestJsonCodec().read(row.manifestJson()).operatorType(), row.catalogGeneration());
  }
  GraphPackageReference acquire(GraphReferenceStore.Acquire request) {
    var row = store.acquire(scope, actor, request, System.currentTimeMillis() + 60000);
    facts.add(Map.of("referenceId", row.referenceId(), "graphId", row.graphId(), "sourceOperationId", row.sourceOperationId(),
        "validationAttemptId", row.validationAttemptId(), "catalogGeneration", Long.toString(row.catalogGeneration())));
    return row;
  }
  void remove(Installation row) throws Exception {
    var current = catalog.get(scope, row.operationId());
    var removal = removals.accept(scope, actor, id(), new PackageDigest(row.digest()), current.catalogGeneration(), "本轮图引用验证清理");
    assertEquals("REMOVED", new PackageRemovalCoordinator(removals, previews, env.objects).advance(scope, removal.operationId()).status());
  }
  static void error(String code, org.junit.jupiter.api.function.Executable action) {
    assertEquals(code, assertThrows(AdmissionException.class, action).code());
  }
  @Test void referencePinsRealAttemptAndRetriesDoNotCreateAnotherMaterialUse() throws Exception {
    var installed = installed(); var request = request(installed); var row = acquire(request);
    assertEquals(installed.attemptId(), row.validationAttemptId());
    assertEquals(PackageReference.Purpose.GRAPH, row.publicReference().purpose());
    assertNull(row.publicReference().authorizationExpiresAt());
    assertEquals(row, acquire(request));
    var use = env.store.materialUse(scope, installed.sourceOperationId(), row.materialUseId());
    assertEquals("GRAPH", use.purpose()); assertEquals(row.graphId(), use.holderId()); assertFalse(use.released());
    assertEquals(2, env.mapper.uses(scope, installed.sourceOperationId()));
    assertEquals(row, new MyBatisGraphReferenceStore(mapper, installations, env.mapper, env.tx, Clock.systemUTC()).byRequest(scope, actor, request.requestId()));
    error("GRAPH_REFERENCE_REQUEST_CONFLICT", () -> acquire(new GraphReferenceStore.Acquire(id(), request.requestId(), request.graphId(), request.digest(), request.operatorType(), request.expectedGeneration())));
    assertEquals("RELEASED", store.close(scope, actor.serviceActor(), row.referenceId()).state());
    assertEquals("RELEASED", acquire(request).state(), "replay is an old fact, not reacquisition");
    assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId())); remove(installed);
  }
  @Test void disabledPackageRetainsOldReferenceAndRemovalWaitsUntilActualRelease() throws Exception {
    var installed = installed(); var request = request(installed); var row = acquire(request);
    lifecycle.disable(scope, actor, id(), new PackageDigest(installed.digest()), installed.catalogGeneration(), "图引用仍持有时禁用");
    assertEquals(row, acquire(request));
    error("CATALOG_NOT_AVAILABLE", () -> acquire(request(installed)));
    var disabled = catalog.get(scope, installed.operationId());
    var removal = removals.accept(scope, actor, id(), new PackageDigest(installed.digest()), disabled.catalogGeneration(), "等待图责任释放");
    var coordinator = new PackageRemovalCoordinator(removals, previews, env.objects);
    assertEquals("DRAINING", coordinator.advance(scope, removal.operationId()).status());
    var material = env.store.get(scope, installed.sourceOperationId());
    try (var stream = env.objects.open(material.objectKey(), material.versionId())) { assertTrue(stream.stream().read() >= 0); }
    assertEquals("ACTIVE", store.get(scope, actor.serviceActor(), row.referenceId()).state());
    store.close(scope, actor.serviceActor(), row.referenceId());
    assertEquals("REMOVED", coordinator.advance(scope, removal.operationId()).status());
    assertEquals("RELEASED", store.byRequest(scope, actor, request.requestId()).state());
    assertNotNull(catalog.attempt(scope, installed.operationId(), installed.attemptId()));
  }

  @Test void overlappingPurposesFenceRemovalAndRecoveryTransferRacesTheLastRelease() throws Exception {
    var installed=installed();
    var digest=new PackageDigest(installed.digest());
    var originalReport=catalog.attempt(scope,installed.operationId(),installed.attemptId());
    var originalIndex=catalog.attemptInventory(scope,installed.operationId(),installed.attemptId());
    var graph=acquire(request(installed));
    var controlOwner=new AuditActor("run-owner","acceptance-control");
    var previewOwner=new AuditActor("page-reader","acceptance-preview");
    var removalOwner=new AuditActor("catalog-admin","acceptance-management");
    var runs=new MyBatisRunReferenceStore(runMapper,installations,env.mapper,env.tx,Clock.systemUTC());
    var run=runs.acquire(scope,controlOwner,runRequest(installed),Long.MAX_VALUE);
    var recovery=runs.protectRecovery(scope,controlOwner.serviceActor(),run.referenceId(),
        new RunReferenceStore.ProtectRecovery(id(),id(),run.runId(),run.runSpecFingerprint()));
    var token=PackageDigest.ofBytes(id().getBytes(StandardCharsets.UTF_8)).value();
    var preview=previews.open(scope,previewOwner,new PreviewGrantStore.Open(id(),id(),id(),id(),installed.digest(),
        installed.catalogGeneration()),token,false,System.currentTimeMillis()+60_000,System.currentTimeMillis());
    var process=ProcessHandle.current();
    var owner=new PreviewRead.Owner(PackageDigest.ofBytes(id().getBytes(StandardCharsets.UTF_8)).value(),process.pid(),
        process.info().startInstant().orElseThrow().toString());
    var read=previews.beginRead(scope,preview.grantId(),id(),token,owner,System.currentTimeMillis());
    assertEquals(Set.of("CATALOG","GRAPH","RUN","RECOVERY","PAGE_PREVIEW","RESOURCE_READ"),activePurposes(installed));

    var material=env.store.get(scope,installed.sourceOperationId());
    var coordinator=new PackageRemovalCoordinator(removals,previews,env.objects);
    String removalRequest=id();
    io.gewu.platform.packages.lifecycle.domain.PackageRemoval removal;
    try (var originalBytes=env.objects.open(material.objectKey(),material.versionId())) {
      lifecycle.disable(scope,removalOwner,id(),digest,installed.catalogGeneration(),"停止新增用途");
      var disabled=catalog.get(scope,installed.operationId());
      removal=removals.accept(scope,removalOwner,removalRequest,digest,disabled.catalogGeneration(),"等待读取和持久用途");
      assertEquals("PREVIEW_RELEASE_PENDING",coordinator.advance(scope,removal.operationId()).lastError());
      error("CATALOG_NOT_AVAILABLE",() -> store.acquire(scope,actor,request(disabled),Long.MAX_VALUE));
      error("CATALOG_NOT_AVAILABLE",() -> runs.acquire(scope,controlOwner,runRequest(disabled),Long.MAX_VALUE));
      error("GRAPH_REFERENCE_HOLDER_MISMATCH",() -> store.get(scope,removalOwner.serviceActor(),graph.referenceId()));
      error("RUN_REFERENCE_HOLDER_MISMATCH",() -> runs.get(scope,removalOwner.serviceActor(),run.referenceId()));
      assertTrue(originalBytes.stream().read()>=0);
      assertEquals("READING",previews.read(scope,preview.grantId(),read.readId()).state());
    }

    // 先结算实际打开的读取，然后独立释放图和运行。恢复责任仍保留原包和原验证代次。
    previews.endRead(scope,preview.grantId(),read.readId(),owner);
    assertEquals("MATERIAL_REFERENCES_PENDING",coordinator.advance(scope,removal.operationId()).lastError());
    assertEquals(Set.of("CATALOG","GRAPH","RUN","RECOVERY"),activePurposes(installed));
    assertEquals("RELEASED",store.close(scope,actor.serviceActor(),graph.referenceId()).state());
    assertEquals("MATERIAL_REFERENCES_PENDING",coordinator.advance(scope,removal.operationId()).lastError());
    assertEquals("RELEASED",runs.close(scope,controlOwner.serviceActor(),run.referenceId()).state());
    assertEquals(Set.of("CATALOG","RECOVERY"),activePurposes(installed));
    assertEquals("MATERIAL_REFERENCES_PENDING",coordinator.advance(scope,removal.operationId()).lastError());

    var newRun=new RunReferenceStore.AcquireRecovered(id(),id(),id(),recovery.checkpointId(),run.runSpecFingerprint());
    var pool=Executors.newFixedThreadPool(3);
    var start=new CountDownLatch(1);
    String concurrentOutcome;
    try {
      var transfer=pool.submit(() -> {
        start.await();
        try { return runs.acquireRecovered(scope,controlOwner,recovery.referenceId(),newRun,Long.MAX_VALUE); }
        catch (AdmissionException rejected) {
          assertEquals("RECOVERY_REFERENCE_INACTIVE",rejected.code());
          return null;
        }
      });
      var discard=pool.submit(() -> {
        start.await();
        return runs.releaseRecovery(scope,controlOwner.serviceActor(),recovery.referenceId());
      });
      var cleanup=pool.submit(() -> {
        start.await();
        return coordinator.advance(scope,removal.operationId());
      });
      start.countDown();
      var transferred=transfer.get(30,TimeUnit.SECONDS);
      assertEquals("RELEASED",discard.get(30,TimeUnit.SECONDS).state());
      var observed=cleanup.get(30,TimeUnit.SECONDS);
      if (transferred!=null) {
        // 续跑先取得新用途时，恢复引用释放仍不能跨过新 RUN 的保护。
        concurrentOutcome="TRANSFERRED";
        assertEquals("DRAINING",observed.status());
        assertEquals(recovery.validationAttemptId(),transferred.validationAttemptId());
        assertEquals(Set.of("CATALOG","RUN"),activePurposes(installed));
        assertEquals("MATERIAL_REFERENCES_PENDING",coordinator.advance(scope,removal.operationId()).lastError());
        assertEquals("RELEASED",runs.close(scope,controlOwner.serviceActor(),transferred.referenceId()).state());
      } else {
        concurrentOutcome="RELEASED_BEFORE_TRANSFER";
        assertNull(runs.byRequest(scope,controlOwner,newRun.requestId()));
        assertTrue(Set.of("DRAINING","REMOVED").contains(observed.status()));
      }
    } finally { pool.shutdownNow(); }

    var removed=coordinator.advance(scope,removal.operationId());
    assertEquals("REMOVED",removed.status());
    assertEquals(removed,removals.byRequest(scope,removalOwner,removalRequest));
    assertTrue(activePurposes(installed).isEmpty());
    assertThrows(ObjectStore.Missing.class,() -> env.objects.open(material.objectKey(),material.versionId()));
    assertEquals(originalReport,catalog.attempt(scope,installed.operationId(),installed.attemptId()));
    assertEquals(originalIndex,catalog.attemptInventory(scope,installed.operationId(),installed.attemptId()));
    int distinctHolders=Set.of(graph.serviceActor(),run.serviceActor(),preview.serviceActor(),removed.serviceActor()).size();
    assertEquals(4,distinctHolders);
    facts.add(Map.of("scenario","overlapping-package-purposes","removalOperationId",removal.operationId(),
        "raceOutcome",concurrentOutcome,"status",removed.status(),"validationAttemptId",installed.attemptId(),
        "distinctPurposeHolders",Integer.toString(distinctHolders)));
  }

  private Set<String> activePurposes(Installation installed) {
    var purposes=new TreeSet<String>();
    env.store.activeUses(scope,installed.sourceOperationId()).forEach(use -> purposes.add(use.purpose()));
    return purposes;
  }
  @Test void closeBeforeAcquireFencesLateRequestWithoutFabricatingAnAcquiredReference() throws Exception {
    var installed = installed(); var request = request(installed);
    assertEquals("CLOSED_BEFORE_ACQUIRE", store.close(scope, actor.serviceActor(), request.referenceId()).state());
    error("GRAPH_REFERENCE_CLOSED", () -> acquire(request));
    assertNull(store.byRequest(scope, actor, request.requestId()));
    assertEquals("CLOSED_BEFORE_ACQUIRE", store.close(scope, actor.serviceActor(), request.referenceId()).state());
    assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId())); remove(installed);
  }
  @Test void realRevalidationKeepsOldReferenceEvidenceAndBindsNewReferenceToNewAttempt() throws Exception {
    var first = installed(); var oldRequest = request(first); var old = acquire(oldRequest);
    var oldReport = catalog.attempt(scope, first.operationId(), first.attemptId());
    lifecycle.disable(scope, actor, id(), new PackageDigest(first.digest()), first.catalogGeneration(), "图引用保护下重验");
    var disabled = catalog.get(scope, first.operationId());
    Installation enabled = null;
    try (var coordinator = new InstallationCoordinator(catalog, env.store, env.objects,
        new HostWorkspace(Files.createDirectory(temp.resolve(id())), "revalidation-host", "revalidation-workspace"),
        ValidationProfile.defaults(), (scope.spaceId() + " " + first.digest()).getBytes(StandardCharsets.UTF_8),
        new ProcessSupervisor(), "verification-service", Duration.ofSeconds(10), 2)) {
      catalog.revalidate(scope, actor, id(), disabled.operationId(), disabled.attemptId(), disabled.catalogGeneration(),
          coordinator.binding(), "保留旧图证据并执行当前验证");
      long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
      while (System.nanoTime() < deadline) {
        var progress = coordinator.advance(scope, first.operationId());
        if (progress.resourcesReleased()) { enabled = progress.row(); break; }
        Thread.sleep(25);
      }
    }
    assertNotNull(enabled, "real validation and cleanup must settle");
    assertEquals(InstallContracts.PackageState.AVAILABLE, enabled.state());
    assertNotEquals(first.attemptId(), enabled.attemptId());
    assertEquals(old, store.get(scope, actor.serviceActor(), old.referenceId()));
    assertEquals(old, acquire(oldRequest), "old request must not be rebound to current attempt");
    assertEquals(oldReport, catalog.attempt(scope, first.operationId(), first.attemptId()));
    var current = acquire(request(enabled));
    assertEquals(enabled.attemptId(), current.validationAttemptId());
    assertEquals(enabled.catalogGeneration(), current.catalogGeneration());
    assertNotEquals(old.catalogGeneration(), current.catalogGeneration());
    assertEquals(3, env.mapper.uses(scope, first.sourceOperationId()), "catalog and both actual GRAPH uses remain");
    store.close(scope, actor.serviceActor(), old.referenceId());
    assertEquals("ACTIVE", store.get(scope, actor.serviceActor(), current.referenceId()).state());
    store.close(scope, actor.serviceActor(), current.referenceId()); remove(enabled);
  }
  @Test void scopeAndHolderAreAuthoritativeAndCannotBeRebound() throws Exception {
    var installed = installed(); var request = request(installed); var row = acquire(request);
    error("GRAPH_REFERENCE_HOLDER_MISMATCH", () -> store.close(scope, "other-service", row.referenceId()));
    error("GRAPH_REFERENCE_HOLDER_MISMATCH", () -> store.get(scope, "other-service", row.referenceId()));
    error("GRAPH_REFERENCE_HOLDER_MISMATCH", () -> store.byRequest(scope, new AuditActor(actor.actorId(), "other-service"), request.requestId()));
    error("GRAPH_REFERENCE_NOT_FOUND", () -> store.get(new Scope(scope.tenantId(), "foreign-org"), actor.serviceActor(), row.referenceId()));
    error("GRAPH_REFERENCE_REQUEST_CONFLICT", () -> acquire(new GraphReferenceStore.Acquire(request.referenceId(), id(), request.graphId(), request.digest(), request.operatorType(), request.expectedGeneration())));
    assertEquals("ACTIVE", store.get(scope, actor.serviceActor(), row.referenceId()).state());
    store.close(scope, actor.serviceActor(), row.referenceId()); remove(installed);
  }
  @Test void staleGenerationWrongTypeAndExpiredAuthorizationCannotProtectMaterial() throws Exception {
    var installed = installed(); var request = request(installed);
    error("CATALOG_GENERATION_CONFLICT", () -> acquire(new GraphReferenceStore.Acquire(request.referenceId(), request.requestId(), request.graphId(), request.digest(), request.operatorType(), request.expectedGeneration() + 1)));
    error("OPERATOR_TYPE_MISMATCH", () -> acquire(new GraphReferenceStore.Acquire(request.referenceId(), request.requestId(), request.graphId(), request.digest(), "other.operator", request.expectedGeneration())));
    error("IDENTITY_EXPIRED", () -> store.acquire(scope, actor, request, System.currentTimeMillis() - 1));
    assertNull(store.byRequest(scope, actor, request.requestId()));
    assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId())); remove(installed);
  }
  @Test void acquireAndCloseAuditFailuresRollbackReferenceAndUnderlyingUseTogether() throws Exception {
    var installed = installed(); var request = request(installed); var broken = spy(env.mapper);
    doReturn(0).when(broken).audit(any());
    var failing = new MyBatisGraphReferenceStore(mapper, installations, broken, env.tx, Clock.systemUTC());
    assertThrows(IllegalStateException.class, () -> failing.acquire(scope, actor, request, System.currentTimeMillis() + 60000));
    assertNull(store.byRequest(scope, actor, request.requestId())); assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId()));
    var row = acquire(request);
    assertThrows(IllegalStateException.class, () -> failing.close(scope, actor.serviceActor(), row.referenceId()));
    assertEquals("ACTIVE", store.get(scope, actor.serviceActor(), row.referenceId()).state());
    assertFalse(env.store.materialUse(scope, installed.sourceOperationId(), row.materialUseId()).released());
    store.close(scope, actor.serviceActor(), row.referenceId()); remove(installed);
  }
  @Test void committedResponseLossCanBeQueriedAndClosedWithOriginalService() throws Exception {
    var installed = installed(); var request = request(installed);
    var lost = new TransactionTemplate(env.tx.getTransactionManager()) {
      @Override public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> callback) {
        super.execute(callback); throw new IllegalStateException("injected response lost after real commit");
      }
    };
    var uncertain = new MyBatisGraphReferenceStore(mapper, installations, env.mapper, lost, Clock.systemUTC());
    assertThrows(IllegalStateException.class, () -> uncertain.acquire(scope, actor, request, System.currentTimeMillis() + 60000));
    var row = store.byRequest(scope, actor, request.requestId()); assertNotNull(row);
    assertEquals(2, env.mapper.uses(scope, installed.sourceOperationId()));
    assertThrows(IllegalStateException.class, () -> uncertain.close(scope, actor.serviceActor(), row.referenceId()));
    assertEquals("RELEASED", store.get(scope, actor.serviceActor(), row.referenceId()).state());
    assertEquals("RELEASED", store.close(scope, actor.serviceActor(), row.referenceId()).state()); remove(installed);
  }
  @Test void runReferenceAndMaterialRollbackWhenAuditCannotBeWritten() throws Exception {
    var installed = installed();
    var request = runRequest(installed);
    var broken = spy(env.mapper);
    doReturn(0).when(broken).audit(any());
    var failing = new MyBatisRunReferenceStore(runMapper, installations, broken, env.tx, Clock.systemUTC());
    var healthy = new MyBatisRunReferenceStore(runMapper, installations, env.mapper, env.tx, Clock.systemUTC());
    assertThrows(IllegalStateException.class, () -> failing.acquire(scope, actor, request, System.currentTimeMillis() + 60000));
    assertNull(healthy.byRequest(scope, actor, request.requestId()));
    assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId()));

    var row = healthy.acquire(scope, actor, request, System.currentTimeMillis() + 60000);
    doAnswer(invocation -> {
      AdmissionStore.AuditEvent event = invocation.getArgument(0);
      return event.eventType().equals("RUN_REFERENCE_CLOSE_REQUESTED") ? env.mapper.audit(event) : 0;
    }).when(broken).audit(any());
    assertThrows(IllegalStateException.class, () -> failing.close(scope, actor.serviceActor(), row.referenceId()));
    assertEquals("ACTIVE", healthy.get(scope, actor.serviceActor(), row.referenceId()).state());
    assertFalse(env.store.materialUse(scope, installed.sourceOperationId(), row.materialUseId()).released());
    assertEquals("RELEASED", healthy.close(scope, actor.serviceActor(), row.referenceId()).state());
    assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId()));
    remove(installed);
  }
  @Test void concurrentRunAcquisitionAndCloseSettleTheSameMaterialUse() throws Exception {
    var installed = installed();
    var request = runRequest(installed);
    var runs = new MyBatisRunReferenceStore(runMapper, installations, env.mapper, env.tx, Clock.systemUTC());
    var pool = Executors.newFixedThreadPool(2);
    var start = new CountDownLatch(1);
    try {
      var acquisition = pool.submit(() -> {
        start.await();
        try { return runs.acquire(scope, actor, request, System.currentTimeMillis() + 60000).state(); }
        catch (AdmissionException rejected) { return rejected.code(); }
      });
      var closure = pool.submit(() -> { start.await(); return runs.close(scope, actor.serviceActor(), request.referenceId()).state(); });
      start.countDown();
      assertTrue(Set.of("ACTIVE", "RUN_REFERENCE_CLOSED").contains(acquisition.get(30, TimeUnit.SECONDS)));
      assertTrue(Set.of("RELEASED", "CLOSED_BEFORE_ACQUIRE").contains(closure.get(30, TimeUnit.SECONDS)));
      assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId()));
      var original = runs.byRequest(scope, actor, request.requestId());
      if (original == null) error("RUN_REFERENCE_CLOSED", () -> runs.acquire(scope, actor, request, System.currentTimeMillis() + 60000));
      else assertEquals("RELEASED", runs.acquire(scope, actor, request, System.currentTimeMillis() + 60000).state());
    } finally { pool.shutdownNow(); }
    remove(installed);
  }
  private RunReferenceStore.Acquire runRequest(Installation installed) {
    return new RunReferenceStore.Acquire(id(), id(), id(), PackageDigest.ofBytes(id().getBytes(StandardCharsets.UTF_8)).value(),
        installed.digest(), new ManifestJsonCodec().read(installed.manifestJson()).operatorType(), installed.catalogGeneration(),
        installed.attemptId());
  }

  @Test void openRunReadProtectsOriginalObjectAfterParentRunRelease() throws Exception {
    var installed=installed();
    var runs=new MyBatisRunReferenceStore(runMapper,installations,env.mapper,env.tx,Clock.systemUTC());
    var reader=new MyBatisPlanningReadStore(reads,env.mapper,installations,env.tx,Clock.systemUTC(),"package-service");
    var worker=new AuditActor("material-worker","material-worker");
    var command=runRequest(installed);
    var reference=runs.acquire(scope,actor,command,System.currentTimeMillis()+60_000);
    var process=ProcessHandle.current();
    var owner=new Owner(PackageDigest.ofBytes(id().getBytes(StandardCharsets.UTF_8)).value(),process.pid(),
        process.info().startInstant().orElseThrow().toString());
    String readId=id();
    var read=reader.acquireForRun(scope,worker,readId,reference.referenceId(),owner,new PackageDigest(installed.sdkDigest()),
        System.currentTimeMillis()+60_000,runMapper);
    var removal=removals.accept(scope,actor,id(),new PackageDigest(installed.digest()),installed.catalogGeneration(),"等待运行原包读取");
    var coordinator=new PackageRemovalCoordinator(removals,previews,env.objects);
    String drainingReadId=id();
    var inDrain=reader.acquireForRun(scope,worker,drainingReadId,reference.referenceId(),owner,
        new PackageDigest(installed.sdkDigest()),System.currentTimeMillis()+60_000,runMapper);
    assertEquals(reference,inDrain.reference());
    reader.release(scope,drainingReadId,owner);
    try (var stream=env.objects.open(read.admitted().source().objectKey(),read.admitted().source().versionId())) {
      assertEquals("RELEASED",runs.close(scope,actor.serviceActor(),reference.referenceId()).state());
      assertEquals("DRAINING",coordinator.advance(scope,removal.operationId()).status());
      assertFalse(env.store.materialUse(scope,installed.sourceOperationId(),readId).released());
      assertEquals(installed.digest(),PackageDigest.ofBytes(stream.stream().readAllBytes()).value());
      error("RUN_REFERENCE_INACTIVE",()->reader.acquireForRun(scope,worker,id(),reference.referenceId(),owner,
          new PackageDigest(installed.sdkDigest()),System.currentTimeMillis()+60_000,runMapper));
    }
    reader.release(scope,readId,owner);
    assertEquals("REMOVED",coordinator.advance(scope,removal.operationId()).status());
  }
  @Test void stoppedRunRecoveryProtectsOriginalPackageDuringRemovalAndHasIndependentRelease() throws Exception {
    var installed=installed();
    var runs=new MyBatisRunReferenceStore(runMapper,installations,env.mapper,env.tx,Clock.systemUTC());
    var source=runs.acquire(scope,actor,runRequest(installed),System.currentTimeMillis()+60_000);
    var removal=removals.accept(scope,actor,id(),new PackageDigest(installed.digest()),installed.catalogGeneration(),"等待停止检查点");
    var coordinator=new PackageRemovalCoordinator(removals,previews,env.objects);
    var request=new RunReferenceStore.ProtectRecovery(id(),id(),source.runId(),source.runSpecFingerprint());
    error("RUN_REFERENCE_HOLDER_MISMATCH",() -> runs.protectRecovery(scope,"another-control",source.referenceId(),request));
    var auditFailure=spy(env.mapper);
    doReturn(0).when(auditFailure).audit(any());
    var blocked=new MyBatisRunReferenceStore(runMapper,installations,auditFailure,env.tx,Clock.systemUTC());
    int before=env.mapper.uses(scope,installed.sourceOperationId());
    assertThrows(IllegalStateException.class,() -> blocked.protectRecovery(scope,actor.serviceActor(),source.referenceId(),request));
    assertNull(runMapper.recovery(scope,request.referenceId()));
    assertEquals(before,env.mapper.uses(scope,installed.sourceOperationId()));
    var pool=Executors.newFixedThreadPool(2);
    RecoveryPackageReference recovery;
    var start=new CountDownLatch(1);
    try {
      Callable<RecoveryPackageReference> protect=() -> {
        start.await();
        return runs.protectRecovery(scope,actor.serviceActor(),source.referenceId(),request);
      };
      var first=pool.submit(protect);
      var second=pool.submit(protect);
      start.countDown();
      recovery=first.get(30,TimeUnit.SECONDS);
      assertEquals(recovery,second.get(30,TimeUnit.SECONDS));
    } finally { pool.shutdownNow(); }
    assertEquals("ACTIVE",recovery.state());
    assertEquals(source.digest(),recovery.digest());
    assertEquals(source.validationAttemptId(),recovery.validationAttemptId());
    assertEquals("RECOVERY",env.store.materialUse(scope,installed.sourceOperationId(),recovery.materialUseId()).purpose());
    error("RECOVERY_ORIGINAL_RUN_ACTIVE",() -> runs.acquireRecovered(scope,actor,recovery.referenceId(),
        new RunReferenceStore.AcquireRecovered(id(),id(),id(),recovery.checkpointId(),source.runSpecFingerprint()),Long.MAX_VALUE));
    assertEquals("RELEASED",runs.close(scope,actor.serviceActor(),source.referenceId()).state());
    assertEquals(recovery,runs.protectRecovery(scope,actor.serviceActor(),source.referenceId(),request));
    error("RECOVERY_REFERENCE_REQUEST_CONFLICT",() -> runs.protectRecovery(scope,actor.serviceActor(),source.referenceId(),
        new RunReferenceStore.ProtectRecovery(request.referenceId(),id(),source.runId(),source.runSpecFingerprint())));
    error("RUN_REFERENCE_INACTIVE",() -> runs.protectRecovery(scope,actor.serviceActor(),source.referenceId(),
        new RunReferenceStore.ProtectRecovery(id(),id(),source.runId(),source.runSpecFingerprint())));
    assertEquals("DRAINING",coordinator.advance(scope,removal.operationId()).status());
    var next=new RunReferenceStore.AcquireRecovered(id(),id(),id(),recovery.checkpointId(),source.runSpecFingerprint());
    error("RUN_REFERENCE_HOLDER_MISMATCH",() -> runs.acquireRecovered(scope,new AuditActor(actor.actorId(),"other-control"),
        recovery.referenceId(),next,Long.MAX_VALUE));
    error("RUN_RECOVERY_BINDING_MISMATCH",() -> runs.acquireRecovered(scope,actor,recovery.referenceId(),
        new RunReferenceStore.AcquireRecovered(next.referenceId(),next.requestId(),next.runId(),id(),source.runSpecFingerprint()),Long.MAX_VALUE));
    error("RUN_RECOVERY_BINDING_MISMATCH",() -> runs.acquireRecovered(scope,actor,recovery.referenceId(),
        new RunReferenceStore.AcquireRecovered(next.referenceId(),next.requestId(),next.runId(),recovery.checkpointId(),
            PackageDigest.ofBytes(new byte[]{1}).value()),Long.MAX_VALUE));
    assertThrows(IllegalStateException.class,() -> blocked.acquireRecovered(scope,actor,recovery.referenceId(),next,Long.MAX_VALUE));
    assertNull(runMapper.find(scope,next.referenceId()));
    assertEquals(2,env.mapper.uses(scope,installed.sourceOperationId()));
    var resumed=runs.acquireRecovered(scope,actor,recovery.referenceId(),next,Long.MAX_VALUE);
    assertEquals(resumed,runs.getRecovered(scope,actor.serviceActor(),recovery.referenceId(),next.referenceId()));
    assertEquals(next.runId(),resumed.runId());
    assertEquals(source.validationAttemptId(),resumed.validationAttemptId());
    assertEquals(source.catalogGeneration(),resumed.catalogGeneration());
    assertNotEquals(source.materialUseId(),resumed.materialUseId());
    error("RUN_REFERENCE_REQUEST_CONFLICT",() -> runs.acquire(scope,actor,new RunReferenceStore.Acquire(next.referenceId(),
        next.requestId(),next.runId(),source.runSpecFingerprint(),source.digest(),source.operatorType(),
        source.catalogGeneration(),source.validationAttemptId()),Long.MAX_VALUE));
    assertThrows(IllegalStateException.class,() -> blocked.releaseRecovery(scope,actor.serviceActor(),recovery.referenceId()));
    assertEquals("ACTIVE",runs.getRecovery(scope,actor.serviceActor(),recovery.referenceId()).state());
    assertEquals("RELEASED",runs.releaseRecovery(scope,actor.serviceActor(),recovery.referenceId()).state());
    assertEquals("RELEASED",runs.protectRecovery(scope,actor.serviceActor(),source.referenceId(),request).state());
    assertEquals(resumed,runs.acquireRecovered(scope,actor,recovery.referenceId(),next,Long.MAX_VALUE));
    error("RECOVERY_REFERENCE_INACTIVE",() -> runs.acquireRecovered(scope,actor,recovery.referenceId(),
        new RunReferenceStore.AcquireRecovered(id(),id(),id(),recovery.checkpointId(),source.runSpecFingerprint()),Long.MAX_VALUE));
    assertEquals("DRAINING",coordinator.advance(scope,removal.operationId()).status());
    assertEquals("RELEASED",runs.close(scope,actor.serviceActor(),next.referenceId()).state());
    assertEquals("REMOVED",coordinator.advance(scope,removal.operationId()).status());
  }
  @Test void concurrentAcquireAndCloseNeverResurrectAReleasedUse() throws Exception {
    var installed = installed(); var request = request(installed);
    var pool = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
    try {
      var a = pool.submit(() -> { start.await(); try { return acquire(request).state(); } catch (AdmissionException rejected) { return rejected.code(); } });
      var b = pool.submit(() -> { start.await(); return store.close(scope, actor.serviceActor(), request.referenceId()).state(); });
      start.countDown();
      assertTrue(Set.of("ACTIVE", "GRAPH_REFERENCE_CLOSED").contains(a.get(30, TimeUnit.SECONDS)));
      assertTrue(Set.of("RELEASED", "CLOSED_BEFORE_ACQUIRE").contains(b.get(30, TimeUnit.SECONDS)));
      assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId()));
      var existing = store.byRequest(scope, actor, request.requestId());
      if (existing == null) error("GRAPH_REFERENCE_CLOSED", () -> acquire(request));
      else assertEquals("RELEASED", acquire(request).state());
    } finally { pool.shutdownNow(); }
    remove(installed);
  }
  @Test void simultaneousRetriesCreateOnlyOnePersistentUse() throws Exception {
    var installed = installed(); var request = request(installed);
    var pool = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
    try {
      Callable<GraphPackageReference> action = () -> { start.await(); return store.acquire(scope, actor, request, System.currentTimeMillis() + 60000); };
      var a = pool.submit(action); var b = pool.submit(action); start.countDown();
      assertEquals(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
      assertEquals(2, env.mapper.uses(scope, installed.sourceOperationId()));
    } finally { pool.shutdownNow(); }
    store.close(scope, actor.serviceActor(), request.referenceId()); remove(installed);
  }
  @Test void manifestMaximumTypeCanBeInstalledAndPersistedWithoutTruncation() throws Exception {
    String type = "a." + "b".repeat(1022);
    byte[] original = T05PackageFixture.valid(id());
    var output = new ByteArrayOutputStream();
    try (var input = new ZipInputStream(new ByteArrayInputStream(original)); var zip = new ZipOutputStream(output)) {
      for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
        byte[] content = input.readAllBytes();
        if (entry.getName().endsWith(".json")) {
          String text = new String(content, StandardCharsets.UTF_8);
          text = text.replaceAll("(\\\"operatorType\\\"\\s*:\\s*\\\")[^\\\"]*(\\\")", "$1" + type + "$2");
          content = text.getBytes(StandardCharsets.UTF_8);
        }
        zip.putNextEntry(new ZipEntry(entry.getName())); zip.write(content); zip.closeEntry();
      }
    }
    var installed = T08InstalledFixture.install(env, catalog, scope, actor, temp,
        io.gewu.platform.contracts.InstallContracts.PackageState.AVAILABLE, output.toByteArray());
    assertEquals(type, new ManifestJsonCodec().read(installed.manifestJson()).operatorType());
    var reference = acquire(request(installed));
    assertEquals(type, store.get(scope, actor.serviceActor(), reference.referenceId()).operatorType());
    store.close(scope, actor.serviceActor(), reference.referenceId()); remove(installed);
  }
}
