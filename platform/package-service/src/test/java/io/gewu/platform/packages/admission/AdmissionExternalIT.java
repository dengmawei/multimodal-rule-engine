package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.application.AuditProjector;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.*;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.validation.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** 仅操作已授权平台业务表及本次测试的准确对象；不清理历史审计来满足测试前置。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(90)
class AdmissionExternalIT {
  @TempDir static Path temp;
  ExternalEnvironment env;
  AdmissionService service;
  TestIdentityRealm.Authentication auth;
  final Scope scope = new Scope("t02-test-tenant-a", "t02-test-org-a1");
  final byte[] bytes =
      "T02 real durable admission fixture; not an installed operator"
          .getBytes(StandardCharsets.UTF_8);
  Path configuration;

  @BeforeAll
  void prepare() throws Exception {
    configuration =
        Path.of(
            Objects.requireNonNull(
                System.getProperty("t02.connections"), "explicit external configuration required"));
    env = new ExternalEnvironment(configuration);
    try (var c = env.ds.getConnection()) {
      assertEquals("gewu_it", c.getCatalog());
      assertEquals(8, c.getMetaData().getDatabaseMajorVersion());
      // Read-only preflight through metadata, no broad DDL/DML or database creation.
      var allowed = Set.of("package_upload", "package_material_reference", "package_operation_audit");
      try (var tables =
          c.getMetaData().getTables(c.getCatalog(), null, "wp01_t02_%", new String[] {"TABLE"})) {
        while (tables.next())
          assertTrue(
              allowed.contains(tables.getString("TABLE_NAME")),
              "unexpected T02 table; stop for inspection");
      }
      var runner = new ScriptRunner(c);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      try (var in =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V001__wp01_t02.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(in);
      }
      try (var columns =
          c.getMetaData().getColumns(c.getCatalog(), null, "package_material_reference", "holder_id")) {
        if (!columns.next())
          try (var in =
              new InputStreamReader(
                  getClass().getResourceAsStream("/db/migration/V002__wp01_t02_use_holder.sql"),
                  StandardCharsets.UTF_8)) {
            runner.runScript(in);
          }
      }
      try (var statement =
          c.prepareStatement(
              "SELECT ENGINE,TABLE_COLLATION FROM information_schema.TABLES WHERE TABLE_SCHEMA=?"
                  + " AND TABLE_NAME IN (?,?,?)")) {
        statement.setString(1, "gewu_it");
        statement.setString(2, "package_upload");
        statement.setString(3, "package_material_reference");
        statement.setString(4, "package_operation_audit");
        try (var table = statement.executeQuery()) {
          int count = 0;
          while (table.next()) {
            assertEquals("InnoDB", table.getString(1));
            assertEquals("utf8mb4_0900_bin", table.getString(2));
            count++;
          }
          assertEquals(3, count);
        }
      }
      System.out.println(
          "T02_REAL_DB: authorized catalog; MySQL "
              + c.getMetaData().getDatabaseProductVersion()
              + "; platform DDL only");
    }
    var realm =
        new TestIdentityRealm(
            List.of(
                new TestIdentityRealm.Account(
                    "t02-test-uploader",
                    false,
                    TestIdentityRealm.hash("external-fixture-token-32-characters-long"),
                    Instant.now().plusSeconds(3600),
                    Map.of(scope, Set.of(Permission.UPLOAD, Permission.READ, Permission.MANAGE)))));
    auth =
        realm.authenticate("Bearer external-fixture-token-32-characters-long", null, Instant.now());
    service = new AdmissionService(env.store, env.objects, temp, Clock.systemUTC());
  }

  @AfterAll
  void close() throws Exception {
    if (env != null) env.close();
  }

  UploadRequest request(String id, PackageDigest digest, Long size) {
    return new UploadRequest(
        new RequestIdentity(
            new Identity(scope.spaceId()),
            new Identity(auth.actorId()),
            "PACKAGE_UPLOAD",
            new Identity(id)),
        digest,
        size);
  }

  String begin() {
    return service
        .begin(auth, request(UUID.randomUUID().toString(), null, null))
        .operationId()
        .value();
  }

