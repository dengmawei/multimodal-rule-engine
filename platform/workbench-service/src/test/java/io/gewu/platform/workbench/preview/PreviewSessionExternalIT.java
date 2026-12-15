package io.gewu.platform.workbench.preview;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.workbench.preview.domain.*;
import io.gewu.platform.workbench.preview.persistence.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.zaxxer.hikari.HikariDataSource;

/** Real workbench MySQL transactions only. Grant/close receipts are repository-boundary inputs,
 * not evidence that a package service or external release actually acknowledged them. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PreviewSessionExternalIT {
  HikariDataSource ds;
  TransactionTemplate tx;
  PreviewSessionMapper mapper;
  MyBatisPreviewSessionStore store;
  final String suffix = UUID.randomUUID().toString();
  final PreviewIdentity identity = new PreviewIdentity("t06-test-tenant", "sessions-"+suffix,
      "space-test-"+suffix, "session-user", "workbench-"+suffix, 10000, false);
  final String digest = PackageDigest.ofBytes(new byte[]{1}).value();
  final List<String> sessions = new ArrayList<>();
  @BeforeAll void setup() throws Exception {
    Properties properties = new Properties();
    try (var input = Files.newBufferedReader(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))))) { properties.load(input); }
    assertTrue(properties.getProperty("jdbc.url").matches("jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"));
    ds = PreviewSessionPersistence.dataSource(properties);
    try (var connection = ds.getConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      var runner = new ScriptRunner(connection); runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      try (var input = new InputStreamReader(getClass().getResourceAsStream("/db/migration/V001__wp01_t06_workbench.sql"), StandardCharsets.UTF_8)) { runner.runScript(input); }
    }
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    mapper = new SqlSessionTemplate(PreviewSessionPersistence.sessions(ds)).getMapper(PreviewSessionMapper.class);
    store = new MyBatisPreviewSessionStore(mapper, tx);
  }
  @AfterAll void close() throws Exception {
    if (ds == null) return;
    try {
      if (store != null) Files.writeString(Path.of("target/t06-workbench-session-evidence.json"),
          tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter()
              .writeValueAsString(sessions.stream().map(id -> store.get(identity, id)).toList()));
    } finally { ds.close(); }
  }
  PreviewSession begin(String request) {
    var row = store.begin(PreviewSession.proposed(identity, request, digest, 1, 5000));
    if (!sessions.contains(row.sessionId())) sessions.add(row.sessionId());
    return row;
  }
  PreviewSessionStore.GrantAcceptance grant(PreviewSession row) {
    return new PreviewSessionStore.GrantAcceptance(row.grantId(), row.sessionId(), row.pageInstanceId(), row.digest(), 4500, false);
  }
  void finish(PreviewSession row) {
    store.requestClose(row.sessionId(), identity.serviceActor(), "TEST_COMPLETED");
    store.closed(row.sessionId(), identity.serviceActor(), new PreviewSessionStore.CloseProof(row.grantId(), "RELEASED", false));
  }
  static void error(String code, org.junit.jupiter.api.function.Executable work) {
    assertEquals(code, assertThrows(PreviewException.class, work).code());
  }

  @Test void retriesPreserveOriginalIdentitiesAndRejectChangedPayload() {
    String request = UUID.randomUUID().toString();
    var row = begin(request);
    assertEquals(row, begin(request));
    assertEquals(row, store.byRequest(identity, request));
    error("SESSION_REQUEST_CONFLICT", () -> store.begin(PreviewSession.proposed(identity, request,
        PackageDigest.ofBytes(new byte[]{2}).value(), 1, 5000)));
    finish(row);
  }
  @Test void closingWinsAgainstLateGrantActivationAndSurvivesRepositoryRecreation() throws Exception {
    var row = begin(UUID.randomUUID().toString());
    store.requestClose(row.sessionId(), identity.actorId(), "USER_CLOSED");
    assertEquals("CLOSING", store.activate(row.sessionId(), identity.serviceActor(), grant(row)).phase());
    var freshMapper = new SqlSessionTemplate(PreviewSessionPersistence.sessions(ds)).getMapper(PreviewSessionMapper.class);
    var restarted = new MyBatisPreviewSessionStore(freshMapper, tx);
    assertTrue(restarted.candidates(identity.serviceActor(), 2000, null, 100).stream().anyMatch(r -> r.sessionId().equals(row.sessionId())));
    var done = restarted.closed(row.sessionId(), identity.serviceActor(), new PreviewSessionStore.CloseProof(row.grantId(), "CLOSED_BEFORE_OPEN", false));
    assertEquals("CLOSED", done.phase());
    assertEquals(done, store.activate(row.sessionId(), identity.serviceActor(), grant(row)));
  }
  @Test void pendingOrWrongGrantCannotProveRelease() {
    var row = begin(UUID.randomUUID().toString());
    store.requestClose(row.sessionId(), identity.actorId(), "USER_CLOSED");
    error("REMOTE_CLOSE_INCOMPLETE", () -> store.closed(row.sessionId(), identity.serviceActor(),
        new PreviewSessionStore.CloseProof(row.grantId(), "REVOKED", true)));
    error("REMOTE_GRANT_MISMATCH", () -> store.closed(row.sessionId(), identity.serviceActor(),
        new PreviewSessionStore.CloseProof("another-grant", "RELEASED", false)));
    assertEquals("CLOSING", store.get(identity, row.sessionId()).phase());
    finish(row);
  }
  @Test void ownerSpaceAndServiceAreCheckedOnEveryAccess() {
    var row = begin(UUID.randomUUID().toString());
    var other = new PreviewIdentity(identity.tenantId(), "other-org", "other-space", identity.actorId(), identity.serviceActor(), 10000, false);
    error("SESSION_NOT_FOUND", () -> store.get(other, row.sessionId()));
    error("SESSION_HOLDER_MISMATCH", () -> store.activate(row.sessionId(), "other-service", grant(row)));
    assertTrue(store.candidates("other-service", 9999, null, 100).isEmpty());
    finish(row);
  }
  @Test void activationKeepsEarliestDeadlineAndExpiryCreatesClosingWork() {
    var row = begin(UUID.randomUUID().toString());
    var active = store.activate(row.sessionId(), identity.serviceActor(), grant(row));
    assertEquals("ACTIVE", active.phase()); assertEquals(4500, active.deadlineMillis());
    assertFalse(store.candidates(identity.serviceActor(), 4499, null, 100).stream().anyMatch(r -> r.sessionId().equals(row.sessionId())));
    assertTrue(store.candidates(identity.serviceActor(), 4500, null, 100).stream().anyMatch(r -> r.sessionId().equals(row.sessionId())));
    finish(row);
  }
  @Test void auditFailureRollsBackLocalCloseIntent() {
    var row = begin(UUID.randomUUID().toString());
    var broken = spy(mapper);
    doThrow(new IllegalStateException("injected workbench audit failure")).when(broken).audit(any(), any(), any(), any());
    var failing = new MyBatisPreviewSessionStore(broken, tx);
    assertThrows(IllegalStateException.class, () -> failing.requestClose(row.sessionId(), identity.actorId(), "USER_CLOSED"));
    assertEquals("PREPARING", store.get(identity, row.sessionId()).phase());
    finish(row);
  }
  @Test void activeAccessTighteningIsDurableMonotonicAndAudited() {
    var row=begin(UUID.randomUUID().toString());var active=store.activate(row.sessionId(),identity.serviceActor(),grant(row));
    var readonly=new PreviewSessionStore.GrantAcceptance(row.grantId(),row.sessionId(),row.pageInstanceId(),row.digest(),4000,true);
    var broken=spy(mapper);doThrow(new IllegalStateException("injected restriction audit failure")).when(broken).audit(any(),any(),any(),any());
    var failing=new MyBatisPreviewSessionStore(broken,tx);
    assertThrows(IllegalStateException.class,()->failing.activate(row.sessionId(),identity.serviceActor(),readonly));
    assertEquals(active,store.get(identity,row.sessionId()));
    var tightened=store.activate(row.sessionId(),identity.serviceActor(),readonly);
    assertTrue(tightened.readOnly());assertEquals(4000,tightened.deadlineMillis());assertEquals(active.revision()+1,tightened.revision());
    assertEquals(tightened,store.activate(row.sessionId(),identity.serviceActor(),grant(row)),"late writable response cannot relax current restrictions");
    assertEquals(tightened,new MyBatisPreviewSessionStore(mapper,tx).get(identity,row.sessionId()));
    finish(row);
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
