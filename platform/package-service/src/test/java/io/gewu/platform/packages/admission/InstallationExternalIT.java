package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.*;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.installation.application.RegistrationEvidence;
import io.gewu.platform.packages.installation.application.RejectionEvidence;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;

/** Explicit external integration: real MySQL transactions and real T02 protected MinIO input. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(90)
class InstallationExternalIT {
  @TempDir static Path temp;
  ExternalEnvironment env;
  InstallationMapper mapper;
  MyBatisInstallationStore store;
  AdmissionService admission;
  TestIdentityRealm.Authentication auth;
  final Scope scope = new Scope("t05-test-tenant", "run-" + UUID.randomUUID());
  final AuditActor actor = AuditActor.user("t05-test-installer");
  final List<String> evidenceSources = new ArrayList<>();
  final ValidationBinding binding =
      new ValidationBinding(digest("profile"), digest("sdk"), digest("trust"));

  @BeforeAll
  void prepare() throws Exception {
    env =
        new ExternalEnvironment(
            Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try (var connection = env.ds.getConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      assertEquals(8, connection.getMetaData().getDatabaseMajorVersion());
      var runner = new ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      try (var resource =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V003__wp01_t05_installation.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(resource);
      }
      try (var resource =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V004__wp01_t05_package_binding.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(resource);
      }
      try (var resource =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V005__wp01_t05_resource_index.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(resource);
      }
      try (var resource =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V006__wp01_t05_attempt_history.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(resource);
      }
      try (var resource =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V007__wp01_t05_revalidation.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(resource);
      }
      try (var resource =
          new InputStreamReader(
              getClass().getResourceAsStream("/db/migration/V008__wp01_t05_cancellation.sql"),
              StandardCharsets.UTF_8)) {
        runner.runScript(resource);
      }
    }
    try (var connection = env.ds.getConnection(); var resource = new InputStreamReader(
        getClass().getResourceAsStream("/db/migration/V013__package_validation_inventory.sql"), StandardCharsets.UTF_8)) {
      var runner = new ScriptRunner(connection);
      runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      runner.runScript(resource);
    }
    mapper =
        new SqlSessionTemplate(
                io.gewu.platform.packages.admission.config.AdmissionConfiguration.sessions(env.ds))
            .getMapper(InstallationMapper.class);
    store = new MyBatisInstallationStore(mapper, env.mapper, env.tx);
    auth =
        new TestIdentityRealm.Authentication(
            new TestIdentityRealm.Account(
                actor.actorId(),
                false,
                TestIdentityRealm.hash("explicit-t05-test-token-not-production"),
                Instant.now().plusSeconds(3600),
                Map.of(scope, Set.of(Permission.UPLOAD, Permission.READ, Permission.MANAGE))),
            null);
    admission = new AdmissionService(env.store, env.objects, temp, Clock.systemUTC());
  }

  @AfterAll
  void close() throws Exception {
    if (env != null) {
      try {
        var records = new ArrayList<Map<String, Object>>();
        for (String id : evidenceSources) {
          var source = env.store.get(scope, id);
          var item = new LinkedHashMap<String, Object>();
          item.put("sourceOperationId", source.operationId());
          item.put("uploadId", source.uploadId());
          item.put("digest", source.digest());
          item.put("materialPhase", source.phase());
          item.put("activeUses", env.store.activeUses(scope, id));
          try {
            var catalog = store.catalog(scope, new PackageDigest(source.digest()));
            item.put("catalog", catalog);
            if (catalog.attemptId() != null)
              item.put("attempt", store.attempt(scope, catalog.operationId(), catalog.attemptId()));
            if (catalog.state() == PackageState.AVAILABLE) {
              var inventory = store.inventory(scope, catalog.operationId());
              item.put("inventory", inventory);
              item.put("inventoryDigest", inventory.inventoryDigest());
            }
          } catch (AdmissionException e) {
            if (!e.code().equals("INSTALLATION_NOT_FOUND")) throw e;
            item.put("catalog", "ABSENT");
          }
          records.add(item);
        }
        var evidence =
            Map.of(
                "scope",
                scope,
                "coverage",
                "internal-installation-transactions-not-full-B1",
                "records",
                records);
        Files.createDirectories(Path.of("target"));
        Files.writeString(
            Path.of("target/t05-external-evidence.json"),
            tools.jackson.databind.json.JsonMapper.builder()
                .build()
                .writerWithDefaultPrettyPrinter()
                .writeValueAsString(evidence));
      } finally {
        env.close();
      }
    }
  }

  @Test
  void acceptedInstallationPinsRealMaterialAndRetriesReturnOriginalOperation() throws Exception {
    var source = source("accepted");
    String request = id();
    var first = accept(source, request);
    assertEquals(PackageState.UPLOADED, first.state());
    assertNotEquals(source.operationId(), first.operationId());
    assertEquals(source.uploadId(), first.uploadId());
    assertEquals(first.operationId(), accept(source, request).operationId());
    var uses = env.store.activeUses(scope, source.operationId());
    assertEquals(1, uses.size());
    assertEquals(first.materialUseId(), uses.get(0).useId());
    assertEquals("INSTALL", uses.get(0).purpose());
    assertEquals(
        first,
        new MyBatisInstallationStore(mapper, env.mapper, env.tx).get(scope, first.operationId()));
    assertEquals(
        first.operationId(), store.byRequest(scope, actor.actorId(), request).operationId());
  }

  @Test
  void aRequestCannotSilentlySwitchToOtherSourceOrDigest() throws Exception {
    var a = source("same-bytes");
    var b = source("same-bytes");
    String request = id();
    var first = accept(a, request);
    assertEquals(
        "REQUEST_CONFLICT",
        assertThrows(AdmissionException.class, () -> accept(b, request)).code());
    assertEquals(
        first.operationId(), store.byRequest(scope, actor.actorId(), request).operationId());
    assertEquals(
        "MATERIAL_DIGEST_MISMATCH",
        assertThrows(
                AdmissionException.class,
                () -> store.accept(scope, actor, id(), a.operationId(), digest("wrong"), binding))
            .code());
  }

  @Test
  void aliasesAndConcurrentUploadsConvergeOnOneSpaceDigestResponsibility() throws Exception {
    var a = source("concurrent");
    var b = source("concurrent");
    var pool = Executors.newFixedThreadPool(4);
    try {
      var work = new ArrayList<Callable<Installation>>();
      for (int i = 0; i < 8; i++) {
        var source = i % 2 == 0 ? a : b;
        String request = id();
        work.add(() -> accept(source, request));
      }
      var result = new HashSet<String>();
      for (var future : pool.invokeAll(work)) result.add(future.get().operationId());
      assertEquals(1, result.size());
      assertEquals(
          1,
          env.store.activeUses(scope, a.operationId()).size()
              + env.store.activeUses(scope, b.operationId()).size());
      assertEquals(
          result.iterator().next(),
          store.catalog(scope, new PackageDigest(a.digest())).operationId());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void auditFailureRollsBackCatalogAliasAndMaterialUseTogether() throws Exception {
    var source = source("audit");
    String request = id();
    var failing = spy(env.mapper);
    doThrow(new IllegalStateException("injected audit persistence failure"))
        .when(failing)
        .audit(argThat(e -> e.eventType().equals("INSTALL_ACCEPTED")));
    var faulty = new MyBatisInstallationStore(mapper, failing, env.tx);
    assertThrows(
        IllegalStateException.class,
        () ->
            faulty.accept(
                scope,
                actor,
                request,
                source.operationId(),
                new PackageDigest(source.digest()),
                binding));
    assertEquals(0, env.store.activeUses(scope, source.operationId()).size());
    assertEquals(
        "INSTALLATION_NOT_FOUND",
        assertThrows(
                AdmissionException.class, () -> store.byRequest(scope, actor.actorId(), request))
            .code());
    assertEquals(
        "INSTALLATION_NOT_FOUND",
        assertThrows(
                AdmissionException.class,
                () -> store.catalog(scope, new PackageDigest(source.digest())))
            .code());
    assertEquals(PackageState.UPLOADED, accept(source, request).state());
  }

  @Test
  void linkingNewRequestRequiresDurableAuditAndRollsBackOnlyNewAlias() throws Exception {
    var source = source("alias-audit");
    var first = accept(source, id());
    String request = id();
    var failing = spy(env.mapper);
    doThrow(new IllegalStateException("injected alias audit persistence failure"))
        .when(failing)
        .audit(argThat(e -> e.eventType().equals("INSTALL_REQUEST_LINKED")));
    var faulty = new MyBatisInstallationStore(mapper, failing, env.tx);
    assertThrows(
        IllegalStateException.class,
        () ->
            faulty.accept(
                scope,
                actor,
                request,
                source.operationId(),
                new PackageDigest(source.digest()),
                binding));
    assertEquals(
        "INSTALLATION_NOT_FOUND",
        assertThrows(
                AdmissionException.class, () -> store.byRequest(scope, actor.actorId(), request))
            .code());
    assertEquals(first, store.get(scope, first.operationId()));
    assertEquals(1, env.store.activeUses(scope, source.operationId()).size());
    assertEquals(first.operationId(), accept(source, request).operationId());
    assertEquals(
        first.operationId(),
        faulty
            .accept(
                scope,
                actor,
                request,
                source.operationId(),
                new PackageDigest(source.digest()),
                binding)
            .operationId());
  }

  @Test
  void claimIsDurableBeforeValidationAndNeverReplacesExistingAttempt() throws Exception {
    var row = accept(source("claim"), id());
    var started =
        store.claim(
            scope,
            row.operationId(),
            "t05-test-host",
            "t05-test-workspace",
            "attempt-one",
            binding,
            actor);
    assertEquals(PackageState.VALIDATING, started.state());
    assertEquals(
        "attempt-one",
        store
            .claim(
                scope,
                row.operationId(),
                "t05-test-host",
                "t05-test-workspace",
                "attempt-two",
                binding,
                actor)
            .attemptId());
    assertEquals(
        "VALIDATION_HOST_MISMATCH",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.claim(
                        scope,
                        row.operationId(),
                        "other-host",
                        "t05-test-workspace",
                        "attempt-three",
                        binding,
                        actor))
            .code());
    assertEquals(
        "VALIDATION_BINDING_MISMATCH",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.claim(
                        scope,
                        row.operationId(),
                        "t05-test-host",
                        "t05-test-workspace",
                        "attempt-four",
                        new ValidationBinding(
                            digest("changed"), binding.sdkDigest(), binding.trustPolicyDigest()),
                        actor))
            .code());
    assertEquals(started.attemptId(), store.get(scope, row.operationId()).attemptId());
    var history = store.attempt(scope, row.operationId(), started.attemptId());
    assertEquals("t05-test-workspace", history.workspaceId());
    assertEquals("PREPARING", history.phase());
    assertEquals("ACTIVE", history.outcome());
    assertFalse(history.resourcesReleased());
    assertTrue(history.directoryKey().matches("attempt-[0-9a-f]{64}"));
    assertEquals(binding, history.binding());
    assertEquals(
        "VALIDATION_WORKSPACE_MISMATCH",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.claim(
                        scope,
                        row.operationId(),
                        "t05-test-host",
                        "other-workspace",
                        "attempt-five",
                        binding,
                        actor))
            .code());
  }

  @Test
  void unreadyMaterialAndCrossSpaceQueriesAreRejected() throws Exception {
    var accepted = admission.begin(auth, request("not-ready"));
    assertEquals(
        "MATERIAL_NOT_READY",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.accept(
                        scope, actor, id(), accepted.operationId().value(), digest("x"), binding))
            .code());
    var row = accept(source("scope"), id());
    var other = new Scope(scope.tenantId(), "other-org");
    assertEquals(
        "INSTALLATION_NOT_FOUND",
        assertThrows(AdmissionException.class, () -> store.get(other, row.operationId())).code());
    assertEquals(
        "INSTALLATION_NOT_FOUND",
        assertThrows(
                AdmissionException.class,
                () -> store.catalog(other, new PackageDigest(row.digest())))
            .code());
  }

  @Test
  void claimAuditFailureRollsBackAttemptAndWorkspaceOwnershipTogether() throws Exception {
    var row = accept(source("claim-audit"), id());
    var failing = spy(env.mapper);
    doThrow(new IllegalStateException("injected claim audit persistence failure"))
        .when(failing)
        .audit(argThat(e -> e.eventType().equals("INSTALL_VALIDATING")));
    var faulty = new MyBatisInstallationStore(mapper, failing, env.tx);
    assertThrows(
        IllegalStateException.class,
        () ->
            faulty.claim(
                scope,
                row.operationId(),
                "t05-test-host",
                "t05-test-workspace",
                "audit-attempt",
                binding,
                actor));
    assertEquals(PackageState.UPLOADED, store.get(scope, row.operationId()).state());
    assertEquals(
        "VALIDATION_ATTEMPT_NOT_FOUND",
        assertThrows(
                AdmissionException.class,
                () -> store.attempt(scope, row.operationId(), "audit-attempt"))
            .code());
    var claimed =
        store.claim(
            scope,
            row.operationId(),
            "t05-test-host",
            "t05-test-workspace",
            "audit-attempt",
            binding,
            actor);
    assertEquals("ACTIVE", store.attempt(scope, row.operationId(), claimed.attemptId()).outcome());
    assertEquals(
        "INSTALLATION_NOT_FOUND",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.attempt(
                        new Scope(scope.tenantId(), "another"),
                        row.operationId(),
                        claimed.attemptId()))
            .code());
  }

  @Test
  void actualStaticAndChildEvidencePublishesCatalogThenCleanupReleasesInstallPin()
      throws Exception {
    try (var run = validated()) {
      var ready = store.publish(scope, run.registration, actor);
      assertEquals(PackageState.AVAILABLE, ready.state());
      assertNotNull(ready.reportJson());
      assertNotNull(ready.manifestJson());
      var history = store.attempt(scope, ready.operationId(), ready.attemptId());
      assertEquals("SUCCEEDED", history.outcome());
      assertEquals("TERMINATED", history.phase());
      assertFalse(history.resourcesReleased());
      assertEquals(ready.reportJson(), history.reportJson());
      assertEquals(
          run.registration.inventory().inventoryDigest().value(), history.inventoryDigest());
      assertEquals(run.registration.inventory(), store.inventory(scope, ready.operationId()));
      assertEquals(
          "INSTALLATION_NOT_FOUND",
          assertThrows(
                  AdmissionException.class,
                  () ->
                      store.inventory(
                          new Scope(scope.tenantId(), "other-org"), ready.operationId()))
              .code());
      assertEquals(2, env.store.activeUses(scope, ready.sourceOperationId()).size());
      assertEquals(ready, store.publish(scope, run.registration, actor));
      assertEquals(
          ready,
          new MyBatisInstallationStore(mapper, env.mapper, env.tx)
              .catalog(scope, new PackageDigest(ready.digest())));
      run.close();
      store.finishCleanup(
          scope, ready.operationId(), ready.ownerHostId(), ready.attemptId(), actor);
      store.finishCleanup(
          scope, ready.operationId(), ready.ownerHostId(), ready.attemptId(), actor);
      var uses = env.store.activeUses(scope, ready.sourceOperationId());
      assertEquals(1, uses.size());
      assertEquals("CATALOG", uses.get(0).purpose());
      assertEquals(ready.catalogUseId(), uses.get(0).useId());
      var cleaned = store.attempt(scope, ready.operationId(), ready.attemptId());
      assertEquals("CLEANED", cleaned.phase());
      assertTrue(cleaned.resourcesReleased());
      assertEquals(history.reportJson(), cleaned.reportJson());
      assertEquals(
          run.registration.inventory(),
          new MyBatisInstallationStore(mapper, env.mapper, env.tx)
              .inventory(scope, ready.operationId()));
    }
  }

  @Test
  void publicationAuditFailureRollsBackCatalogProtectionAndQueriesOriginalAttempt()
      throws Exception {
    try (var run = validated()) {
      var failing = spy(env.mapper);
      doThrow(new IllegalStateException("injected publication audit failure"))
          .when(failing)
          .audit(argThat(e -> e.eventType().equals("INSTALL_AVAILABLE")));
      var faulty = new MyBatisInstallationStore(mapper, failing, env.tx);
      assertThrows(
          IllegalStateException.class, () -> faulty.publish(scope, run.registration, actor));
      var row = store.get(scope, run.registration.operationId());
      assertEquals(PackageState.VALIDATING, row.state());
      assertNull(row.catalogUseId());
      assertEquals(
          "RESOURCE_INDEX_NOT_FOUND",
          assertThrows(AdmissionException.class, () -> store.inventory(scope, row.operationId()))
              .code());
      assertEquals(1, env.store.activeUses(scope, row.sourceOperationId()).size());
      assertThrows(
          AdmissionException.class,
          () ->
              store.finishCleanup(
                  scope, row.operationId(), row.ownerHostId(), row.attemptId(), actor));
      var wrong =
          new Registration(
              row.operationId(),
              row.sourceOperationId(),
              row.spaceId(),
              "stale-attempt",
              row.ownerHostId(),
              row.binding(),
              run.registration.report(),
              run.registration.manifest(),
              run.registration.inventory());
      assertEquals(
          "VALIDATION_BINDING_MISMATCH",
          assertThrows(AdmissionException.class, () -> store.publish(scope, wrong, actor)).code());
      assertEquals(PackageState.AVAILABLE, store.publish(scope, run.registration, actor).state());
      run.close();
      store.finishCleanup(scope, row.operationId(), row.ownerHostId(), row.attemptId(), actor);
    }
  }

  ValidatedRun validated() throws Exception {
    return validated(id());
  }

  @Test
  void environmentRevalidationRetainsHistoryUsesNewResponsibilityAndCanActuallySucceed()
      throws Exception {
    try (var failed = environmentFailure()) {
      var old = store.reject(scope, failed.rejection, actor);
      String operation = old.operationId(), request = id(), reason = "Java launcher repaired";
      var nextActor = AuditActor.user("t05-other-authorized-manager");
      assertEquals(
          "VALIDATION_RESOURCES_NOT_RELEASED",
          assertThrows(
                  AdmissionException.class,
                  () ->
                      store.revalidate(
                          scope,
                          nextActor,
                          request,
                          operation,
                          old.attemptId(),
                          old.catalogGeneration(),
                          old.binding(),
                          reason))
              .code());
      failed.close();
      store.finishCleanup(scope, operation, old.ownerHostId(), old.attemptId(), actor);
      var prior = store.attempt(scope, operation, old.attemptId());
      var receipt =
          store.revalidate(
              scope,
              nextActor,
              request,
              operation,
              old.attemptId(),
              old.catalogGeneration(),
              old.binding(),
              reason);
      var reopened = store.get(scope, operation);
      assertEquals(PackageState.UPLOADED, reopened.state());
      assertNull(reopened.attemptId());
      assertNull(reopened.reportJson());
      assertEquals(nextActor.actorId(), reopened.actorId());
      assertNotEquals(old.materialUseId(), reopened.materialUseId());
      assertEquals(prior, store.attempt(scope, operation, old.attemptId()));
      assertEquals(1, env.store.activeUses(scope, old.sourceOperationId()).size());
      assertEquals(receipt, store.revalidation(scope, nextActor.actorId(), request));
      assertEquals(
          receipt,
          store.revalidate(
              scope,
              nextActor,
              request,
              operation,
              old.attemptId(),
              old.catalogGeneration(),
              old.binding(),
              reason));
      assertEquals(
          "REQUEST_CONFLICT",
          assertThrows(
                  AdmissionException.class,
                  () ->
                      store.revalidate(
                          scope,
                          nextActor,
                          request,
                          operation,
                          old.attemptId(),
                          old.catalogGeneration(),
                          old.binding(),
                          "changed reason"))
              .code());
      assertThrows(
          AdmissionException.class,
          () ->
              store.revalidation(
                  new Scope(scope.tenantId(), "other-org"), nextActor.actorId(), request));
      assertThrows(
          AdmissionException.class, () -> store.revalidation(scope, actor.actorId(), request));
      var next =
          store.claim(
              scope,
              operation,
              "t05-test-host",
              "t05-test-workspace",
              id(),
              reopened.binding(),
              nextActor);
      assertNotEquals(old.attemptId(), next.attemptId());
      assertThrows(AdmissionException.class, () -> store.reject(scope, failed.rejection, actor));
      assertThrows(
          AdmissionException.class,
          () ->
              store.revalidate(
                  scope,
                  nextActor,
                  id(),
                  operation,
                  old.attemptId(),
                  old.catalogGeneration(),
                  old.binding(),
                  reason));
      try (var success = validateExisting(next)) {
        assertEquals(
            PackageState.AVAILABLE, store.publish(scope, success.registration, nextActor).state());
        success.close();
        store.finishCleanup(scope, operation, next.ownerHostId(), next.attemptId(), nextActor);
      }
      assertEquals(prior, store.attempt(scope, operation, old.attemptId()));
      assertEquals("SUCCEEDED", store.attempt(scope, operation, next.attemptId()).outcome());
      var history = store.attempts(scope, operation, null, 3);
      assertEquals(2, history.size());
      var ordered = java.util.stream.Stream.of(old.attemptId(), next.attemptId()).sorted().toList();
      assertEquals(
          ordered, history.stream().map(InstallationStore.AttemptSummary::attemptId).toList());
      assertEquals(
          ordered.subList(1, 2),
          store.attempts(scope, operation, ordered.get(0), 1).stream()
              .map(InstallationStore.AttemptSummary::attemptId)
              .toList());
      assertTrue(
          store.attempts(new Scope(scope.tenantId(), "another-org"), operation, null, 3).isEmpty());
      assertEquals(
          receipt,
          store.revalidate(
              scope,
              nextActor,
              request,
              operation,
              old.attemptId(),
              old.catalogGeneration(),
              old.binding(),
              reason));
      assertEquals(PackageState.AVAILABLE, store.get(scope, operation).state());
    }
  }

  @Test
  void revalidationAuditFailureRollsBackResetReferenceAndRequestTogether() throws Exception {
    try (var failed = environmentFailure()) {
      var old = store.reject(scope, failed.rejection, actor);
      failed.close();
      store.finishCleanup(scope, old.operationId(), old.ownerHostId(), old.attemptId(), actor);
      var audits = spy(env.mapper);
      doThrow(new IllegalStateException("injected revalidation audit failure"))
          .when(audits)
          .audit(argThat(e -> e != null && e.eventType().equals("INSTALL_REVALIDATION_REQUESTED")));
      var faulty = new MyBatisInstallationStore(mapper, audits, env.tx);
      String request = id();
      assertThrows(
          IllegalStateException.class,
          () ->
              faulty.revalidate(
                  scope,
                  actor,
                  request,
                  old.operationId(),
                  old.attemptId(),
                  old.catalogGeneration(),
                  old.binding(),
                  "repair"));
      assertEquals(old, store.get(scope, old.operationId()));
      assertTrue(env.store.activeUses(scope, old.sourceOperationId()).isEmpty());
      assertThrows(
          AdmissionException.class, () -> store.revalidation(scope, actor.actorId(), request));
      var receipt =
          store.revalidate(
              scope,
              actor,
              request,
              old.operationId(),
              old.attemptId(),
              old.catalogGeneration(),
              old.binding(),
              "repair");
      assertEquals(old.catalogGeneration() + 1, receipt.acceptedGeneration());
    }
  }

  FailureRun environmentFailure() throws Exception {
    var source = source(T05PackageFixture.valid(id()));
    var current = RuntimeLayout.currentExplodedOrPlainJars();
    Path broken = Files.writeString(temp.resolve(id() + ".exe"), "not an executable");
    var supervisor =
        new ProcessSupervisor(
            new RuntimeLayout(broken, current.verifier(), current.contracts(), current.sdk()));
    var profile = ValidationProfile.defaults();
    byte[] policyBytes = (scope.spaceId() + " " + source.digest()).getBytes(StandardCharsets.UTF_8);
    var policy = TrustedPluginPolicy.read(new ByteArrayInputStream(policyBytes));
    var binding =
        new ValidationBinding(
            PackageDigest.ofBytes(
                (VerificationRequest.PROFILE_ID
                        + "|"
                        + ValidationProfile.ID
                        + "|"
                        + profile.description())
                    .getBytes(StandardCharsets.UTF_8)),
            supervisor.sdkDigest(),
            PackageDigest.ofBytes(policyBytes));
    var row =
        store.accept(
            scope, actor, id(), source.operationId(), new PackageDigest(source.digest()), binding);
    row =
        store.claim(
            scope, row.operationId(), "t05-test-host", "t05-test-workspace", id(), binding, actor);
    var context = new ValidationContext(new Identity(id()), temp, () -> false);
    var material =
        new MaterialPreparer(profile)
            .prepare(admission.material(auth, scope.spaceId(), source.operationId()), context);
    var session =
        new ControlledEntryValidator(profile, policy, supervisor)
            .start(
                new Identity(scope.spaceId()),
                new Identity(row.attemptId()),
                material,
                Files.createDirectory(temp.resolve(id())),
                Duration.ofSeconds(10),
                context);
    var result = session.query();
    assertEquals(ProcessSupervisor.State.LAUNCH_FAILED, result.state());
    var rejection =
        RejectionEvidence.entryFailure(
            row, row.ownerHostId(), binding, material.staticResult(), session.request(), result);
    return new FailureRun(material, session, rejection);
  }

  @Test
  void concurrentSameRevalidationRequestReturnsOneReceiptAfterWaitingForCatalogLock()
      throws Exception {
    try (var failed = environmentFailure()) {
      var old = store.reject(scope, failed.rejection, actor);
      failed.close();
      store.finishCleanup(scope, old.operationId(), old.ownerHostId(), old.attemptId(), actor);
      var gate = new CyclicBarrier(2);
      var calls = new java.util.concurrent.atomic.AtomicInteger();
      var materials = spy(env.mapper);
      // Both transactions read the old catalog before competing for its material lock.
      doAnswer(
              invocation -> {
                if (calls.incrementAndGet() <= 2) gate.await(10, TimeUnit.SECONDS);
                return invocation.callRealMethod();
              })
          .when(materials)
          .lock(eq(scope), eq(old.sourceOperationId()));
      var concurrent = new MyBatisInstallationStore(mapper, materials, env.tx);
      String request = id();
      Callable<RevalidationReceipt> command =
          () ->
              concurrent.revalidate(
                  scope,
                  actor,
                  request,
                  old.operationId(),
                  old.attemptId(),
                  old.catalogGeneration(),
                  old.binding(),
                  "repair");
      var pool = Executors.newFixedThreadPool(2);
      try {
        var results = pool.invokeAll(List.of(command, command));
        assertEquals(results.get(0).get(), results.get(1).get());
        assertEquals(1, env.store.activeUses(scope, old.sourceOperationId()).size());
      } finally {
        pool.shutdownNow();
      }
    }
  }

  ValidatedRun validateExisting(Installation row) throws Exception {
    var profile = ValidationProfile.defaults();
    var policy =
        TrustedPluginPolicy.read(
            new ByteArrayInputStream(
                (scope.spaceId() + " " + row.digest()).getBytes(StandardCharsets.UTF_8)));
    var context = new ValidationContext(new Identity(id()), temp, () -> false);
    var material =
        new MaterialPreparer(profile)
            .prepare(admission.material(auth, scope.spaceId(), row.sourceOperationId()), context);
    var session =
        new ControlledEntryValidator(profile, policy, new ProcessSupervisor())
            .start(
                new Identity(scope.spaceId()),
                new Identity(row.attemptId()),
                material,
                Files.createDirectory(temp.resolve(id())),
                Duration.ofSeconds(10),
                context);
    var result = session.query();
    long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!result.terminationProven() && System.nanoTime() < until) {
      Thread.sleep(25);
      result = session.query();
    }
    assertTrue(result.successful());
    return new ValidatedRun(
        material,
        session,
        RegistrationEvidence.checked(
            row,
            row.ownerHostId(),
            row.binding(),
            material.staticResult(),
            material.staticResult().inventory().manifest(),
            session.request(),
            result));
  }

  record FailureRun(
      PreparedMaterial material, ControlledEntryValidator.Session session, Rejection rejection)
      implements AutoCloseable {
    public void close() throws Exception {
      session.close();
      material.close();
    }
  }

  @Test
  void inventoryWriteFailureCannotLeaveAvailableCatalogOrPartialIndex() throws Exception {
    try (var run = validated()) {
      var failing = spy(mapper);
      doThrow(new IllegalStateException("injected resource index persistence failure"))
          .when(failing)
          .insertResources(any(), anyString(), anyList());
      var faulty = new MyBatisInstallationStore(failing, env.mapper, env.tx);
      assertThrows(
          IllegalStateException.class, () -> faulty.publish(scope, run.registration, actor));
      var row = store.get(scope, run.registration.operationId());
      assertEquals(PackageState.VALIDATING, row.state());
      assertNull(row.catalogUseId());
      assertEquals(
          "RESOURCE_INDEX_NOT_FOUND",
          assertThrows(AdmissionException.class, () -> store.inventory(scope, row.operationId()))
              .code());
      assertEquals(1, env.store.activeUses(scope, row.sourceOperationId()).size());
      assertEquals(PackageState.AVAILABLE, store.publish(scope, run.registration, actor).state());
      assertEquals(run.registration.inventory(), store.inventory(scope, row.operationId()));
      run.close();
      store.finishCleanup(scope, row.operationId(), row.ownerHostId(), row.attemptId(), actor);
    }
  }

  @Test
  void samePackageVersionCannotConcurrentlyBindTwoDifferentDigests() throws Exception {
    String version = id();
    try (var a = validated(version);
        var b = validated(version)) {
      var pool = Executors.newFixedThreadPool(2);
      try {
        var start = new CyclicBarrier(2);
        var actions = new ArrayList<Callable<String>>();
        for (var run : List.of(a, b))
          actions.add(
              () -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                  return store.publish(scope, run.registration, actor).state().name();
                } catch (AdmissionException e) {
                  if (e.code().equals("PACKAGE_VERSION_CONFLICT"))
                    store.reject(
                        scope, RejectionEvidence.packageIdentityConflict(run.registration), actor);
                  return e.code();
                }
              });
        var outcomes = new ArrayList<String>();
        for (var future : pool.invokeAll(actions)) outcomes.add(future.get());
        assertEquals(1, Collections.frequency(outcomes, "AVAILABLE"));
        assertEquals(1, Collections.frequency(outcomes, "PACKAGE_VERSION_CONFLICT"));
        assertNotEquals(
            a.registration.report().packageDigest(), b.registration.report().packageDigest());
      } finally {
        pool.shutdownNow();
      }
      for (var run : List.of(a, b)) {
        var row = store.get(scope, run.registration.operationId());
        run.close();
        store.finishCleanup(scope, row.operationId(), row.ownerHostId(), row.attemptId(), actor);
        assertEquals("CLEANED", store.attempt(scope, row.operationId(), row.attemptId()).phase());
        if (row.state() == PackageState.AVAILABLE) {
          assertEquals(1, env.store.activeUses(scope, row.sourceOperationId()).size());
        } else {
          assertEquals(PackageState.REJECTED, row.state());
          assertEquals("PACKAGE_VERSION_CONFLICT", row.errorCode());
          assertNull(row.catalogUseId());
          assertTrue(env.store.activeUses(scope, row.sourceOperationId()).isEmpty());
          var report =
              new io.gewu.platform.json.TransportJsonCodec()
                  .read(row.reportJson(), InstallReport.class);
          assertTrue(
              report.checks().stream()
                  .anyMatch(
                      c ->
                          c.checkId().equals("entry.controlled-load")
                              && c.status() == CheckStatus.PASS));
        }
      }
    }
  }

  ValidatedRun validated(String version) throws Exception {
    byte[] bytes = T05PackageFixture.valid(version);
    // ZIP archive comments are raw bytes included in SHA-256, with unchanged package entries.
    var marker = id().getBytes(StandardCharsets.UTF_8);
    int end = bytes.length;
    bytes = Arrays.copyOf(bytes, end + marker.length);
    bytes[end - 2] = (byte) marker.length;
    bytes[end - 1] = 0;
    System.arraycopy(marker, 0, bytes, end, marker.length);
    var source = source(bytes);
    var profile = ValidationProfile.defaults();
    var context = new ValidationContext(new Identity(id()), temp, () -> false);
    var supervisor = new ProcessSupervisor();
    byte[] policyBytes = (scope.spaceId() + " " + source.digest()).getBytes(StandardCharsets.UTF_8);
    var policy = TrustedPluginPolicy.read(new ByteArrayInputStream(policyBytes));
    var binding =
        new ValidationBinding(
            PackageDigest.ofBytes(
                (VerificationRequest.PROFILE_ID
                        + "|"
                        + ValidationProfile.ID
                        + "|"
                        + profile.description())
                    .getBytes(StandardCharsets.UTF_8)),
            supervisor.sdkDigest(),
            PackageDigest.ofBytes(policyBytes));
    var row =
        store.accept(
            scope, actor, id(), source.operationId(), new PackageDigest(source.digest()), binding);
    row =
        store.claim(
            scope, row.operationId(), "t05-test-host", "t05-test-workspace", id(), binding, actor);
    var material =
        new MaterialPreparer(profile)
            .prepare(admission.material(auth, scope.spaceId(), source.operationId()), context);
    ControlledEntryValidator.Session session = null;
    try {
      session =
          new ControlledEntryValidator(profile, policy, supervisor)
              .start(
                  new Identity(scope.spaceId()),
                  new Identity(row.attemptId()),
                  material,
                  Files.createDirectory(temp.resolve(id())),
                  Duration.ofSeconds(10),
                  context);
      long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
      ProcessSupervisor.Observation result;
      do {
        result = session.query();
        if (result.terminationProven()) break;
        Thread.sleep(25);
      } while (System.nanoTime() < until);
      assertTrue(
          result.successful(), "actual isolated entry must succeed before catalog publication");
      var registration =
          RegistrationEvidence.checked(
              row,
              "t05-test-host",
              binding,
              material.staticResult(),
              T05PackageFixture.manifest(version),
              session.request(),
              result);
      return new ValidatedRun(material, session, registration);
    } catch (Exception | AssertionError failure) {
      if (session != null) {
        session.cancel();
        session.close();
      }
      material.close();
      throw failure;
    }
  }

  @Test
  void realStaticRejectionRetainsReportUntilCleanupAndCannotBecomeAvailable() throws Exception {
    var source = source("invalid-archive");
    var row = accept(source, id());
    row =
        store.claim(
            scope, row.operationId(), "t05-test-host", "t05-test-workspace", id(), binding, actor);
    var context = new ValidationContext(new Identity(id()), temp, () -> false);
    var statics =
        new StaticPackageValidator(ValidationProfile.defaults())
            .validate(admission.material(auth, scope.spaceId(), source.operationId()), context);
    assertFalse(statics.staticChecksPassed());
    assertTrue(statics.resourcesReleased());
    var rejection = RejectionEvidence.staticFailure(row, "t05-test-host", binding, statics);
    var rejected = store.reject(scope, rejection, actor);
    assertEquals(PackageState.REJECTED, rejected.state());
    assertEquals("REJECTED", store.attempt(scope, row.operationId(), row.attemptId()).outcome());
    assertNotNull(rejected.reportJson());
    assertNull(rejected.catalogUseId());
    assertEquals(rejected, store.reject(scope, rejection, actor));
    assertEquals(1, env.store.activeUses(scope, source.operationId()).size());
    store.finishCleanup(scope, row.operationId(), row.ownerHostId(), row.attemptId(), actor);
    assertEquals(0, env.store.activeUses(scope, source.operationId()).size());
    assertEquals(PackageState.REJECTED, accept(source, id()).state());
    assertEquals(0, env.store.activeUses(scope, source.operationId()).size());
    assertEquals(
        "REVALIDATION_NOT_PERMITTED",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.revalidate(
                        scope,
                        actor,
                        id(),
                        rejected.operationId(),
                        rejected.attemptId(),
                        rejected.catalogGeneration(),
                        rejected.binding(),
                        "not an environment error"))
            .code());
  }

  static final class ValidatedRun implements AutoCloseable {
    final PreparedMaterial material;
    final ControlledEntryValidator.Session session;
    final Registration registration;

    ValidatedRun(
        PreparedMaterial material,
        ControlledEntryValidator.Session session,
        Registration registration) {
      this.material = material;
      this.session = session;
      this.registration = registration;
    }

    public void close() throws Exception {
      session.close();
      material.close();
    }
  }

  Installation accept(Admission source, String request) {
    return store.accept(
        scope, actor, request, source.operationId(), new PackageDigest(source.digest()), binding);
  }

  Admission source(String label) throws Exception {
    byte[] bytes = (label + ":" + scope.orgId()).getBytes(StandardCharsets.UTF_8);
    return source(bytes);
  }

  Admission source(byte[] bytes) throws Exception {
    var accepted = admission.begin(auth, request(id()));
    admission.receive(
        auth, scope.spaceId(), accepted.operationId().value(), new ByteArrayInputStream(bytes));
    var row = env.store.get(scope, accepted.operationId().value());
    assertEquals(Admission.READY, row.phase());
    evidenceSources.add(row.operationId());
    return row;
  }

  UploadRequest request(String id) {
    return new UploadRequest(
        new RequestIdentity(
            new Identity(scope.spaceId()),
            new Identity(actor.actorId()),
            "PACKAGE_UPLOAD",
            new Identity(id)),
        null,
        null);
  }

  static String id() {
    return UUID.randomUUID().toString();
  }

  static PackageDigest digest(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8));
  }
}