  @Test
  void realAdmissionReadOrgIsolationIdempotenceAndProtection() throws Exception {
    String requestId = UUID.randomUUID().toString();
    var r = request(requestId, PackageDigest.ofBytes(bytes), (long) bytes.length);
    var a = service.begin(auth, r);
    assertEquals(a, service.begin(auth, r));
    String id = a.operationId().value();
    assertEquals(
        "REQUEST_CONFLICT",
        assertThrows(
                AdmissionException.class, () -> service.begin(auth, request(requestId, null, null)))
            .code());
    assertEquals(
        OperationStatus.SUCCEEDED,
        service.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes)).status());
    assertEquals(
        OperationStatus.SUCCEEDED,
        service.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes)).status());
    var snapshot = service.query(auth, scope.spaceId(), id);
    assertNull(snapshot.packageState());
    assertNull(snapshot.catalogGeneration());
    try (var material = service.material(auth, scope.spaceId(), id).source().open()) {
      assertArrayEquals(bytes, material.readAllBytes());
      assertEquals(1, env.mapper.uses(scope, id));
      assertEquals(
          "RESPONSIBILITY_ACTIVE",
          assertThrows(AdmissionException.class, () -> service.cleanup(auth, scope.spaceId(), id))
              .code());
    }
    assertEquals(0, env.mapper.uses(scope, id));
    assertThrows(
        AdmissionException.class,
        () -> env.store.get(new Scope(scope.tenantId(), "other-org"), id));
    assertThrows(
        AdmissionException.class,
        () -> env.store.get(new Scope("other-tenant", scope.orgId()), id));
    assertEquals(
        "CONTENT_MISMATCH",
        assertThrows(
                AdmissionException.class,
                () ->
                    service.receive(
                        auth, scope.spaceId(), id, new ByteArrayInputStream(new byte[] {7})))
            .code());
    assertEquals(OperationStatus.SUCCEEDED, service.query(auth, scope.spaceId(), id).status());
  }

  @Test
  void concurrentSameRequestCreatesOneResponsibility() throws Exception {
    var r = request(UUID.randomUUID().toString(), null, null);
    var executor = Executors.newFixedThreadPool(4);
    try {
      var work = new ArrayList<Callable<String>>();
      for (int i = 0; i < 8; i++) work.add(() -> service.begin(auth, r).operationId().value());
      var ids = new HashSet<String>();
      for (var future : executor.invokeAll(work)) ids.add(future.get());
      assertEquals(1, ids.size());
      String id = ids.iterator().next();
      service.cancel(auth, scope.spaceId(), id);
      service.cleanup(auth, scope.spaceId(), id);
      assertEquals(Admission.CLEANED, env.store.get(scope, id).phase());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void objectAdapterCannotOverwriteAnExistingAttempt() throws Exception {
    String key = scope.spaceId() + "/" + UUID.randomUUID() + "/" + UUID.randomUUID() + ".zip";
    Path file = temp.resolve("conditional.bin");
    Files.write(file, bytes);
    var receipt = env.objects.put(key, file, bytes.length, PackageDigest.ofBytes(bytes).value());
    try {
      Files.write(file, new byte[] {8});
      assertThrows(
          IOException.class,
          () -> env.objects.put(key, file, 1, PackageDigest.ofBytes(new byte[] {8}).value()));
      try (var stored = env.objects.open(key, receipt.versionId())) {
        assertArrayEquals(bytes, stored.stream().readAllBytes());
      }
    } finally {
      env.objects.delete(key, receipt.versionId());
    }
  }

  @Test
  void auditIntentFailureRollsBackAdmissionWithoutObjects() {
    AdmissionMapper broken =
        mock(
            AdmissionMapper.class,
            withSettings()
                .defaultAnswer(
                    invocation -> {
                      try {
                        return invocation.getMethod().invoke(env.mapper, invocation.getArguments());
                      } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                      }
                    }));
    doThrow(new IllegalStateException("INJECTED_AUDIT_FAILURE")).when(broken).audit(any());
    var brokenStore = new MyBatisAdmissionStore(broken, env.tx);
    String op = UUID.randomUUID().toString();
    var a =
        new Admission(
            op,
            UUID.randomUUID().toString(),
            scope.tenantId(),
            scope.orgId(),
            scope.spaceId(),
            auth.actorId(),
            "PACKAGE_UPLOAD",
            UUID.randomUUID().toString(),
            null,
            null,
            Admission.AWAITING,
            null,
            null,
            null,
            null,
            null,
            null,
            0,
            null);
    assertThrows(IllegalStateException.class, () -> brokenStore.begin(a, null));
    assertNull(env.mapper.find(scope, op));
  }

  @Test
  void objectWrittenThenDatabaseFailureIsRecoveredFromOriginalAttempt() throws Exception {
    String id = begin();
    AdmissionStore broken =
        mock(
            AdmissionStore.class,
            withSettings()
                .defaultAnswer(
                    invocation -> {
                      try {
                        return invocation.getMethod().invoke(env.store, invocation.getArguments());
                      } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                      }
                    }));
    doThrow(new IllegalStateException("INJECTED_DATABASE_UNAVAILABLE"))
        .when(broken)
        .ready(any(), any(), any(), any(), any(), any());
    var interrupted = new AdmissionService(broken, env.objects, temp, Clock.systemUTC());
    assertThrows(
        IllegalStateException.class,
        () -> interrupted.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes)));
    var before = env.store.get(scope, id);
    assertEquals(Admission.STORING, before.phase());
    assertEquals(OperationStatus.SUCCEEDED, service.reconcile(auth, scope.spaceId(), id).status());
    assertEquals(before.objectKey(), env.store.get(scope, id).objectKey());
    try (var in = service.material(auth, scope.spaceId(), id).source().open()) {
      assertArrayEquals(bytes, in.readAllBytes());
    }
  }

  @Test
  void databaseCommitWithLostResponseQueriesOriginalFact() throws Exception {
    String id = begin();
    AdmissionStore lost =
        mock(
            AdmissionStore.class,
            withSettings()
                .defaultAnswer(
                    invocation -> {
                      try {
                        var result =
                            invocation.getMethod().invoke(env.store, invocation.getArguments());
                        if (invocation.getMethod().getName().equals("ready"))
                          throw new IllegalStateException("INJECTED_RESPONSE_LOSS");
                        return result;
                      } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                      }
                    }));
    assertThrows(
        IllegalStateException.class,
        () ->
            new AdmissionService(lost, env.objects, temp, Clock.systemUTC())
                .receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes)));
    assertEquals(OperationStatus.SUCCEEDED, service.query(auth, scope.spaceId(), id).status());
  }

  @Test
  void interruptedAndWrongSizeNeverCreateCompleteMaterial() throws Exception {
    String id =
        service
            .begin(auth, request(UUID.randomUUID().toString(), null, 100L))
            .operationId()
            .value();
    assertThrows(
        AdmissionException.class,
        () -> service.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes)));
    assertEquals(Admission.FAILED, env.store.get(scope, id).phase());
    assertNull(env.store.get(scope, id).objectKey());
    service.cleanup(auth, scope.spaceId(), id);
    String interrupted = begin();
    assertThrows(
        AdmissionException.class,
        () ->
            service.receive(
                auth,
                scope.spaceId(),
                interrupted,
                new InputStream() {
                  public int read() throws IOException {
                    throw new IOException("interrupted");
                  }
                }));
    assertEquals(Admission.FAILED, env.store.get(scope, interrupted).phase());
    service.cleanup(auth, scope.spaceId(), interrupted);
  }

  @Test
  void missingObjectDoesNotAuthorizeDiscardOrSecondWriter() {
    String id = begin(),
        attempt = UUID.randomUUID().toString(),
        key = scope.spaceId() + "/" + id + "/" + attempt + ".zip";
    env.store.claim(
        scope,
        id,
        PackageDigest.ofBytes(bytes).value(),
        bytes.length,
        attempt,
        key,
        AuditActor.user(auth.actorId()));
    assertEquals(OperationStatus.RUNNING, service.reconcile(auth, scope.spaceId(), id).status());
    assertThrows(AdmissionException.class, () -> service.cleanup(auth, scope.spaceId(), id));
    assertThrows(AdmissionException.class, () -> service.cancel(auth, scope.spaceId(), id));
  }

  @Test
  void auditProjectionOutageDoesNotUndoAdmission() throws Exception {
    String id = begin();
    var own = ownPendingAudit(id);
    assertFalse(own.isEmpty());
    // Exercise the real outbox dispatcher; failing sink is explicitly a test double.
    AdmissionStore scoped =
        mock(
            AdmissionStore.class,
            withSettings()
                .defaultAnswer(
                    invocation -> {
                      try {
                        return invocation.getMethod().invoke(env.store, invocation.getArguments());
                      } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                      }
                    }));
    doAnswer(
            i ->
                ownPendingAudit(id).stream().limit(i.<Integer>getArgument(0)).toList())
        .when(scoped)
        .pendingAudit(anyInt());
    var projector = new AuditProjector(scoped);
    var failed =
        projector.deliver(
            1000,
            e -> {
              throw new IOException("simulated projection unavailable");
            });
    assertTrue(failed.pendingFailures() > 0);
    assertEquals(0, failed.acknowledged());
    assertEquals(OperationStatus.ACCEPTED, service.query(auth, scope.spaceId(), id).status());
    assertFalse(ownPendingAudit(id).isEmpty());
    var captured = new HashSet<String>();
    var delivered = projector.deliver(1000, e -> captured.add(e.eventId()));
    assertTrue(delivered.acknowledged() > 0);
    assertEquals(0, delivered.pendingFailures());
    assertTrue(captured.contains(own.get(0).eventId()));
    assertEquals(own.stream().map(AdmissionStore.AuditEvent::eventId).collect(java.util.stream.Collectors.toSet()),captured);
    assertTrue(ownPendingAudit(id).isEmpty());
    service.cancel(auth, scope.spaceId(), id);
    service.cleanup(auth, scope.spaceId(), id);
  }

  @Test
  void realProcessLossAfterObjectWriteCanBeReconciled() throws Exception {
    Path result = temp.resolve("crash-operation.txt"), log = temp.resolve("crash-probe.log");
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-cp",
                System.getProperty(
                    "surefire.test.class.path", System.getProperty("java.class.path")),
                AdmissionCrashProbe.class.getName(),
                configuration.toString(),
                result.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    if (!process.waitFor(50, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      fail("crash probe timed out");
    }
    assertEquals(
        17, process.exitValue(), "probe must reach post-object/pre-confirmation crash point");
    String id = Files.readString(result).trim();
    assertEquals(Admission.STORING, env.store.get(scope, id).phase());
    assertEquals(OperationStatus.SUCCEEDED, service.reconcile(auth, scope.spaceId(), id).status());
  }

  @Test
  void competingUploadsHaveOnlyOneDatabaseAuthorizedObjectWriter() throws Exception {
    String id = begin();
    ObjectStore counted = spy(env.objects);
    var parallel = new AdmissionService(env.store, counted, temp, Clock.systemUTC());
    var executor = Executors.newFixedThreadPool(4);
    try {
      var jobs = new ArrayList<Callable<OperationSnapshot>>();
      for (int i = 0; i < 4; i++)
        jobs.add(
            () -> parallel.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes)));
      for (var result : executor.invokeAll(jobs))
        assertNotEquals(OperationStatus.FAILED, result.get().status());
      verify(counted, times(1)).put(anyString(), any(), anyLong(), anyString());
      assertEquals(OperationStatus.SUCCEEDED, service.query(auth, scope.spaceId(), id).status());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void stableMaterialUseCanBeQueriedRetriedAndReleasedIdempotently() throws Exception {
    String id = begin();
    service.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(bytes));
    String use = UUID.randomUUID().toString();
    var actor = AuditActor.user(auth.actorId());
    assertEquals(
        use, env.store.acquire(scope, id, use, "test-reader-instance", "STATIC_VALIDATION", actor));
    assertEquals(
        use, env.store.acquire(scope, id, use, "test-reader-instance", "STATIC_VALIDATION", actor));
    var uses = env.store.activeUses(scope, id);
    assertEquals(1, uses.size());
    assertEquals("test-reader-instance", uses.get(0).holderId());
    assertThrows(
        AdmissionException.class,
        () -> env.store.acquire(scope, id, use, "different-holder", "STATIC_VALIDATION", actor));
    env.store.release(scope, id, use, actor);
    env.store.release(scope, id, use, actor);
    assertTrue(env.store.activeUses(scope, id).isEmpty());
    assertThrows(
        AdmissionException.class,
        () ->
            env.store.acquire(scope, id, use, "test-reader-instance", "STATIC_VALIDATION", actor));
  }

  @Test
  void realProtectedMaterialIsConsumedByTheExistingStaticValidator() throws Exception {
    String id = begin();
    byte[] valid = T02PackageFixture.valid();
    service.receive(auth, scope.spaceId(), id, new ByteArrayInputStream(valid));
    var result =
        new StaticPackageValidator(ValidationProfile.defaults())
            .validate(
                service.material(auth, scope.spaceId(), id),
                new ValidationContext(
                    new Identity("t02-static-" + UUID.randomUUID()), temp, () -> false));
    assertTrue(
        result.report().checks().stream()
            .anyMatch(c -> c.checkId().equals("integrity") && c.status() == CheckStatus.PASS));
    assertTrue(result.report().checks().stream().noneMatch(c -> c.status() == CheckStatus.FAIL));
    assertTrue(env.store.activeUses(scope, id).isEmpty());
    assertNull(service.query(auth, scope.spaceId(), id).packageState());
  }

  @Test
  void delegatedMutationsKeepBothVerifiedActors() throws Exception {
    var proxy =
        new TestIdentityRealm.Account(
            "t02-test-proxy",
            true,
            TestIdentityRealm.hash("delegated-service-token-32-characters-long"),
            Instant.now().plusSeconds(3600),
            Map.of(scope, Set.of(Permission.DELEGATE)));
    var realm = new TestIdentityRealm(List.of(auth.user(), proxy));
    var delegated =
        realm.authenticate(
            "Bearer external-fixture-token-32-characters-long",
            "Bearer delegated-service-token-32-characters-long",
            Instant.now());
    String id =
        service
            .begin(delegated, request(UUID.randomUUID().toString(), null, null))
            .operationId()
            .value();
    service.receive(delegated, scope.spaceId(), id, new ByteArrayInputStream(bytes));
    try (var in = service.material(delegated, scope.spaceId(), id).source().open()) {
      assertArrayEquals(bytes, in.readAllBytes());
    }
    var own = ownPendingAudit(id);
    assertEquals(5, own.size());
    assertTrue(
        own.stream()
            .allMatch(
                e ->
                    e.actorId().equals(auth.actorId())
                        && e.serviceActor().equals("t02-test-proxy")));
  }

  /** 测试范围内的真实持久审计查询。不能将全局有界投影队列当成本次操作的完整审计。 */
  private List<AdmissionStore.AuditEvent> ownPendingAudit(String operation) throws Exception {
    var result=new ArrayList<AdmissionStore.AuditEvent>();
    try(var connection=env.ds.getConnection()){
      connection.setReadOnly(true);
      try(var query=connection.prepareStatement("SELECT event_id,tenant_id,org_id,operation_id,actor_id,service_actor,event_type,detail FROM package_operation_audit WHERE tenant_id=? AND org_id=? AND operation_id=? AND projected=FALSE ORDER BY created_at,event_id")){
        query.setString(1,scope.tenantId());query.setString(2,scope.orgId());query.setString(3,operation);
        try(var rows=query.executeQuery()){while(rows.next())result.add(new AdmissionStore.AuditEvent(rows.getString(1),rows.getString(2),rows.getString(3),rows.getString(4),rows.getString(5),rows.getString(6),rows.getString(7),rows.getString(8)));}
      }
    }
    return result;
  }
}
