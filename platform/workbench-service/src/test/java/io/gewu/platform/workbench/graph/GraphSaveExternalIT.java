package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.preview.persistence.PreviewSessionPersistence;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 真实 MySQL 责任与事务测试；引用证明由测试构造，仅验证消费者，不能冒充远端实际获取。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GraphSaveExternalIT {
  HikariDataSource source; GraphSaveMapper mapper; GraphDraftMapper draftMapper;
  MyBatisGraphDraftStore drafts; MyBatisGraphSaveStore store; TransactionTemplate tx;
  final Clock clock = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC);
  final String scope = "save-" + UUID.randomUUID();
  final GraphActor actor = new GraphActor("graph-save-test", scope, scope, "author", "workbench", Long.MAX_VALUE, true);
  static String id() { return UUID.randomUUID().toString(); }
  @BeforeAll void setup() throws Exception {
    var properties = new Properties();
    try (var reader = Files.newBufferedReader(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))))) { properties.load(reader); }
    source = PreviewSessionPersistence.dataSource(properties);
    try (var connection = source.getConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      var runner = new ScriptRunner(connection); runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      for (String name : List.of("V002__rule_graph_drafts.sql", "V003__rule_graph_save_intents.sql"))
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/db/migration/" + name), StandardCharsets.UTF_8)) { runner.runScript(reader); }
    }
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    var sessions = new SqlSessionTemplate(GraphDraftPersistence.sessions(source));
    mapper = sessions.getMapper(GraphSaveMapper.class); draftMapper = sessions.getMapper(GraphDraftMapper.class);
    drafts = new MyBatisGraphDraftStore(draftMapper, tx, clock); store = new MyBatisGraphSaveStore(mapper, draftMapper, tx, clock);
  }
  @AfterAll void close() { if (source != null) source.close(); }
  String graph() { return drafts.create(actor, id(), "待保存草稿").graphId(); }
  GraphPackageBinding binding() { return new GraphPackageBinding(PackageDigest.ofBytes(id().getBytes(StandardCharsets.UTF_8)).value(), "example.temperature", 2); }
  GraphSaveIntent accept(String graph, String save, String revision, List<GraphPackageBinding> bindings) {
    return store.accept(actor, save, graph, new Revision(revision), PreparedGraphSnapshot.empty("准备完成的内部草稿"), bindings);
  }
  GraphReferenceProof proof(GraphSaveIntent intent, GraphSaveReference ref) {
    return new GraphReferenceProof(ref.referenceId(), intent.spaceId(), intent.graphId(), ref.digest(), ref.operatorType(),
        ref.generation(), id(), id(), id(), "ACTIVE");
  }
  void acquire(GraphSaveIntent intent) {
    for (var ref : store.references(intent.operationId(), actor.serviceActor()))
      if (ref.state().equals("PLANNED")) store.acquired(intent.operationId(), actor.serviceActor(), proof(intent, ref));
  }
  static void error(String code, org.junit.jupiter.api.function.Executable action) {
    assertEquals(code, assertThrows(GraphException.class, action).code());
  }
  @Test void recoveryContinuesPastUnknownResultsAndRetriesOriginalResponsibility() {
    String worker = "recovery-" + id();
    var owner = new GraphActor(actor.tenantId(),scope,scope,actor.actorId(),worker,Long.MAX_VALUE,true);
    String graph = drafts.create(owner,id(),"定时恢复").graphId();
    var pending = PreparedGraphSnapshot.empty("持久保存");
    for (int i = 0; i < 2; i++) {
      var intent = store.accept(owner,id(),graph,new Revision("0"),pending,List.of(binding()));
      store.abort(intent.operationId(),worker,"TEST_COMPENSATION");
    }
    var ids = store.pendingIds(worker,null,10);
    assertEquals(2,ids.size());
    var remote = mock(PackageGraphClient.class);
    when(remote.serviceActor()).thenReturn(worker);
    var errorOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
    when(remote.close(any(),any())).thenAnswer(call -> {
      GraphSaveIntent row = call.getArgument(0);
      GraphSaveReference ref = call.getArgument(1);
      if (row.operationId().equals(ids.get(0)) && errorOnce.getAndSet(false))
        throw new GraphException("PACKAGE_RESULT_UNKNOWN",503);
      return new PackageGraphClient.CloseProof(ref.referenceId(),"CLOSED_BEFORE_ACQUIRE");
    });
    var reopened = new MyBatisGraphSaveStore(mapper,draftMapper,tx,clock);
    var recovery = new GraphSaveRecovery(reopened,new GraphSaveCoordinator(reopened,remote,clock),worker,1);
    recovery.runPage();
    assertEquals("ABORTING",store.get(ids.get(0),worker).phase());
    recovery.runPage();
    assertEquals("ABORTED",store.get(ids.get(1),worker).phase());
    recovery.runPage(); // reached end, revisit unknown outcome on the next sweep
    recovery.runPage();
    assertEquals("ABORTED",store.get(ids.get(0),worker).phase());
    verify(remote,never()).acquire(any(),any(),any());
  }
  @Test void durableRequestIsFixedAndCommitProtectsHistoricalReferences() {
    String graph = graph(), request = id(); var binding = binding(); var intent = accept(graph, request, "0", List.of(binding));
    assertEquals("PREPARING", intent.phase()); assertEquals(intent, accept(graph, request, "0", List.of(binding)));
    assertEquals(intent, new MyBatisGraphSaveStore(mapper, draftMapper, tx, clock).query(actor, request));
    error("GRAPH_SAVE_REQUEST_CONFLICT", () -> accept(graph, request, "1", List.of(binding)));
    error("GRAPH_REFERENCES_PENDING", () -> store.commit(intent.operationId(), actor.serviceActor()));
    acquire(intent); assertEquals("COMMITTED", store.commit(intent.operationId(), actor.serviceActor()).phase());
    assertEquals("1", drafts.get(actor, graph).revision());
    assertEquals("COMMITTED", store.abort(intent.operationId(), actor.serviceActor(), "CANCELLED").phase());
    var next = accept(graph, id(), "1", List.of(binding));
    var original = store.references(intent.operationId(), actor.serviceActor()).get(0);
    var reused = store.references(next.operationId(), actor.serviceActor()).get(0);
    assertEquals("REUSED", reused.ownership()); assertEquals(original.referenceId(), reused.referenceId());
    store.abort(next.operationId(), actor.serviceActor(), "CANCELLED");
    assertEquals("ABORTED", store.settleAbort(next.operationId(), actor.serviceActor()).phase());
    assertEquals("ACQUIRED", store.references(intent.operationId(), actor.serviceActor()).get(0).state());
    error("GRAPH_REFERENCE_NOT_OWNED", () -> store.closed(next.operationId(), actor.serviceActor(), reused.referenceId(), "RELEASED"));
  }
  @Test void conflictNeedsAllOwnedReferencesClosedAndLateProofCannotReopen() {
    String graph = graph(); var first = accept(graph, id(), "0", List.of(binding()));
    var second = accept(graph, id(), "0", List.of(binding())); acquire(first); acquire(second);
    store.commit(first.operationId(), actor.serviceActor());
    assertEquals("ABORTING", store.commit(second.operationId(), actor.serviceActor()).phase());
    assertEquals("CAS_CONFLICT", store.get(second.operationId(), actor.serviceActor()).reason());
    error("GRAPH_RELEASE_PENDING", () -> store.settleAbort(second.operationId(), actor.serviceActor()));
    var ref = store.references(second.operationId(), actor.serviceActor()).get(0);
    store.closed(second.operationId(), actor.serviceActor(), ref.referenceId(), "RELEASED");
    assertEquals("ABORTED", store.settleAbort(second.operationId(), actor.serviceActor()).phase());
    error("GRAPH_REFERENCE_CLOSED", () -> store.acquired(second.operationId(), actor.serviceActor(), proof(second, ref)));
    assertEquals("1", drafts.get(actor, graph).revision());
  }
  @Test void cancellationClosesUnsentReferencesAndPreventsCommit() {
    var intent = accept(graph(), id(), "0", List.of(binding())); var ref = store.references(intent.operationId(), actor.serviceActor()).get(0);
    store.abort(intent.operationId(), actor.serviceActor(), "CANCELLED");
    assertEquals("ABORTING", store.commit(intent.operationId(), actor.serviceActor()).phase());
    store.closed(intent.operationId(), actor.serviceActor(), ref.referenceId(), "CLOSED_BEFORE_ACQUIRE");
    assertEquals("ABORTED", store.settleAbort(intent.operationId(), actor.serviceActor()).phase());
    assertEquals("0", drafts.get(actor, intent.graphId()).revision());
  }
  @Test void auditFailureRollsBackAcceptAndAtomicCommit() {
    var broken = spy(mapper);
    doThrow(new IllegalStateException("AUDIT_TEST_FAILURE")).when(broken).audit(any(), anyString(), nullable(String.class), anyString());
    var failing = new MyBatisGraphSaveStore(broken, draftMapper, tx, clock);
    String graph = graph(), save = id();
    assertThrows(IllegalStateException.class, () -> failing.accept(actor, save, graph, new Revision("0"), PreparedGraphSnapshot.empty("x"), List.of()));
    assertNull(store.query(actor, save));
    var intent = accept(graph, id(), "0", List.of(binding())); acquire(intent);
    assertThrows(IllegalStateException.class, () -> failing.commit(intent.operationId(), actor.serviceActor()));
    assertEquals("PREPARING", store.get(intent.operationId(), actor.serviceActor()).phase());
    assertEquals("0", drafts.get(actor, graph).revision());
    assertNull(drafts.query(actor, "SAVE", intent.operationId()));
    assertEquals("COMMITTED", store.commit(intent.operationId(), actor.serviceActor()).phase());
  }
  @Test void scopeServiceAndProofCannotBeForged() {
    var intent = accept(graph(), id(), "0", List.of(binding()));
    error("GRAPH_SAVE_HOLDER_MISMATCH", () -> store.get(intent.operationId(), "other"));
    var foreign = new GraphActor(actor.tenantId(), "other", "other", actor.actorId(), actor.serviceActor(), Long.MAX_VALUE, true);
    assertNull(store.query(foreign, intent.saveId()));
    error("GRAPH_NOT_FOUND", () -> store.accept(foreign, id(), intent.graphId(), new Revision("0"), intent.prepared(), List.of()));
    var ref = store.references(intent.operationId(), actor.serviceActor()).get(0); var valid = proof(intent, ref);
    var wrong = new GraphReferenceProof(valid.referenceId(), valid.spaceId(), id(), valid.digest(), valid.operatorType(), valid.generation(),
        valid.catalogOperationId(), valid.sourceOperationId(), valid.validationAttemptId(), "ACTIVE");
    error("GRAPH_REFERENCE_PROOF_MISMATCH", () -> store.acquired(intent.operationId(), actor.serviceActor(), wrong));
    store.acquired(intent.operationId(), actor.serviceActor(), valid);
    error("GRAPH_REFERENCE_PROOF_CHANGED", () -> store.acquired(intent.operationId(), actor.serviceActor(), proof(intent, ref)));
  }
  @Test void coordinatorRecoversUnknownAcquisitionWithoutUserCredentialOrDuplicateAcquire() {
    String graph=graph(),save=id();var remote=mock(PackageGraphClient.class);
    when(remote.serviceActor()).thenReturn(actor.serviceActor());when(remote.authorize("test-credential",actor.spaceId())).thenReturn(actor);
    var state=new HashMap<String,GraphReferenceProof>();
    when(remote.get(any(),any())).thenAnswer(call->state.get(((GraphSaveReference)call.getArgument(1)).referenceId()));
    when(remote.acquire(anyString(),any(),any())).thenAnswer(call->{
      GraphSaveIntent intent=call.getArgument(1);GraphSaveReference ref=call.getArgument(2);
      state.put(ref.referenceId(),proof(intent,ref));throw new GraphException("PACKAGE_RESULT_UNKNOWN",503);
    });
    var coordinator=new GraphSaveCoordinator(store,remote,clock);
    error("PACKAGE_RESULT_UNKNOWN",()->coordinator.submit("test-credential",actor.spaceId(),save,graph,new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding())));
    var intent=store.query(actor,save);assertNotNull(intent);assertEquals("PREPARING",intent.phase());
    var recovered=new GraphSaveCoordinator(new MyBatisGraphSaveStore(mapper,draftMapper,tx,clock),remote,clock).reconcile(intent.operationId());
    assertEquals("COMMITTED",recovered.intent().phase());assertEquals("1",drafts.get(actor,graph).revision());
    verify(remote,times(1)).acquire(anyString(),any(),any());verify(remote,never()).close(any(),any());
  }
  @Test void expiryOnlyAbortsUncommittedResponsibilityAndCleanupCanRetryWithoutUser() {
    var shortActor=new GraphActor(actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId(),actor.serviceActor(),clock.millis()+100,true);
    var intent=store.accept(shortActor,id(),graph(),new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding()));
    Clock later=Clock.offset(clock,Duration.ofSeconds(1));
    var expiredStore=new MyBatisGraphSaveStore(mapper,draftMapper,tx,later);
    var remote=mock(PackageGraphClient.class);when(remote.serviceActor()).thenReturn(actor.serviceActor());
    when(remote.close(any(),any())).thenThrow(new GraphException("PACKAGE_RESULT_UNKNOWN",503)).thenAnswer(call->
        new PackageGraphClient.CloseProof(((GraphSaveReference)call.getArgument(1)).referenceId(),"CLOSED_BEFORE_ACQUIRE"));
    var coordinator=new GraphSaveCoordinator(expiredStore,remote,later);
    error("PACKAGE_RESULT_UNKNOWN",()->coordinator.reconcile(intent.operationId()));
    assertEquals("ABORTING",store.get(intent.operationId(),actor.serviceActor()).phase());
    assertEquals("ABORTED",coordinator.reconcile(intent.operationId()).intent().phase());
    verify(remote,never()).acquire(any(),any(),any());verify(remote,never()).authorize(any(),any());
    assertEquals("0",drafts.get(actor,intent.graphId()).revision());
  }
  @Test void pendingRemoteAcquisitionRequiresFreshUserAndCancelFencesIt() {
    var intent=accept(graph(),id(),"0",List.of(binding()));
    var remote=mock(PackageGraphClient.class);when(remote.serviceActor()).thenReturn(actor.serviceActor());
    when(remote.authorize("test-credential",actor.spaceId())).thenReturn(actor);
    when(remote.close(any(),any())).thenAnswer(call->new PackageGraphClient.CloseProof(((GraphSaveReference)call.getArgument(1)).referenceId(),"CLOSED_BEFORE_ACQUIRE"));
    var coordinator=new GraphSaveCoordinator(store,remote,clock);
    assertEquals("USER_AUTHORIZATION_REQUIRED",coordinator.reconcile(intent.operationId()).waitingCode());
    verify(remote,never()).acquire(any(),any(),any());
    assertEquals("ABORTED",coordinator.cancel("test-credential",actor.spaceId(),intent.saveId()).intent().phase());
    assertEquals("ABORTED",coordinator.reconcile(intent.operationId()).intent().phase());
    verify(remote,times(1)).close(any(),any());
  }
  @Test void realCommitResponseLossDoesNotReleaseSavedReferences() {
    var intent=accept(graph(),id(),"0",List.of(binding()));acquire(intent);
    var lost=new TransactionTemplate(tx.getTransactionManager()) {
      @Override public <T>T execute(org.springframework.transaction.support.TransactionCallback<T> callback) {
        boolean outer=!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        T result=super.execute(callback);
        if(outer) throw new IllegalStateException("response lost after outer transaction commit");
        return result;
      }
    };
    var uncertain=new MyBatisGraphSaveStore(mapper,draftMapper,lost,clock);
    assertThrows(IllegalStateException.class,()->uncertain.commit(intent.operationId(),actor.serviceActor()));
    assertEquals("COMMITTED",store.get(intent.operationId(),actor.serviceActor()).phase());
    assertEquals("1",drafts.get(actor,intent.graphId()).revision());
    var remote=mock(PackageGraphClient.class);when(remote.serviceActor()).thenReturn(actor.serviceActor());
    assertEquals("COMMITTED",new GraphSaveCoordinator(store,remote,clock).reconcile(intent.operationId()).intent().phase());
    verify(remote,never()).close(any(),any());
  }
  @Test void simultaneousCommitAndCancellationHaveOneDurableDecision() throws Exception {
    var intent=accept(graph(),id(),"0",List.of(binding()));acquire(intent);
    var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
    try {
      var commit=pool.submit(()->{start.await();return store.commit(intent.operationId(),actor.serviceActor());});
      var cancel=pool.submit(()->{start.await();return store.abort(intent.operationId(),actor.serviceActor(),"CANCELLED");});
      start.countDown();commit.get(20,TimeUnit.SECONDS);cancel.get(20,TimeUnit.SECONDS);
      var finalRow=store.get(intent.operationId(),actor.serviceActor());
      assertTrue(Set.of("COMMITTED","ABORTING").contains(finalRow.phase()));
      assertEquals(finalRow.phase().equals("COMMITTED")?"1":"0",drafts.get(actor,intent.graphId()).revision());
      assertEquals("ACQUIRED",store.references(intent.operationId(),actor.serviceActor()).get(0).state());
    } finally {pool.shutdownNow();}
  }
  @Test void lateAcquireRejectionCannotCompensateAnotherWorkerCommittedSave() {
    String graph=graph(),save=id();var remote=mock(PackageGraphClient.class);
    when(remote.serviceActor()).thenReturn(actor.serviceActor());when(remote.authorize("test-credential",actor.spaceId())).thenReturn(actor);
    when(remote.acquire(anyString(),any(),any())).thenAnswer(call->{
      GraphSaveIntent intent=call.getArgument(1);GraphSaveReference ref=call.getArgument(2);
      // 模拟另一协调者已查到真实结果并提交；本调用随后才得到过期的明确拒绝。
      store.acquired(intent.operationId(),actor.serviceActor(),proof(intent,ref));
      store.commit(intent.operationId(),actor.serviceActor());
      throw new GraphException("CATALOG_GENERATION_CONFLICT",409);
    });
    when(remote.close(any(),any())).thenAnswer(call->new PackageGraphClient.CloseProof(((GraphSaveReference)call.getArgument(1)).referenceId(),"RELEASED"));
    var result=new GraphSaveCoordinator(store,remote,clock).submit("test-credential",actor.spaceId(),save,graph,new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding()));
    assertEquals("COMMITTED",result.intent().phase());verify(remote,never()).close(any(),any());
  }
  @Test void recoveryPagesAreBoundedToOwningServiceAndExcludeTerminalResponsibilities() {
    String service="recovery-"+id();
    var owner=new GraphActor(actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId(),service,Long.MAX_VALUE,true);
    String graph=graph();var a=store.accept(owner,id(),graph,new Revision("0"),PreparedGraphSnapshot.empty("a"),List.of());
    var b=store.accept(owner,id(),graph,new Revision("0"),PreparedGraphSnapshot.empty("b"),List.of());
    var page=store.pendingIds(service,null,1);assertEquals(1,page.size());
    var next=store.pendingIds(service,page.get(0),1);assertEquals(1,next.size());
    assertEquals(Set.of(a.operationId(),b.operationId()),Set.of(page.get(0),next.get(0)));
    assertTrue(store.pendingIds(service,next.get(0),1).isEmpty());
    assertTrue(store.pendingIds("foreign-"+id(),null,100).isEmpty());
    store.commit(a.operationId(),service);
    assertEquals(List.of(b.operationId()),store.pendingIds(service,null,100));
  }
  PackageGraphClient remote() {
    var remote=mock(PackageGraphClient.class);when(remote.serviceActor()).thenReturn(actor.serviceActor());
    when(remote.authorize("test-credential",actor.spaceId())).thenReturn(actor);
    when(remote.acquire(anyString(),any(),any())).thenAnswer(c->proof(c.getArgument(1),c.getArgument(2)));
    when(remote.close(any(),any())).thenAnswer(c->new PackageGraphClient.CloseProof(((GraphSaveReference)c.getArgument(1)).referenceId(),"RELEASED"));
    return remote;
  }
  @Test void outerTransactionMustBeRejectedBeforeAnyRemoteSideEffect() {
    var remote=remote();var coordinator=new GraphSaveCoordinator(store,remote,clock);String graph=graph(),save=id();
    tx.executeWithoutResult(status->{
      error("GRAPH_REMOTE_IN_TRANSACTION",()->coordinator.submit("test-credential",actor.spaceId(),save,graph,new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding())));
      status.setRollbackOnly();
    });
    verify(remote,never()).acquire(any(),any(),any());assertNull(store.query(actor,save));
  }
  @Test void expiredOriginalDeadlineCannotAcquireUsingRenewedCredential() { deadlineAfterLookup(true); }
  @Test void expiredOriginalDeadlineCannotReturnWaitingForUser() { deadlineAfterLookup(false); }
  void deadlineAfterLookup(boolean user) {
    var now=new java.util.concurrent.atomic.AtomicLong(clock.millis());
    Clock moving=moving(now);var shortActor=new GraphActor(actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId(),actor.serviceActor(),now.get()+100,true);
    var intent=store.accept(shortActor,id(),graph(),new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding()));
    var remote=remote();when(remote.get(any(),any())).thenAnswer(c->{now.addAndGet(101);return null;});
    var coordinator=new GraphSaveCoordinator(new MyBatisGraphSaveStore(mapper,draftMapper,tx,moving),remote,moving);
    var result=user?coordinator.resume("test-credential",actor.spaceId(),intent.saveId()):coordinator.reconcile(intent.operationId());
    assertEquals("ABORTED",result.intent().phase());assertEquals("AUTHORIZATION_EXPIRED",result.intent().reason());
    verify(remote,never()).acquire(any(),any(),any());
  }
  static Clock moving(java.util.concurrent.atomic.AtomicLong now) {
    return new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}
      public Instant instant(){return Instant.ofEpochMilli(now.get());}};
  }
  @Test void authoritativeMissingCatalogClosesEarlierReferencesButUnknown404IsNotAbsence() {
    var remote=remote();var count=new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(c->{if(count.incrementAndGet()==2)throw new GraphException("CATALOG_NOT_FOUND",404);return proof(c.getArgument(1),c.getArgument(2));}).when(remote).acquire(anyString(),any(),any());
    var result=new GraphSaveCoordinator(store,remote,clock).submit("test-credential",actor.spaceId(),id(),graph(),new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding(),binding()));
    assertEquals("ABORTED",result.intent().phase());verify(remote,times(2)).close(any(),any());
    var unknown=remote();doThrow(new GraphException("PACKAGE_HTTP_REJECTED",404)).when(unknown).acquire(anyString(),any(),any());
    String request=id();error("PACKAGE_HTTP_REJECTED",()->new GraphSaveCoordinator(store,unknown,clock).submit("test-credential",actor.spaceId(),request,graph(),new Revision("0"),PreparedGraphSnapshot.empty("x"),List.of(binding())));
    assertEquals("PREPARING",store.query(actor,request).phase());verify(unknown,never()).close(any(),any());
  }
  @Test void responseMustMatchCurrentReferenceEvenWhenAllReferencesAreReused() {
    String graph=graph();var bindings=List.of(binding(),binding());var first=accept(graph,id(),"0",bindings);acquire(first);store.commit(first.operationId(),actor.serviceActor());
    var second=accept(graph,id(),"1",bindings);var refs=store.references(second.operationId(),actor.serviceActor());
    assertTrue(refs.stream().allMatch(r->r.ownership().equals("REUSED")));
    var a=refs.get(0);var aProof=new GraphReferenceProof(a.referenceId(),second.spaceId(),graph,a.digest(),a.operatorType(),a.generation(),a.catalogOperationId(),a.sourceOperationId(),a.validationAttemptId(),"ACTIVE");
    var remote=remote();when(remote.get(any(),any())).thenReturn(aProof);
    error("GRAPH_REFERENCE_PROOF_MISMATCH",()->new GraphSaveCoordinator(store,remote,clock).reconcile(second.operationId()));
    assertEquals("1",drafts.get(actor,graph).revision());verify(remote,never()).close(any(),any());
  }
  @Test void cancellationMustRecheckCurrentUserAfterIntentLock() {
    var intent=accept(graph(),id(),"0",List.of());var now=new java.util.concurrent.atomic.AtomicLong(clock.millis());Clock moving=moving(now);
    var expiring=new GraphActor(actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId(),actor.serviceActor(),now.get()+100,true);
    var delayed=spy(mapper);
    doAnswer(c->{var r=mapper.lock(c.getArgument(0));now.addAndGet(101);return r;}).when(delayed).lock(anyString());
    doAnswer(c->{var r=mapper.lockRequest(c.getArgument(0),c.getArgument(1));now.addAndGet(101);return r;}).when(delayed).lockRequest(any(),anyString());
    var remote=remote();when(remote.authorize("test-credential",actor.spaceId())).thenReturn(expiring);
    var coordinator=new GraphSaveCoordinator(new MyBatisGraphSaveStore(delayed,draftMapper,tx,moving),remote,moving);
    error("GRAPH_IDENTITY_EXPIRED",()->coordinator.cancel("test-credential",actor.spaceId(),intent.saveId()));
    assertEquals("PREPARING",store.get(intent.operationId(),actor.serviceActor()).phase());verify(remote,never()).close(any(),any());
  }
}
