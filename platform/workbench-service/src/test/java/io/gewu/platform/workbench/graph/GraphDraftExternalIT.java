package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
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

/** 真实工作台事务边界验证；不伪造 GRAPH 引用或声称已调用插件/开放图保存 API。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GraphDraftExternalIT {
  HikariDataSource source;
  GraphDraftMapper mapper;
  TransactionTemplate tx;
  MyBatisGraphDraftStore store;
  final Clock clock = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC);
  final String suffix = UUID.randomUUID().toString();
  final GraphActor alice = actor("alice", "org-" + suffix, "space-" + suffix, true);
  final List<GraphWriteReceipt> receipts = new ArrayList<>();
  GraphActor actor(String user, String org, String space, boolean writable) {
    return new GraphActor("graph-test-tenant", org, space, user, "workbench-test", Long.MAX_VALUE, writable);
  }
  @BeforeAll void setup() throws Exception {
    Properties properties = new Properties();
    try (var reader = Files.newBufferedReader(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))))) { properties.load(reader); }
    assertTrue(properties.getProperty("jdbc.url").matches("jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"));
    source = PreviewSessionPersistence.dataSource(properties);
    try (var connection = source.getConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      var runner = new ScriptRunner(connection); runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      try (var reader = new InputStreamReader(getClass().getResourceAsStream("/db/migration/V002__rule_graph_drafts.sql"), StandardCharsets.UTF_8)) { runner.runScript(reader); }
    }
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    mapper = new SqlSessionTemplate(GraphDraftPersistence.sessions(source)).getMapper(GraphDraftMapper.class);
    store = new MyBatisGraphDraftStore(mapper, tx, clock);
  }
  @AfterAll void close() throws Exception {
    if (source == null) return;
    try { Files.writeString(Path.of("target/graph-draft-transaction-evidence.json"),
        tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(receipts)); }
    finally { source.close(); }
  }
  GraphWriteReceipt create() {
    var receipt = store.create(alice, UUID.randomUUID().toString(), "温度草稿");
    receipts.add(receipt); return receipt;
  }
  @Test void replayChecksIdentityExpiryAfterWaitingForRequestLock() {
    var time=new java.util.concurrent.atomic.AtomicLong(clock.millis());
    Clock moving=new Clock() {
      public java.time.ZoneId getZone(){return java.time.ZoneOffset.UTC;}
      public Clock withZone(java.time.ZoneId zone){return this;}
      public java.time.Instant instant(){return java.time.Instant.ofEpochMilli(time.get());}
    };
    var who=new GraphActor(alice.tenantId(),alice.orgId(),alice.spaceId(),alice.actorId(),alice.serviceActor(),time.get()+100,true);
    var original=new MyBatisGraphDraftStore(mapper,tx,moving);String request=UUID.randomUUID().toString();
    original.create(who,request,"原请求");
    var delayed=spy(mapper);
    doAnswer(call->{var row=mapper.lockWrite(call.getArgument(0),call.getArgument(1),call.getArgument(2));time.addAndGet(101);return row;})
        .when(delayed).lockWrite(any(),anyString(),anyString());
    error("GRAPH_IDENTITY_EXPIRED",()->new MyBatisGraphDraftStore(delayed,tx,moving).create(who,request,"原请求"));
  }
  PreparedGraphSnapshot content(String title) { return PreparedGraphSnapshot.empty(title); }
  static void error(String code, org.junit.jupiter.api.function.Executable action) {
    assertEquals(code, assertThrows(GraphException.class, action).code());
  }
  @Test void createAndSaveRetriesReturnOriginalReceiptEvenAfterLaterChanges() {
    String createId = UUID.randomUUID().toString();
    var created = store.create(alice, createId, "original");
    receipts.add(created);
    assertEquals(created, store.create(alice, createId, "original"));
    error("GRAPH_REQUEST_CONFLICT", () -> store.create(alice, createId, "changed"));
    String saveId = UUID.randomUUID().toString();
    var first = store.save(alice, created.graphId(), saveId, new Revision("0"), content("first"));
    assertEquals("SAVED", first.outcome()); assertEquals("1", first.resultRevision());
    var second = store.save(alice, created.graphId(), UUID.randomUUID().toString(), new Revision("1"), content("second"));
    assertEquals("2", second.resultRevision());
    assertEquals(first, store.save(alice, created.graphId(), saveId, new Revision("0"), content("first")));
    assertEquals(first, store.query(alice, "SAVE", saveId));
    assertEquals("first", store.snapshot(alice, created.graphId(), new Revision("1")).title());
    assertEquals("second", store.get(alice, created.graphId()).snapshot().title());
    assertEquals(3, mapper.auditCount(created.graphId()));
    error("GRAPH_REQUEST_CONFLICT", () -> store.save(alice, created.graphId(), saveId, new Revision("0"), content("different")));
    receipts.add(first); receipts.add(second);
  }
  @Test void simultaneousWritersHaveOneWinnerAndConflictIsDurable() throws Exception {
    var created = create();
    var bob = actor("bob", alice.orgId(), alice.spaceId(), true);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
    try {
      var left = executor.submit(() -> { start.await(); return store.save(alice, created.graphId(), a, new Revision("0"), content("left")); });
      var right = executor.submit(() -> { start.await(); return store.save(bob, created.graphId(), b, new Revision("0"), content("right")); });
      start.countDown();
      var l = left.get(20, TimeUnit.SECONDS); var r = right.get(20, TimeUnit.SECONDS);
      assertEquals(Set.of("SAVED", "CONFLICT"), Set.of(l.outcome(), r.outcome()));
      assertEquals("1", store.get(alice, created.graphId()).revision());
      var loser = "CONFLICT".equals(l.outcome()) ? l : r;
      GraphActor who = loser.actorId().equals(alice.actorId()) ? alice : bob;
      assertEquals("1", loser.observedRevision()); assertNull(loser.resultRevision());
      var next = store.save(alice, created.graphId(), UUID.randomUUID().toString(), new Revision("1"), content("later"));
      assertEquals("2", next.resultRevision());
      assertEquals(loser, store.query(who, "SAVE", loser.requestId()));
      receipts.add(l); receipts.add(r);
    } finally { executor.shutdownNow(); }
  }
  @Test void organizationSharingDoesNotLeakAcrossSpaceOrRequestOwners() {
    var created = create();
    var bob = actor("bob", alice.orgId(), alice.spaceId(), true);
    assertEquals(created.graphId(), store.get(bob, created.graphId()).graphId());
    assertNull(store.query(bob, "CREATE", created.requestId()));
    var foreign = actor("alice", "other-org", "other-space", true);
    error("GRAPH_NOT_FOUND", () -> store.get(foreign, created.graphId()));
    error("GRAPH_NOT_FOUND", () -> store.save(foreign, created.graphId(), UUID.randomUUID().toString(), new Revision("0"), content("forbidden")));
    var forgedOrg = actor("alice", "other-org", alice.spaceId(), true);
    error("GRAPH_NOT_FOUND", () -> store.get(forgedOrg, created.graphId()));
    var readonly = actor("reader", alice.orgId(), alice.spaceId(), false);
    assertEquals("0", store.get(readonly, created.graphId()).revision());
    error("GRAPH_WRITE_FORBIDDEN", () -> store.save(readonly, created.graphId(), UUID.randomUUID().toString(), new Revision("0"), content("forbidden")));
  }
  @Test void missingAuditRollsBackSnapshotRevisionAndReceipt() {
    var created = create();
    var broken = spy(mapper);
    doReturn(0).when(broken).audit(any(), anyString());
    var failing = new MyBatisGraphDraftStore(broken, tx, clock);
    String request = UUID.randomUUID().toString();
    assertThrows(IllegalStateException.class, () -> failing.save(alice, created.graphId(), request, new Revision("0"), content("uncommitted")));
    assertEquals("0", store.get(alice, created.graphId()).revision());
    assertNull(store.query(alice, "SAVE", request));
    error("GRAPH_SNAPSHOT_NOT_FOUND", () -> store.snapshot(alice, created.graphId(), new Revision("1")));
    assertEquals(1, mapper.auditCount(created.graphId()));
    assertEquals("SAVED", store.save(alice, created.graphId(), request, new Revision("0"), content("uncommitted")).outcome());
  }
  @Test void durableResultCanBeQueriedUsingFreshConnectionsAfterCallerLosesResponse() throws Exception {
    var created = create(); String request = UUID.randomUUID().toString();
    store.save(alice, created.graphId(), request, new Revision("0"), content("saved-before-response-loss"));
    var fresh = new SqlSessionTemplate(GraphDraftPersistence.sessions(source)).getMapper(GraphDraftMapper.class);
    var restarted = new MyBatisGraphDraftStore(fresh, tx, clock);
    assertEquals("1", restarted.query(alice, "SAVE", request).resultRevision());
    assertEquals("saved-before-response-loss", restarted.get(alice, created.graphId()).snapshot().title());
    // 此项只证明 Repository/连接重建后的持久查询，真正服务进程故障由后续 API 集成验证。
  }
  @Test void identityExpirationDoesNotPermitReadOrRetry() {
    var created = create();
    var expired = new GraphActor(alice.tenantId(), alice.orgId(), alice.spaceId(), alice.actorId(), alice.serviceActor(), clock.millis(), true);
    error("GRAPH_IDENTITY_EXPIRED", () -> store.get(expired, created.graphId()));
    error("GRAPH_IDENTITY_EXPIRED", () -> store.query(expired, "CREATE", created.requestId()));
  }
  @Test void simultaneousSameRequestCreatesOnlyOneRevisionAndAudit() throws Exception {
    var created = create(); String request = UUID.randomUUID().toString();
    var executor = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
    try {
      Callable<GraphWriteReceipt> call = () -> { start.await(); return store.save(alice, created.graphId(), request,
          new Revision("0"), content("same-frozen-edit")); };
      var a = executor.submit(call); var b = executor.submit(call); start.countDown();
      assertEquals(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
      assertEquals("1", store.get(alice, created.graphId()).revision());
      assertEquals(2, mapper.auditCount(created.graphId()));
    } finally { executor.shutdownNow(); }
  }
  @Test void createAndConflictAuditFailuresDoNotLeaveFalseReceipts() {
    var broken = spy(mapper); doReturn(0).when(broken).audit(any(), anyString());
    var failing = new MyBatisGraphDraftStore(broken, tx, clock);
    String createRequest = UUID.randomUUID().toString();
    assertThrows(IllegalStateException.class, () -> failing.create(alice, createRequest, "failed-create"));
    assertNull(store.query(alice, "CREATE", createRequest));
    var created = store.create(alice, createRequest, "failed-create");
    store.save(alice, created.graphId(), UUID.randomUUID().toString(), new Revision("0"), content("winner"));
    String conflictRequest = UUID.randomUUID().toString();
    assertThrows(IllegalStateException.class, () -> failing.save(alice, created.graphId(), conflictRequest, new Revision("0"), content("loser")));
    assertNull(store.query(alice, "SAVE", conflictRequest));
    assertEquals("1", store.get(alice, created.graphId()).revision());
    assertEquals("CONFLICT", store.save(alice, created.graphId(), conflictRequest, new Revision("0"), content("loser")).outcome());
  }

  // 允许的数据库主机由测试环境独立指定。缺失或格式不合法时，在打开连接前拒绝。
  private static String approvedMysqlHostPattern() {
    String host = System.getenv("GEWU_IT_MYSQL_HOST");
    if (host == null || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) {
      throw new IllegalStateException("GEWU_IT_MYSQL_HOST required for external tests");
    }
    return java.util.regex.Pattern.quote(host);
  }
}
