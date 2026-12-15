package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.preview.domain.*;
import io.gewu.platform.packages.preview.persistence.*;
import io.gewu.platform.packages.preview.application.PreviewResourceReader;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.ProcessSupervisor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;

/** Real catalog and MySQL transactions. No mocked publication or fabricated material acceptance. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(90)
class PreviewGrantExternalIT {
  @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) static Path temp;
  ExternalEnvironment env;
  InstallationMapper installations;
  MyBatisInstallationStore catalog;
  PreviewGrantMapper mapper;
  MyBatisPreviewGrantStore store;
  Installation installed, noPreview;
  final Scope scope = new Scope("t06-test-tenant", "preview-" + id());
  final AuditActor actor = new AuditActor("t06-user", "t06-workbench");
  final String tokenHash = PackageDigest.ofBytes("test-resource-credential".getBytes(StandardCharsets.UTF_8)).value();
  final List<String> grants = new ArrayList<>();

  @BeforeAll void prepare() throws Exception {
    env = new ExternalEnvironment(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try (var connection = env.ds.getConnection()) {
      var runner = new ScriptRunner(connection);
      runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      for (String migration : List.of("V010__wp01_t06_preview.sql", "V011__wp01_t06_preview_gate.sql", "V013__package_validation_inventory.sql")) {
        try (var script = new InputStreamReader(getClass().getResourceAsStream(
            "/db/migration/" + migration), StandardCharsets.UTF_8)) { runner.runScript(script); }
      }
    }
    var sessions = new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    installations = sessions.getMapper(InstallationMapper.class);
    catalog = new MyBatisInstallationStore(installations, env.mapper, env.tx);
    mapper = sessions.getMapper(PreviewGrantMapper.class);
    store = new MyBatisPreviewGrantStore(mapper, installations, env.mapper, env.tx, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    installed = install(true);
    noPreview = install(false);
  }

  @AfterAll void close() throws Exception {
    if (env == null) return;
    try {
      var facts = new ArrayList<Map<String,Object>>();
      for (String id : grants) {
        var row = store.get(scope, id);
        facts.add(Map.of("grant", row, "sourceUses", env.store.activeUses(scope, row.sourceOperationId())));
      }
      Files.writeString(Path.of("target/t06-grant-evidence.json"),
          tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(facts));
    } finally { env.close(); }
  }

  @Test void acceptedRequestCanBeQueriedAndRetriedWithoutRenewal() {
    var request = request(installed);
    var first = open(request, 1000, 5000);
    assertTrue(first.readOnly());
    assertEquals(first, store.byRequest(scope, actor, request.requestId()));
    assertEquals(first, open(request, 2000, 9000));
    assertEquals(1, uses(first, "PAGE_PREVIEW"));
    var changed = new PreviewGrantStore.Open(request.grantId(), request.requestId(), id(),
        request.pageInstanceId(), request.digest(), request.catalogGeneration());
    error("REQUEST_CONFLICT", () -> open(changed, 2000, 9000));
    store.revoke(scope, first.grantId(), actor);
    store.release(scope, first.grantId(), actor);
    assertEquals("RELEASED", open(request, 6000, 9000).state());
    assertEquals(0, uses(first, "PAGE_PREVIEW"));
  }

  @Test void durableCloseBeforeOpenPreventsDelayedAdmissionWithoutInventingAReference() {
    var request = request(installed);
    store.requestClose(scope, actor.serviceActor(), request.grantId());
    store.requestClose(scope, actor.serviceActor(), request.grantId());
    error("PREVIEW_CLOSED", () -> open(request, 1000, 5000));
    assertNull(store.byRequest(scope, actor, request.requestId()));
  }

  @Test void committedCloseIntentBlocksReadsEvenBeforeReleaseStepRuns() {
    var row = open(request(installed), 1000, 5000);
    store.requestClose(scope, actor.serviceActor(), row.grantId());
    assertEquals("ACTIVE", store.get(scope, row.grantId()).state());
    error("PREVIEW_CLOSED", () -> store.beginRead(scope, row.grantId(), id(), tokenHash, owner(), 2000));
    assertEquals(1, uses(row, "PAGE_PREVIEW"));
    store.revoke(scope, row.grantId(), actor); store.release(scope, row.grantId(), actor);
  }

  @Test void foreignServiceCannotCloseExistingGrantAndAuditFailureCannotCreateCloseIntent() {
    var row = open(request(installed), 1000, 5000);
    error("PREVIEW_HOLDER_MISMATCH", () -> store.requestClose(scope, "foreign-service", row.grantId()));
    var audited = spy(env.mapper);
    doThrow(new IllegalStateException("injected close audit failure")).when(audited).audit(any());
    var broken = new MyBatisPreviewGrantStore(mapper, installations, audited, env.tx, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    assertThrows(IllegalStateException.class, () -> broken.requestClose(scope, actor.serviceActor(), row.grantId()));
    var read = store.beginRead(scope, row.grantId(), id(), tokenHash, owner(), 2000);
    store.endRead(scope, row.grantId(), read.readId(), owner());
    store.revoke(scope, row.grantId(), actor); store.release(scope, row.grantId(), actor);
  }

  @Test void actualReadingProcessMustEndBeforeLocalRecoveryReleasesItsUse() throws Exception {
    var row = open(request(installed), 1000, 5000);
    String readId = id();
    Path signal = temp.resolve("read-ready-" + id());
    var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
        "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
        PreviewReadProcess.class.getName(), System.getProperty("t02.connections"), scope.tenantId(), scope.orgId(),
        row.grantId(), readId, tokenHash, owner().hostFingerprint(), signal.toString())
        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    try {
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (!Files.exists(signal) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(25);
      assertTrue(Files.exists(signal), "child must open the actual protected source before crash injection");
      store.requestClose(scope, actor.serviceActor(), row.grantId());
      store.revoke(scope, row.grantId(), actor);
      var reader = reader(store, env.objects);
      reader.recoverClosedReads(scope, row.grantId());
      assertEquals("READING", store.read(scope, row.grantId(), readId).state());
      error("RESOURCE_READ_ACTIVE", () -> store.release(scope, row.grantId(), actor));
      child.destroyForcibly();
      assertTrue(child.waitFor(15, java.util.concurrent.TimeUnit.SECONDS));
      reader.recoverClosedReads(scope, row.grantId());
      assertEquals("ENDED", store.read(scope, row.grantId(), readId).state());
      store.release(scope, row.grantId(), actor);
    } finally {
      if (child.isAlive()) { child.destroyForcibly(); child.waitFor(15, java.util.concurrent.TimeUnit.SECONDS); }
    }
  }

  @Test void missingPreviewProfileStaleGenerationAndWrongSpaceCannotAcquire() {
    error("PREVIEW_PROFILE_REQUIRED", () -> open(request(noPreview), 1000, 5000));
    var original = request(installed);
    var stale = new PreviewGrantStore.Open(original.grantId(), original.requestId(), original.sessionId(),
        original.pageInstanceId(), original.digest(), original.catalogGeneration() + 1);
    error("CATALOG_GENERATION_CONFLICT", () -> open(stale, 1000, 5000));
    error("CATALOG_NOT_FOUND", () -> store.open(new Scope(scope.tenantId(), "other"), actor,
        original, tokenHash, true, 5000, 1000));
    assertNull(store.byRequest(scope, actor, original.requestId()));
  }

  @Test void revokeBlocksNewReadsButCannotReleaseAnActualRead() {
    var row = open(request(installed), 1000, 5000);
    var owner = owner();
    var read = store.beginRead(scope, row.grantId(), id(), tokenHash, owner, 2000);
    store.revoke(scope, row.grantId(), actor);
    error("PREVIEW_NOT_ACTIVE", () -> store.beginRead(scope, row.grantId(), id(), tokenHash, owner, 2001));
    error("RESOURCE_READ_ACTIVE", () -> store.release(scope, row.grantId(), actor));
    assertEquals(1, uses(row, "RESOURCE_READ"));
    assertEquals(1, uses(row, "PAGE_PREVIEW"));
    store.endRead(scope, row.grantId(), read.readId(), owner);
    store.endRead(scope, row.grantId(), read.readId(), owner);
    store.release(scope, row.grantId(), actor);
    store.release(scope, row.grantId(), actor);
    assertEquals("RELEASED", store.get(scope, row.grantId()).state());
    assertEquals(0, uses(row, "RESOURCE_READ"));
    assertEquals(0, uses(row, "PAGE_PREVIEW"));
  }

  @Test void expiryAndWrongCredentialNeverProveReadCompletion() {
    var row = open(request(installed), 1000, 5000);
    var owner = owner();
    error("RESOURCE_CREDENTIAL_INVALID", () -> store.beginRead(scope, row.grantId(), id(),
        PackageDigest.ofBytes(new byte[]{1}).value(), owner, 2000));
    var read = store.beginRead(scope, row.grantId(), id(), tokenHash, owner, 4999);
    error("PREVIEW_EXPIRED", () -> store.beginRead(scope, row.grantId(), id(), tokenHash, owner, 5000));
    error("PREVIEW_NOT_REVOKED", () -> store.release(scope, row.grantId(), actor));
    store.revoke(scope, row.grantId(), actor);
    error("RESOURCE_READ_ACTIVE", () -> store.release(scope, row.grantId(), actor));
    error("READ_OWNER_CONFLICT", () -> store.endRead(scope, row.grantId(), read.readId(),
        new PreviewRead.Owner(PackageDigest.ofBytes(new byte[]{2}).value(), owner.processId(), owner.processStart())));
    store.endRead(scope, row.grantId(), read.readId(), owner);
    store.release(scope, row.grantId(), actor);
  }

  @Test void auditFailureRollsBackGrantAndMaterialUse() {
    var audited = spy(env.mapper);
    doThrow(new IllegalStateException("injected audit unavailable")).when(audited).audit(any());
    var broken = new MyBatisPreviewGrantStore(mapper, installations, audited, env.tx, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    var request = request(installed);
    int before = env.store.activeUses(scope, installed.sourceOperationId()).size();
    assertThrows(IllegalStateException.class, () -> broken.open(scope, actor, request, tokenHash, true, 5000, 1000));
    assertNull(store.byRequest(scope, actor, request.requestId()));
    assertEquals(before, env.store.activeUses(scope, installed.sourceOperationId()).size());
  }

  @Test void otherActorOrServiceCannotRevokeOriginalResponsibility() {
    var row = open(request(installed), 1000, 5000);
    error("PREVIEW_HOLDER_MISMATCH", () -> store.revoke(scope, row.grantId(), new AuditActor(actor.actorId(), "other-service")));
    error("PREVIEW_HOLDER_MISMATCH", () -> store.revoke(scope, row.grantId(), new AuditActor("other-user", actor.serviceActor())));
    error("PREVIEW_NOT_FOUND", () -> store.get(new Scope(scope.tenantId(), "other"), row.grantId()));
    store.revoke(scope, row.grantId(), actor);
    store.release(scope, row.grantId(), actor);
  }

  @Test void realFrontendReadClosesOriginalAndRejectsRevokedOrBackendAccess() throws Exception {
    var row = open(request(installed), 1000, 5000);
    var reader = reader(store, env.objects);
    var resource = reader.read(scope, row.grantId(), tokenHash, "frontend/index.html", 2000);
    assertTrue(new String(resource.bytes(), StandardCharsets.UTF_8).contains("Configuration"));
    assertEquals(PackageDigest.ofBytes(resource.bytes()), resource.digest());
    assertEquals(0, uses(row, "RESOURCE_READ"));
    for (String path : List.of("backend/operator.jar", "frontend/../manifest.json", "frontend/%252e%252e/x",
        "frontend\\index.html", "/frontend/index.html", "frontend/index.html?x=1"))
      error("RESOURCE_PATH_INVALID", () -> reader.read(scope, row.grantId(), tokenHash, path, 2000));
    error("RESOURCE_NOT_FOUND", () -> reader.read(scope, row.grantId(), tokenHash, "frontend/missing.js", 2000));
    assertEquals(0, uses(row, "RESOURCE_READ"));
    store.revoke(scope, row.grantId(), actor);
    error("PREVIEW_NOT_ACTIVE", () -> reader.read(scope, row.grantId(), tokenHash, "frontend/index.html", 2001));
    store.release(scope, row.grantId(), actor);
  }

  @Test void changedOriginalBytesAreRejectedAndReadIsReleasedAfterClose() throws Exception {
    var row = open(request(installed), 1000, 5000);
    var source = env.store.get(scope, installed.sourceOperationId());
    var wrong = spy(env.objects);
    // This negative adapter returns actual wrong bytes, not successful validation facts.
    doReturn(new ObjectStore.Stored(new ByteArrayInputStream(new byte[]{1,2,3}),
        source.byteSize(), source.versionId(), source.etag())).when(wrong).open(any(), any());
    error("RESOURCE_MATERIAL_CHANGED", () -> reader(store, wrong)
        .read(scope, row.grantId(), tokenHash, "frontend/index.html", 2000));
    assertEquals(0, uses(row, "RESOURCE_READ"));
    store.revoke(scope, row.grantId(), actor); store.release(scope, row.grantId(), actor);
  }

  @Test void failedActualStreamCloseRetainsReadUntilPositiveCloseEvidence() throws Exception {
    var row = open(request(installed), 1000, 5000);
    var source = env.store.get(scope, installed.sourceOperationId());
    var actual = env.objects.open(source.objectKey(), source.versionId());
    var failClose = new FilterInputStream(actual.stream()) {
      boolean first = true;
      @Override public void close() throws IOException {
        if (first) { first = false; throw new IOException("injected close failure before closing"); }
        super.close();
      }
    };
    var wrapped = spy(env.objects);
    doReturn(new ObjectStore.Stored(failClose, actual.size(), actual.versionId(), actual.etag()))
        .when(wrapped).open(any(), any());
    var observed = spy(mapper);
    var measured = new MyBatisPreviewGrantStore(observed, installations, env.mapper, env.tx, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    var actualReader = reader(measured, wrapped);
    try {
      assertThrows(IOException.class, () -> actualReader
          .read(scope, row.grantId(), tokenHash, "frontend/index.html", 2000));
      var captured = org.mockito.ArgumentCaptor.forClass(PreviewRead.class);
      verify(observed).insertRead(eq(scope), captured.capture());
      var read = captured.getValue();
      assertEquals("READING", store.read(scope, row.grantId(), read.readId()).state());
      store.revoke(scope, row.grantId(), actor);
      actualReader.recoverClosedReads(scope, row.grantId());
      error("RESOURCE_READ_ACTIVE", () -> store.release(scope, row.grantId(), actor));
      failClose.close(); // Actual original stream is now closed; only then acknowledge completion.
      store.endRead(scope, row.grantId(), read.readId(), owner());
      store.release(scope, row.grantId(), actor);
    } finally { actual.close(); }
  }

  @Test void releaseUsesCurrentReadResponsibilityRatherThanEarlierTransactionSnapshot() throws Exception {
    var row = open(request(installed), 1000, 5000);
    var snapshotRead = new java.util.concurrent.CountDownLatch(1);
    var continueRelease = new java.util.concurrent.CountDownLatch(1);
    var observed = spy(mapper);
    var once = new java.util.concurrent.atomic.AtomicBoolean();
    doAnswer(call -> {
      var value = call.callRealMethod();
      if (once.compareAndSet(false, true)) {
        snapshotRead.countDown();
        assertTrue(continueRelease.await(10, java.util.concurrent.TimeUnit.SECONDS));
      }
      return value;
    }).when(observed).find(scope, row.grantId());
    var competing = new MyBatisPreviewGrantStore(observed, installations, env.mapper, env.tx, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      var release = executor.submit(() -> competing.release(scope, row.grantId(), actor));
      assertTrue(snapshotRead.await(10, java.util.concurrent.TimeUnit.SECONDS));
      var read = store.beginRead(scope, row.grantId(), id(), tokenHash, owner(), 2000);
      store.revoke(scope, row.grantId(), actor);
      continueRelease.countDown();
      var failure = assertThrows(java.util.concurrent.ExecutionException.class,
          () -> release.get(10, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals("RESOURCE_READ_ACTIVE", ((AdmissionException) failure.getCause()).code());
      store.endRead(scope, row.grantId(), read.readId(), owner());
      store.release(scope, row.grantId(), actor);
    } finally { continueRelease.countDown(); executor.shutdownNow(); }
  }

  PreviewResourceReader reader(PreviewGrantStore grants, ObjectStore objects) {
    return new PreviewResourceReader(grants, env.store, catalog, objects, temp,
        ValidationProfile.defaults(), owner(), 8 * 1024 * 1024, 2);
  }

  @Test void liveReaderRecoversUnknownBeginAndFailedEndWithoutClosingAnUnclosedStream() throws Exception {
    for (boolean failBegin : List.of(true, false)) {
      var row = open(request(installed), 1000, 5000);
      var once = new java.util.concurrent.atomic.AtomicBoolean();
      var audited = spy(env.mapper);
      if (!failBegin) doAnswer(call -> {
        AdmissionStore.AuditEvent event = call.getArgument(0);
        if (event.eventType().equals("PREVIEW_READ_ENDED") && once.compareAndSet(false, true))
          throw new IllegalStateException("injected end audit failure rolls back use and read");
        return call.callRealMethod();
      }).when(audited).audit(any());
      var unreliable = spy(new MyBatisPreviewGrantStore(mapper, installations, audited, env.tx,
          Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)));
      if (failBegin) {
        doAnswer(call -> {
          var result = call.callRealMethod();
          if (once.compareAndSet(false, true)) throw new IllegalStateException("injected committed begin response lost");
          return result;
        }).when(unreliable).beginRead(any(), anyString(), anyString(), anyString(), any(), anyLong());
      }
      var objects = spy(env.objects);
      var reader = reader(unreliable, objects);
      try {
        assertThrows(IllegalStateException.class, () -> reader.read(scope, row.grantId(), tokenHash, "frontend/index.html", 2000));
        if (failBegin) verify(objects, never()).open(anyString(), any());
        assertEquals(1, uses(row, "RESOURCE_READ"));
        store.requestClose(scope, actor.serviceActor(), row.grantId());
        store.revoke(scope, row.grantId(), actor);
        reader.recoverClosedReads(scope, row.grantId());
        assertEquals(0, uses(row, "RESOURCE_READ"), "live JVM must finish its proven non-reading responsibility");
        store.release(scope, row.grantId(), actor);
      } finally {
        store.revoke(scope, row.grantId(), actor);
        for (var read : store.pendingReads(scope, row.grantId(), owner().hostFingerprint(), 256))
          store.endRead(scope, row.grantId(), read.readId(), owner());
        store.release(scope, row.grantId(), actor);
      }
    }
  }

  @Test void waitingForMaterialLockCannotAdmitExpiredOpenOrRead() throws Exception {
    for (boolean opening : List.of(true, false)) {
      var request = request(installed);
      long before = System.currentTimeMillis(), expires = before + 1500;
      var live = new MyBatisPreviewGrantStore(mapper, installations, env.mapper, env.tx);
      PreviewGrant row = opening ? null : live.open(scope, actor, request, tokenHash, true, expires, before);
      var entered = new java.util.concurrent.CountDownLatch(1);
      var observed = spy(env.mapper);
      doAnswer(call -> {entered.countDown();return call.callRealMethod();}).when(observed).lock(scope, installed.sourceOperationId());
      var blocked = new MyBatisPreviewGrantStore(mapper, installations, observed, env.tx);
      var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
      try {
        var future = env.tx.execute(status -> {
          env.mapper.lock(scope, installed.sourceOperationId());
          var work = executor.submit(() -> opening
              ? blocked.open(scope, actor, request, tokenHash, true, expires, before)
              : blocked.beginRead(scope, request.grantId(), id(), tokenHash, owner(), before));
          try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(Math.max(1, expires - System.currentTimeMillis() + 30));
          } catch (InterruptedException interrupted) {Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
          return work;
        });
        var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> future.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals("PREVIEW_EXPIRED", ((AdmissionException)failure.getCause()).code());
        if (opening) assertNull(store.byRequest(scope, actor, request.requestId()));
        else assertEquals(0, uses(row, "RESOURCE_READ"));
      } finally {
        executor.shutdownNow();
        var admitted = store.byRequest(scope, actor, request.requestId());
        if (admitted != null) {
          store.revoke(scope, admitted.grantId(), actor);
          for (var read : store.pendingReads(scope, admitted.grantId(), owner().hostFingerprint(), 256))
            store.endRead(scope, admitted.grantId(), read.readId(), owner());
          store.release(scope, admitted.grantId(), actor);
        }
      }
    }
  }

  @Test void schemaPreviewUsesOriginalProtectedMaterialAndReleasesItsRead() throws Exception {
    var row = open(request(installed), 1000, 5000);
    var reader = reader(store, env.objects);
    try {
      var valid = reader.validateConfiguration(scope, row.grantId(), tokenHash, "{\"count\":2}", 2000);
      assertEquals("VALID", valid.status());
      assertEquals(0, uses(row, "RESOURCE_READ"));
      var invalid = reader.validateConfiguration(scope, row.grantId(), tokenHash, "{\"count\":-1}", 2000);
      assertEquals("INVALID", invalid.status());
      assertEquals("/count", invalid.issues().get(0).instancePointer());
      assertEquals(0, uses(row, "RESOURCE_READ"));
      assertThrows(ValidationFailure.class, () -> reader.validateConfiguration(scope, row.grantId(), tokenHash, "{\"count\":1,\"count\":2}", 2000));
      assertEquals(0, uses(row, "RESOURCE_READ"));
      store.requestClose(scope, actor.serviceActor(), row.grantId());
      error("PREVIEW_CLOSED", () -> reader.validateConfiguration(scope, row.grantId(), tokenHash, "{}", 2000));
    } finally {store.revoke(scope, row.grantId(), actor);store.release(scope, row.grantId(), actor);}
  }

  PreviewGrantStore.Open request(Installation row) {
    return new PreviewGrantStore.Open(id(), id(), id(), id(), row.digest(), row.catalogGeneration());
  }
  PreviewGrant open(PreviewGrantStore.Open request, long now, long expires) {
    var row = store.open(scope, actor, request, tokenHash, true, expires, now);
    if (!grants.contains(row.grantId())) grants.add(row.grantId());
    return row;
  }
  long uses(PreviewGrant row, String purpose) {
    return env.store.activeUses(scope, row.sourceOperationId()).stream()
        .filter(u -> u.holderId().equals(row.grantId()) && u.purpose().equals(purpose)).count();
  }
  PreviewRead.Owner owner() {
    return new PreviewRead.Owner(PackageDigest.ofBytes("test-host".getBytes(StandardCharsets.UTF_8)).value(),
        ProcessHandle.current().pid(), ProcessHandle.current().info().startInstant().orElseThrow().toString());
  }
  static void error(String code, org.junit.jupiter.api.function.Executable action) {
    assertEquals(code, assertThrows(AdmissionException.class, action).code());
  }
  static String id() { return UUID.randomUUID().toString(); }

  Installation install(boolean preview) throws Exception {
    byte[] bytes = T05PackageFixture.valid(id());
    if (preview) {
      var out = new ByteArrayOutputStream();
      try (var zip = new ZipOutputStream(out); var in = new ZipInputStream(new ByteArrayInputStream(bytes))) {
        for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
          byte[] content = in.readAllBytes();
          if (entry.getName().equals("manifest.json")) content = new String(content, StandardCharsets.UTF_8)
              .replace("\"mode\":\"iframe\"", "\"mode\":\"iframe\",\"previewContextProfile\":\"PACKAGE_PREVIEW_V1\"")
              .getBytes(StandardCharsets.UTF_8);
          zip.putNextEntry(new ZipEntry(entry.getName())); zip.write(content); zip.closeEntry();
        }
      }
      bytes = out.toByteArray();
    }
    var auth = new TestIdentityRealm.Authentication(new TestIdentityRealm.Account(actor.actorId(), false,
        TestIdentityRealm.hash("t06-isolated-test"), Instant.now().plusSeconds(3600),
        Map.of(scope, Set.of(Permission.UPLOAD, Permission.READ, Permission.MANAGE))), null);
    var admission = new AdmissionService(env.store, env.objects, temp, Clock.systemUTC());
    var accepted = admission.begin(auth, new UploadRequest(new RequestIdentity(new Identity(scope.spaceId()),
        new Identity(actor.actorId()), "PACKAGE_UPLOAD", new Identity(id())), null, null));
    admission.receive(auth, scope.spaceId(), accepted.operationId().value(), new ByteArrayInputStream(bytes));
    var source = env.store.get(scope, accepted.operationId().value());
    var host = new HostWorkspace(Files.createDirectory(temp.resolve(id())), "t06-test-host", "t06-test-workspace");
    try (var coordinator = new InstallationCoordinator(catalog, env.store, env.objects, host,
        ValidationProfile.defaults(), (scope.spaceId() + " " + source.digest()).getBytes(StandardCharsets.UTF_8),
        new ProcessSupervisor(), "t06-test-service", Duration.ofSeconds(10), 2)) {
      var row = catalog.accept(scope, AuditActor.user(actor.actorId()), id(), source.operationId(),
          new PackageDigest(source.digest()), coordinator.binding());
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (System.nanoTime() < deadline) {
        var progress = coordinator.advance(scope, row.operationId());
        if (progress.resourcesReleased()) {
          assertEquals(PackageState.AVAILABLE, progress.row().state()); return progress.row();
        }
        Thread.sleep(25);
      }
      throw new AssertionError("actual installation did not finish");
    }
  }
}
