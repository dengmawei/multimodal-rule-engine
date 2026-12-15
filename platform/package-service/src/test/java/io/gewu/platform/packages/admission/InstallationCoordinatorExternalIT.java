package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.application.InstallationDriver;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;

/** Real product coordinator, real MySQL/MinIO and verifier JVM; never inject successful checks. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(90)
class InstallationCoordinatorExternalIT {
  @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) static Path temp;
  ExternalEnvironment env;
  InstallationMapper mapper;
  MyBatisInstallationStore store;
  AdmissionService admission;
  TestIdentityRealm.Authentication auth;
  final Scope scope = new Scope("t05-test-tenant", "coordinator-" + UUID.randomUUID());
  final AuditActor actor = AuditActor.user("t05-test-installer");
  final List<String> operations = new ArrayList<>();

  @BeforeAll
  void prepare() throws Exception {
    env =
        new ExternalEnvironment(
            Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try (var connection = env.ds.getConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      var runner = new ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      for (String migration :
          List.of(
              "V003__wp01_t05_installation.sql",
              "V004__wp01_t05_package_binding.sql",
              "V005__wp01_t05_resource_index.sql",
              "V006__wp01_t05_attempt_history.sql",
              "V007__wp01_t05_revalidation.sql",
              "V008__wp01_t05_cancellation.sql", "V013__package_validation_inventory.sql",
              "V009__wp01_t05_workspace_binding.sql")) {
        try (var resource =
            new InputStreamReader(
                getClass().getResourceAsStream("/db/migration/" + migration),
                StandardCharsets.UTF_8)) {
          runner.runScript(resource);
        }
      }
    }
    mapper =
        new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds))
            .getMapper(InstallationMapper.class);
    store = new MyBatisInstallationStore(mapper, env.mapper, env.tx);
    admission = new AdmissionService(env.store, env.objects, temp, Clock.systemUTC());
    auth =
        new TestIdentityRealm.Authentication(
            new TestIdentityRealm.Account(
                actor.actorId(),
                false,
                TestIdentityRealm.hash("explicit-coordinator-test-token-not-production"),
                Instant.now().plusSeconds(3600),
                Map.of(scope, Set.of(Permission.UPLOAD, Permission.READ, Permission.MANAGE))),
            null);
  }

  @AfterAll
  void close() throws Exception {
    if (env == null) return;
    try {
      var records = new ArrayList<Map<String, Object>>();
      for (String operation : operations) {
        var row = store.get(scope, operation);
        var item = new LinkedHashMap<String, Object>();
        item.put("installation", row);
        if (row.attemptId() != null)
          item.put("attempt", store.attempt(scope, operation, row.attemptId()));
        item.put("uses", env.store.activeUses(scope, row.sourceOperationId()));
        if (row.state() == PackageState.AVAILABLE)
          item.put("inventory", store.inventory(scope, operation));
        records.add(item);
      }
      Files.writeString(
          Path.of("target/t05-coordinator-evidence.json"),
          tools.jackson.databind.json.JsonMapper.builder()
              .build()
              .writerWithDefaultPrettyPrinter()
              .writeValueAsString(records));
    } finally {
      env.close();
    }
  }

  @Test
  void validMaterialReachesCatalogAndActualCleanupThroughCoordinator() throws Exception {
    var f = fixture(T05PackageFixture.valid(id()), store);
    var result = finish(f.coordinator, f.row.operationId());
    assertEquals(PackageState.AVAILABLE, result.row().state());
    assertTrue(result.resourcesReleased());
    assertEquals(
        "CLEANED", store.attempt(scope, f.row.operationId(), result.row().attemptId()).phase());
    assertEquals(1, env.store.activeUses(scope, f.row.sourceOperationId()).size());
    assertEquals(
        "CATALOG", env.store.activeUses(scope, f.row.sourceOperationId()).get(0).purpose());
    assertFalse(
        Files.exists(
            f.root.resolve(
                InstallationAttempt.directoryKey(f.row.operationId(), result.row().attemptId()))));
    assertEquals(result.row(), f.coordinator.advance(scope, f.row.operationId()).row());
    f.coordinator.close();
  }

  @Test
  void durableCandidateScanDrivesRealInstallationAndStopsAfterCleanup() throws Exception {
    var f = fixture(T05PackageFixture.valid(id()), store);
    var wrong =
        new ValidationBinding(
            f.row.binding().profileDigest(),
            f.row.binding().sdkDigest(),
            PackageDigest.ofBytes(new byte[] {42}));
    var host = new HostWorkspace(f.root, "t05-coordinator-host", "t05-coordinator-workspace");
    assertTrue(
        store.candidates(host.hostId(), host.fingerprint(), wrong, null, 256).stream()
            .noneMatch(c -> c.operationId().equals(f.row.operationId())));
    var driver = new InstallationDriver(store, f.coordinator, host, 32);
    long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
    boolean done = false;
    do {
      var observations = driver.tick();
      done =
          observations.stream()
              .anyMatch(o -> o.operationId().equals(f.row.operationId()) && o.resourcesReleased());
      if (!done) Thread.sleep(25);
    } while (!done && System.nanoTime() < deadline);
    assertTrue(done);
    assertEquals(PackageState.AVAILABLE, store.get(scope, f.row.operationId()).state());
    assertTrue(
        store
            .candidates(host.hostId(), host.fingerprint(), f.coordinator.binding(), null, 256)
            .stream()
            .noneMatch(c -> c.operationId().equals(f.row.operationId())));
    f.coordinator.close();
  }

  @Test
  void driverReconcilesCommittedCleanupWithLostReplyAndReleasesCapacity() throws Exception {
    byte[] a = T05PackageFixture.valid(id()), b = T05PackageFixture.valid(id());
    byte[] policy = (scope.spaceId() + " " + PackageDigest.ofBytes(a).value() + "\n"
        + scope.spaceId() + " " + PackageDigest.ofBytes(b).value()).getBytes(StandardCharsets.UTF_8);
    var uncertain = spy(store);
    var once = new AtomicBoolean();
    doAnswer(invocation -> {
      var value = invocation.callRealMethod();
      if (once.compareAndSet(false, true)) throw new IllegalStateException("cleanup reply lost");
      return value;
    }).when(uncertain).finishCleanup(any(), any(), any(), any(), any());
    var first = fixture(a, uncertain, new ProcessSupervisor(), policy);
    var second = fixture(b, uncertain, new ProcessSupervisor(), policy);
    first.coordinator.close(); second.coordinator.close();
    var host = new HostWorkspace(first.root, "t05-coordinator-host", "t05-coordinator-workspace");
    var coordinator = new InstallationCoordinator(uncertain, env.store, env.objects, host,
        ValidationProfile.defaults(), policy, new ProcessSupervisor(), "t05-coordinator-service",
        Duration.ofSeconds(10), 1);
    var driver = new InstallationDriver(uncertain, coordinator, host, 32);
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    var released = new HashSet<String>();
    while (released.size() < 2 && System.nanoTime() < deadline) {
      for (var observation : driver.tick()) {
        if (observation.resourcesReleased() && Set.of(first.row.operationId(), second.row.operationId())
            .contains(observation.operationId())) released.add(observation.operationId());
      }
      Thread.sleep(25);
    }
    try {
      assertTrue(once.get());
      assertEquals(Set.of(first.row.operationId(), second.row.operationId()), released);
      assertEquals(PackageState.AVAILABLE, store.get(scope, first.row.operationId()).state());
      assertEquals(PackageState.AVAILABLE, store.get(scope, second.row.operationId()).state());
    } finally {
      // Cleanup only after assertions: it must not hide a driver that cannot reconcile on its own.
      finish(coordinator, first.row.operationId());
      finish(coordinator, second.row.operationId());
      coordinator.close();
    }
  }

  @Test
  void missingVerifierBeforeOsLaunchIsRejectedAndCanBeExplicitlyRevalidated() throws Exception {
    var base = RuntimeLayout.currentExplodedOrPlainJars();
    Path missing = Files.createDirectory(temp.resolve(id()));
    var supervisor = new ProcessSupervisor(new RuntimeLayout(base.javaExecutable(), missing,
        base.contracts(), base.sdk()));
    var f = fixture(T05PackageFixture.valid(id()), store, supervisor);
    Files.delete(missing);
    var done = finish(f.coordinator, f.row.operationId());
    assertEquals(PackageState.REJECTED, done.row().state());
    assertEquals("ENTRY_LAUNCH_FAILED", done.row().errorCode());
    assertTrue(done.resourcesReleased());
    f.coordinator.close();
    store.revalidate(scope, actor, id(), done.row().operationId(), done.row().attemptId(),
        done.row().catalogGeneration(), done.row().binding(), "runtime repaired");
    var recovered = new InstallationCoordinator(store, env.store, env.objects,
        new HostWorkspace(f.root, "t05-coordinator-host", "t05-coordinator-workspace"),
        ValidationProfile.defaults(), (scope.spaceId() + " " + f.row.digest()).getBytes(StandardCharsets.UTF_8),
        new ProcessSupervisor(), "t05-coordinator-service", Duration.ofSeconds(10), 1);
    assertEquals(PackageState.AVAILABLE, finish(recovered, f.row.operationId()).row().state());
    recovered.close();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void unboundStaticIoObservationCanRetryOrCancelWithoutPoisoningAttempt(boolean cancel) throws Exception {
    var f = fixture(T05PackageFixture.valid(id()), store);
    var profile = ValidationProfile.defaults();
    var actual = new StaticPackageValidator(profile);
    var ioResult = actual.validate(new PackageMaterial("failed-test-read", () -> {
      throw new IOException("injected source unavailable");
    }, new PackageDigest(f.row.digest())), new ValidationContext(new Identity(id()), temp, () -> false));
    assertNull(ioResult.report());
    try (var construction = mockConstruction(StaticPackageValidator.class, (mock, context) -> {
      when(mock.validate(any(), any())).thenAnswer(invocation ->
          context.getCount() == 1 ? ioResult : actual.validate(invocation.getArgument(0), invocation.getArgument(1)));
    })) {
      assertThrows(IOException.class, () -> f.coordinator.advance(scope, f.row.operationId()));
      var pending = store.get(scope, f.row.operationId());
      assertEquals(PackageState.VALIDATING, pending.state());
      if (cancel) store.requestCancel(scope, actor, id(), pending.operationId(), pending.materialUseId(),
          pending.catalogGeneration(), "cancel unavailable validation");
      var done = finish(f.coordinator, f.row.operationId());
      assertEquals(pending.attemptId(), done.row().attemptId());
      assertEquals(cancel ? PackageState.REJECTED : PackageState.AVAILABLE, done.row().state());
      if (cancel) assertEquals("INSTALL_CANCELLED", done.row().errorCode());
      assertTrue(done.resourcesReleased());
    }
    f.coordinator.close();
  }

  @Test
  void cancelledUnstartedResponsibilityCanBeDiscoveredAfterTrustBindingChanges() throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture(T05PackageFixture.valid(id()), store, supervisor);
    f.coordinator.close();
    var host = new HostWorkspace(f.root, "t05-coordinator-host", "t05-coordinator-workspace");
    // Revocation is explicit, and the new host must not execute the previously accepted plugin.
    byte[] emptyPolicy = "# no plugins currently permitted\n".getBytes(StandardCharsets.UTF_8);
    try (var current =
        new InstallationCoordinator(
            store,
            env.store,
            env.objects,
            host,
            ValidationProfile.defaults(),
            emptyPolicy,
            supervisor,
            "t05-coordinator-service",
            Duration.ofSeconds(10),
            4)) {
      assertTrue(
          store.candidates(host.hostId(), host.fingerprint(), current.binding(), null, 256).stream()
              .noneMatch(c -> c.operationId().equals(f.row.operationId())));
      store.requestCancel(
          scope,
          actor,
          id(),
          f.row.operationId(),
          f.row.materialUseId(),
          f.row.catalogGeneration(),
          "cancel after reviewed permission removed");
      assertTrue(
          store.candidates(host.hostId(), host.fingerprint(), current.binding(), null, 256).stream()
              .anyMatch(c -> c.operationId().equals(f.row.operationId())));
      var driver = new InstallationDriver(store, current, host, 256);
      driver.tick();
      var row = store.get(scope, f.row.operationId());
      assertEquals(PackageState.REJECTED, row.state());
      assertEquals("INSTALL_CANCELLED", row.errorCode());
      assertTrue(store.attempt(scope, row.operationId(), row.attemptId()).resourcesReleased());
      assertTrue(env.store.activeUses(scope, row.sourceOperationId()).isEmpty());
      verify(supervisor, never()).start(any(), any(), any());
    }
  }

  @Test
  void directoryPagesUseScopeAndStableKeysetsAndExcludeUnregisteredMaterial() throws Exception {
    var first = fixture(T05PackageFixture.valid(id()), store);
    var second = fixture(T05PackageFixture.valid(id()), store);
    var pending = fixture(T05PackageFixture.valid(id()), store);
    try {
      finish(first.coordinator, first.row.operationId());
      finish(second.coordinator, second.row.operationId());
      var seen = new java.util.ArrayList<String>();
      String after = null;
      for (int page = 0; page < 256; page++) {
        var rows = store.catalogEntries(scope, after, 1);
        if (rows.isEmpty()) break;
        assertEquals(1, rows.size());
        var row = rows.get(0);
        assertEquals(PackageState.AVAILABLE, row.state());
        assertNotNull(new io.gewu.platform.json.ManifestJsonCodec().read(row.manifestJson()));
        assertFalse(seen.contains(row.operationId()));
        seen.add(row.operationId());
        after = row.operationId();
      }
      assertEquals(seen.stream().sorted().toList(), seen);
      assertTrue(seen.contains(first.row.operationId()));
      assertTrue(seen.contains(second.row.operationId()));
      assertFalse(seen.contains(pending.row.operationId()));
      assertTrue(
          store.catalogEntries(new Scope(scope.tenantId(), "foreign-" + id()), null, 2).isEmpty());
      assertThrows(IllegalArgumentException.class, () -> store.catalogEntries(scope, null, 52));
      store.requestCancel(
          scope,
          actor,
          id(),
          pending.row.operationId(),
          pending.row.materialUseId(),
          pending.row.catalogGeneration(),
          "settle directory fixture");
      finish(pending.coordinator, pending.row.operationId());
    } finally {
      first.coordinator.close();
      second.coordinator.close();
      pending.coordinator.close();
    }
  }

  @Test
  void realHttpAcceptsUploadedBytesAndBackgroundDriverPublishesCatalog() throws Exception {
    byte[] bytes = T05PackageFixture.valid(id());
    var digest = PackageDigest.ofBytes(bytes);
    var runtime = RuntimeLayout.currentExplodedOrPlainJars();
    Path directory = Files.createDirectory(temp.resolve(id()));
    Path root = Files.createDirectory(directory.resolve("host"));
    Path policy = directory.resolve("trust.txt");
    Files.writeString(policy, scope.spaceId() + " " + digest.value());
    String credential = "http-isolated-" + UUID.randomUUID();
    var identity = new Properties();
    identity.setProperty("mode", "ISOLATED_TEST");
    identity.setProperty("accounts", actor.actorId());
    String prefix = "account." + actor.actorId() + ".";
    identity.setProperty(prefix + "tokenHash", TestIdentityRealm.hash(credential));
    identity.setProperty(prefix + "expiresAt", Instant.now().plusSeconds(600).toString());
    identity.setProperty(prefix + "grantCount", "1");
    identity.setProperty(prefix + "grant.0.tenant", scope.tenantId());
    identity.setProperty(prefix + "grant.0.org", scope.orgId());
    identity.setProperty(prefix + "grant.0.permissions", "UPLOAD,READ,MANAGE");
    Path identities = directory.resolve("identity.properties");
    try (var out = Files.newBufferedWriter(identities)) {
      identity.store(out, "isolated HTTP fixture hashes only");
    }
    var settings = new Properties();
    settings.setProperty("host.id", "http-" + id());
    settings.setProperty("workspace.id", "http-workspace");
    settings.setProperty("workspace.directory", root.toString());
    settings.setProperty("trust.file", policy.toString());
    settings.setProperty("service.actor", "t05-http-test-service");
    settings.setProperty("runtime.java", runtime.javaExecutable().toString());
    settings.setProperty("runtime.verifier", runtime.verifier().toString());
    settings.setProperty("runtime.contracts", runtime.contracts().toString());
    settings.setProperty("runtime.sdk", runtime.sdk().toString());
    Path config = directory.resolve("runtime.properties");
    try (var out = Files.newBufferedWriter(config)) {
      settings.store(out, "host-owned configuration");
    }
    var app =
        new org.springframework.boot.builder.SpringApplicationBuilder(
                io.gewu.platform.packages.bootstrap.PackageServiceApplication.class)
            .profiles("t02-isolated-test")
            // 显式配置整改后 application.properties 优先于 builder 默认值；测试用启动参数选择隔离环境。
            .run("--server.port=0", "--server.address=127.0.0.1", "--spring.cloud.discovery.enabled=false",
                "--gewu.t02.enabled=true", "--gewu.t02.connections-file=" + System.getProperty("t02.connections"),
                "--gewu.t02.identity-file=" + identities, "--gewu.t02.temp-directory=" + directory.resolve("upload"),
                "--gewu.t05.enabled=true", "--gewu.t05.runtime-file=" + config);
    try {
      int port = Integer.parseInt(app.getEnvironment().getRequiredProperty("local.server.port"));
      var client = java.net.http.HttpClient.newHttpClient();
      var codec = new io.gewu.platform.json.TransportJsonCodec();
      String origin = "http://127.0.0.1:" + port;
      var upload =
          new UploadRequest(
              new RequestIdentity(
                  new Identity(scope.spaceId()),
                  new Identity(actor.actorId()),
                  "PACKAGE_UPLOAD",
                  new Identity(id())),
              digest,
              (long) bytes.length);
      var accepted =
          http(
              client,
              origin + "/api/t02/uploads",
              "POST",
              codec.write(upload).getBytes(StandardCharsets.UTF_8),
              credential);
      assertEquals(202, accepted.statusCode());
      var raw = codec.read(accepted.body(), UploadAccepted.class);
      assertEquals(
          200,
          http(
                  client,
                  origin
                      + "/api/t02/spaces/"
                      + scope.spaceId()
                      + "/operations/"
                      + raw.operationId().value()
                      + "/content",
                  "PUT",
                  bytes,
                  credential)
              .statusCode());
      String request = id(), base = origin + "/api/t05/spaces/" + scope.spaceId();
      String json =
          "{\"requestId\":\""
              + request
              + "\",\"sourceOperationId\":\""
              + raw.operationId().value()
              + "\",\"packageDigest\":\""
              + digest.value()
              + "\"}";
      var install =
          http(
              client,
              base + "/installations",
              "POST",
              json.getBytes(StandardCharsets.UTF_8),
              credential);
      assertEquals(202, install.statusCode(), install.body());
      var initial = codec.read(install.body(), OperationSnapshot.class);
      operations.add(initial.operationId().value());
      assertEquals(OperationStatus.ACCEPTED, initial.status());
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      boolean finished = false;
      do {
        var r =
            http(
                client,
                base + "/installations/" + initial.operationId().value() + "/resources",
                "GET",
                new byte[0],
                credential);
        assertEquals(200, r.statusCode(), r.body());
        finished = r.body().contains("\"resourcesReleased\":true");
        if (!finished) Thread.sleep(100);
      } while (!finished && System.nanoTime() < deadline);
      assertTrue(finished);
      var lookup = http(client, base + "/requests/" + request, "GET", new byte[0], credential);
      assertEquals(
          PackageState.AVAILABLE,
          codec.read(lookup.body(), OperationSnapshot.class).packageState());
      assertEquals(
          200,
          http(client, base + "/catalog/" + digest.value(), "GET", new byte[0], credential)
              .statusCode());
      assertEquals(
          200,
          http(
                  client,
                  base + "/installations/" + initial.operationId().value() + "/report",
                  "GET",
                  new byte[0],
                  credential)
              .statusCode());
      assertEquals(1, env.store.activeUses(scope, raw.operationId().value()).size());
    } finally {
      app.close();
    }
  }

  static java.net.http.HttpResponse<String> http(
      java.net.http.HttpClient client, String url, String method, byte[] body, String credential)
      throws Exception {
    return client.send(
        java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
            .timeout(Duration.ofSeconds(25))
            .header("Authorization", "Bearer " + credential)
            .header("Content-Type", "application/json")
            .method(method, java.net.http.HttpRequest.BodyPublishers.ofByteArray(body))
            .build(),
        java.net.http.HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void persistentWorkspaceBindingRejectsSameHostNamesAtAnotherPhysicalRoot() throws Exception {
    var f = fixture(T05PackageFixture.valid(id()), store);
    var row =
        store.claim(
            scope,
            f.row.operationId(),
            "t05-coordinator-host",
            "t05-coordinator-workspace",
            id(),
            f.row.binding(),
            actor);
    var first = new HostWorkspace(f.root, row.ownerHostId(), "t05-coordinator-workspace");
    var other =
        new HostWorkspace(
            Files.createDirectory(temp.resolve(id())),
            row.ownerHostId(),
            "t05-coordinator-workspace");
    store.bindWorkspace(
        scope,
        row.operationId(),
        row.ownerHostId(),
        row.attemptId(),
        first.workspaceId(),
        first.fingerprint(),
        actor);
    store.bindWorkspace(
        scope,
        row.operationId(),
        row.ownerHostId(),
        row.attemptId(),
        first.workspaceId(),
        first.fingerprint(),
        actor);
    assertEquals(
        "WORKSPACE_INSTANCE_CONFLICT",
        assertThrows(
                AdmissionException.class,
                () ->
                    store.bindWorkspace(
                        scope,
                        row.operationId(),
                        row.ownerHostId(),
                        row.attemptId(),
                        other.workspaceId(),
                        other.fingerprint(),
                        actor))
            .code());
    var secondSupervisor = spy(new ProcessSupervisor());
    try (var second =
        new InstallationCoordinator(
            store,
            env.store,
            env.objects,
            other,
            ValidationProfile.defaults(),
            (scope.spaceId() + " " + row.digest()).getBytes(StandardCharsets.UTF_8),
            secondSupervisor,
            "t05-coordinator-service",
            Duration.ofSeconds(10),
            4)) {
      assertEquals(
          "WORKSPACE_INSTANCE_CONFLICT",
          assertThrows(AdmissionException.class, () -> second.advance(scope, row.operationId()))
              .code());
      verify(secondSupervisor, never()).start(any(), any(), any());
    }
    assertEquals(PackageState.AVAILABLE, finish(f.coordinator, row.operationId()).row().state());
    f.coordinator.close();
  }

  @Test
  void workspaceBindingAndAuditRollBackTogether() throws Exception {
    var f = fixture(T05PackageFixture.valid(id()), store);
    var row =
        store.claim(
            scope,
            f.row.operationId(),
            "t05-coordinator-host",
            "t05-coordinator-workspace",
            id(),
            f.row.binding(),
            actor);
    var host = new HostWorkspace(f.root, row.ownerHostId(), "t05-coordinator-workspace");
    var audited = spy(env.mapper);
    doThrow(new IllegalStateException("injected audit write failure"))
        .when(audited)
        .audit(argThat(e -> e.eventType().equals("INSTALL_WORKSPACE_BOUND")));
    var guarded = new MyBatisInstallationStore(mapper, audited, env.tx);
    assertThrows(
        IllegalStateException.class,
        () ->
            guarded.bindWorkspace(
                scope,
                row.operationId(),
                row.ownerHostId(),
                row.attemptId(),
                host.workspaceId(),
                host.fingerprint(),
                actor));
    assertNull(mapper.workspaceFingerprint(scope, row.operationId(), row.attemptId()));
    assertEquals(PackageState.AVAILABLE, finish(f.coordinator, row.operationId()).row().state());
    f.coordinator.close();
  }

  @Test
  void staticFailureNeverStartsPluginAndReleasesItsInstallProtection() throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture("not a zip".getBytes(StandardCharsets.UTF_8), store, supervisor);
    var result = finish(f.coordinator, f.row.operationId());
    assertEquals(PackageState.REJECTED, result.row().state());
    assertEquals("STATIC_CHECKS_FAILED", result.row().errorCode());
    assertTrue(env.store.activeUses(scope, f.row.sourceOperationId()).isEmpty());
    verify(supervisor, never()).start(any(), any(), any());
    f.coordinator.close();
  }

  @Test
  void committedPublicationWithLostResponseKeepsEvidenceUntilSameOperationConfirmsCleanup()
      throws Exception {
    var unknown = spy(store);
    var once = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              var result = invocation.callRealMethod();
              if (once.getAndSet(false))
                throw new IllegalStateException("injected publication response loss");
              return result;
            })
        .when(unknown)
        .publish(any(), any(), any());
    var f = fixture(T05PackageFixture.valid(id()), unknown);
    assertThrows(IllegalStateException.class, () -> finish(f.coordinator, f.row.operationId()));
    var committed = store.get(scope, f.row.operationId());
    assertEquals(PackageState.AVAILABLE, committed.state());
    assertEquals(2, env.store.activeUses(scope, committed.sourceOperationId()).size());
    Path root =
        f.root.resolve(
            InstallationAttempt.directoryKey(committed.operationId(), committed.attemptId()));
    assertTrue(Files.exists(root.resolve("process/request.bin")));
    assertThrows(IOException.class, () -> f.coordinator.close());
    var result = finish(f.coordinator, committed.operationId());
    assertTrue(result.resourcesReleased());
    assertEquals(committed.attemptId(), result.row().attemptId());
    verify(unknown, times(1)).publish(any(), any(), any());
    f.coordinator.close();
  }

  @Test
  void entryStartAuditFailureCannotStartProcessAndSameAttemptCanRetry() throws Exception {
    var audit = spy(env.mapper);
    var once = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              AdmissionStore.AuditEvent event = invocation.getArgument(0);
              if (event.eventType().equals("INSTALL_ENTRY_STARTING") && once.getAndSet(false))
                throw new IllegalStateException("injected start audit failure");
              return invocation.callRealMethod();
            })
        .when(audit)
        .audit(any());
    var guarded = new MyBatisInstallationStore(mapper, audit, env.tx);
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture(T05PackageFixture.valid(id()), guarded, supervisor);
    assertThrows(
        IllegalStateException.class, () -> f.coordinator.advance(scope, f.row.operationId()));
    var claimed = store.get(scope, f.row.operationId());
    assertEquals(
        "PREPARING", store.attempt(scope, claimed.operationId(), claimed.attemptId()).phase());
    verify(supervisor, never()).start(any(), any(), any());
    var done = finish(f.coordinator, claimed.operationId());
    assertEquals(claimed.attemptId(), done.row().attemptId());
    assertEquals(PackageState.AVAILABLE, done.row().state());
    f.coordinator.close();
  }

  @Test
  void missingStartedEvidenceIsNotInterpretedAsPermissionToStartAgain() throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture(T05PackageFixture.valid(id()), store, supervisor);
    var row =
        store.claim(
            scope,
            f.row.operationId(),
            "t05-coordinator-host",
            "t05-coordinator-workspace",
            id(),
            f.coordinator.binding(),
            actor);
    var host = new HostWorkspace(f.root, row.ownerHostId(), "t05-coordinator-workspace");
    store.bindWorkspace(
        scope,
        row.operationId(),
        row.ownerHostId(),
        row.attemptId(),
        host.workspaceId(),
        host.fingerprint(),
        actor);
    store.beginEntry(scope, row.operationId(), row.ownerHostId(), row.attemptId(), actor);
    assertEquals(
        "ATTEMPT_WORKSPACE_MISSING",
        assertThrows(IOException.class, () -> f.coordinator.advance(scope, row.operationId()))
            .getMessage());
    assertEquals(PackageState.VALIDATING, store.get(scope, row.operationId()).state());
    assertEquals(1, env.store.activeUses(scope, row.sourceOperationId()).size());
    verify(supervisor, never()).start(any(), any(), any());
    f.coordinator.close();
  }

  Fixture fixture(byte[] bytes, InstallationStore target) throws Exception {
    return fixture(bytes, target, new ProcessSupervisor());
  }

  @Test
  void exactInstallUseLookupIsNotLimitedByTheObservationPage() throws Exception {
    var f = fixture(T05PackageFixture.valid(id()), store);
    var uses = new ArrayList<String>();
    boolean referencesCommitted = false;
    try {
      // The existing observation API intentionally returns only its first 101 rows.
      for (int i = 0; i < 102; i++) {
        uses.add(
            String.format(java.util.Locale.ROOT, "aaa-%s-reader-%03d", f.row.operationId(), i));
      }
      // Fixture setup is not the operation under test. Keep all real writes/audits but
      // commit the established set together instead of 102 separate network commits.
      env.tx.executeWithoutResult(
          status -> {
            for (String use : uses)
              env.store.acquire(
                  scope,
                  f.row.sourceOperationId(),
                  use,
                  "explicit-test-reader",
                  "RAW_MATERIAL_READ",
                  actor);
          });
      referencesCommitted = true;
      assertEquals(101, env.store.activeUses(scope, f.row.sourceOperationId()).size());
      assertTrue(
          env.store.activeUses(scope, f.row.sourceOperationId()).stream()
              .noneMatch(u -> u.useId().equals(f.row.materialUseId())));
      assertEquals(
          PackageState.AVAILABLE, finish(f.coordinator, f.row.operationId()).row().state());
      f.coordinator.close();
    } finally {
      if (referencesCommitted)
        env.tx.executeWithoutResult(
            status -> {
              for (String use : uses)
                env.store.release(scope, f.row.sourceOperationId(), use, actor);
            });
    }
  }

  @Test
  void runtimeFingerprintChangeBlocksBeforeClaimOrEntryLaunch() throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture(T05PackageFixture.valid(id()), store, supervisor);
    doReturn(PackageDigest.ofBytes(new byte[] {99})).when(supervisor).sdkDigest();
    var held = f.coordinator.advance(scope, f.row.operationId());
    assertEquals("VALIDATION_POLICY_OR_RUNTIME_MISMATCH", held.reason());
    assertEquals(PackageState.UPLOADED, store.get(scope, f.row.operationId()).state());
    verify(supervisor, never()).start(any(), any(), any());
    doCallRealMethod().when(supervisor).sdkDigest();
    assertEquals(PackageState.AVAILABLE, finish(f.coordinator, f.row.operationId()).row().state());
    f.coordinator.close();
  }

  @Test
  void durableCancellationBeforeEntryDoesNotExecuteAndReleasesProtection() throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f =
        fixture(
            "invalid but cancelled before validation".getBytes(StandardCharsets.UTF_8),
            store,
            supervisor);
    String request = id();
    var receipt =
        store.requestCancel(
            scope,
            actor,
            request,
            f.row.operationId(),
            f.row.materialUseId(),
            f.row.catalogGeneration(),
            "stop test");
    assertEquals(
        receipt,
        store.requestCancel(
            scope,
            actor,
            request,
            f.row.operationId(),
            f.row.materialUseId(),
            f.row.catalogGeneration(),
            "stop test"));
    var done = finish(f.coordinator, f.row.operationId());
    assertEquals(PackageState.REJECTED, done.row().state());
    assertEquals("INSTALL_CANCELLED", done.row().errorCode());
    assertTrue(env.store.activeUses(scope, done.row().sourceOperationId()).isEmpty());
    assertEquals(receipt, store.cancellation(scope, actor.actorId(), request));
    assertEquals(
        receipt,
        store.requestCancel(
            scope,
            actor,
            request,
            f.row.operationId(),
            f.row.materialUseId(),
            f.row.catalogGeneration(),
            "stop test"));
    assertThrows(
        AdmissionException.class,
        () ->
            store.requestCancel(
                scope,
                actor,
                request,
                f.row.operationId(),
                f.row.materialUseId(),
                f.row.catalogGeneration(),
                "changed request"));
    verify(supervisor, never()).start(any(), any(), any());
    store.revalidate(
        scope,
        actor,
        id(),
        done.row().operationId(),
        done.row().attemptId(),
        done.row().catalogGeneration(),
        done.row().binding(),
        "explicitly retry cancelled work");
    var resumed = store.get(scope, f.row.operationId());
    assertFalse(store.cancelRequested(scope, resumed.operationId(), resumed.materialUseId()));
    assertEquals(
        "STATIC_CHECKS_FAILED", finish(f.coordinator, resumed.operationId()).row().errorCode());
    f.coordinator.close();
  }

  @Test
  void cancellationAfterLaunchWaitsForActualTerminationBeforeCleanup() throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture(T05PackageFixture.slow(id()), store, supervisor);
    var pending = f.coordinator.advance(scope, f.row.operationId());
    assertFalse(pending.resourcesReleased());
    assertEquals(PackageState.VALIDATING, pending.row().state());
    var row = store.get(scope, f.row.operationId());
    store.requestCancel(
        scope,
        actor,
        id(),
        row.operationId(),
        row.materialUseId(),
        row.catalogGeneration(),
        "stop entry");
    var done = finish(f.coordinator, row.operationId());
    assertEquals("INSTALL_CANCELLED", done.row().errorCode());
    assertTrue(done.resourcesReleased());
    assertTrue(env.store.activeUses(scope, row.sourceOperationId()).isEmpty());
    verify(supervisor, times(1)).start(any(), any(), any());
    verify(supervisor, atLeastOnce()).cancel(any());
    f.coordinator.close();
  }

  @Test
  void cancellationAuditFailureDoesNotLeaveEffectiveIntent() throws Exception {
    var audits = spy(env.mapper);
    doThrow(new IllegalStateException("injected cancellation audit failure"))
        .when(audits)
        .audit(argThat(e -> e != null && e.eventType().equals("INSTALL_CANCEL_REQUESTED")));
    var guarded = new MyBatisInstallationStore(mapper, audits, env.tx);
    var f = fixture(T05PackageFixture.valid(id()), guarded);
    String request = id();
    assertThrows(
        IllegalStateException.class,
        () ->
            guarded.requestCancel(
                scope,
                actor,
                request,
                f.row.operationId(),
                f.row.materialUseId(),
                f.row.catalogGeneration(),
                "stop"));
    assertFalse(store.cancelRequested(scope, f.row.operationId(), f.row.materialUseId()));
    assertThrows(
        AdmissionException.class, () -> store.cancellation(scope, actor.actorId(), request));
    assertEquals(PackageState.AVAILABLE, finish(f.coordinator, f.row.operationId()).row().state());
    f.coordinator.close();
  }

  @Test
  void cancellationWinningTheCatalogLockPreventsAlreadySuccessfulEntryFromPublishing()
      throws Exception {
    var race = spy(store);
    doAnswer(
            invocation -> {
              Registration registration = invocation.getArgument(1);
              var row = store.get(scope, registration.operationId());
              store.requestCancel(
                  scope,
                  actor,
                  id(),
                  row.operationId(),
                  row.materialUseId(),
                  row.catalogGeneration(),
                  "cancel before publish");
              return invocation.callRealMethod();
            })
        .when(race)
        .publish(any(), any(), any());
    var f = fixture(T05PackageFixture.valid(id()), race);
    assertEquals(
        "INSTALL_CANCELLATION_PENDING",
        assertThrows(AdmissionException.class, () -> finish(f.coordinator, f.row.operationId()))
            .code());
    assertEquals(PackageState.VALIDATING, store.get(scope, f.row.operationId()).state());
    var done = finish(f.coordinator, f.row.operationId());
    assertEquals("INSTALL_CANCELLED", done.row().errorCode());
    assertNull(done.row().catalogUseId());
    var report =
        new io.gewu.platform.json.TransportJsonCodec()
            .read(done.row().reportJson(), InstallReport.class);
    assertTrue(
        report.checks().stream()
            .anyMatch(
                c ->
                    c.checkId().equals("entry.controlled-load") && c.status() == CheckStatus.PASS));
    f.coordinator.close();
  }

  @ParameterizedTest
  @ValueSource(strings = {"before-publication", "after-publication", "partial-cleanup"})
  void actualCoordinatorJvmExitRecoversSameAttemptWithoutExecutingPluginAgain(String cut)
      throws Exception {
    var supervisor = spy(new ProcessSupervisor());
    var f = fixture(T05PackageFixture.valid(id()), store, supervisor);
    Path policy =
        Files.writeString(temp.resolve(id() + ".policy"), scope.spaceId() + " " + f.row.digest());
    Path marker = temp.resolve(id() + ".crash");
    Path childTemp = Files.createDirectory(temp.resolve(id() + "-child-temp"));
    Path childErrors = temp.resolve(id() + "-child-stderr.log");
    var builder =
        new ProcessBuilder(
                RuntimeLayout.currentExplodedOrPlainJars().javaExecutable().toString(),
                "-Djava.io.tmpdir=" + childTemp,
                "-cp",
                System.getProperty(
                    "surefire.test.class.path", System.getProperty("java.class.path")),
                CoordinatorCrashFixture.class.getName(),
                System.getProperty("t02.connections"),
                f.root.toString(),
                scope.tenantId(),
                scope.orgId(),
                f.row.operationId(),
                policy.toString(),
                marker.toString(),
                cut)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(childErrors.toFile());
    String systemRoot = builder.environment().get("SystemRoot"),
        windir = builder.environment().get("WINDIR");
    builder.environment().clear();
    if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
    if (windir != null) builder.environment().put("WINDIR", windir);
    var child = builder.start();
    try {
      assertTrue(child.waitFor(35, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(66, child.exitValue(), "child failed; private diagnostics at " + childErrors);
      assertEquals(cut, Files.readString(marker));
      var pending = store.get(scope, f.row.operationId());
      assertEquals(
          cut.equals("before-publication") ? PackageState.VALIDATING : PackageState.AVAILABLE,
          pending.state());
      assertEquals(
          cut.equals("before-publication") ? 1 : 2,
          env.store.activeUses(scope, pending.sourceOperationId()).size());
      Path process =
          f.root
              .resolve(InstallationAttempt.directoryKey(pending.operationId(), pending.attemptId()))
              .resolve("process");
      assertTrue(Files.isRegularFile(process.resolve("exit.receipt")));
      if (cut.equals("partial-cleanup")) assertFalse(Files.exists(process.resolve("request.bin")));
      var done = finish(f.coordinator, pending.operationId());
      assertEquals(PackageState.AVAILABLE, done.row().state());
      assertEquals(pending.attemptId(), done.row().attemptId());
      assertTrue(done.resourcesReleased());
      verify(supervisor, never()).start(any(), any(), any());
      f.coordinator.close();
    } finally {
      if (child.isAlive()) {
        child.destroyForcibly();
        child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
      }
    }
  }

  Fixture fixture(byte[] bytes, InstallationStore target, ProcessSupervisor supervisor)
      throws Exception {
    return fixture(bytes, target, supervisor, null);
  }

  Fixture fixture(byte[] bytes, InstallationStore target, ProcessSupervisor supervisor, byte[] policy)
      throws Exception {
    var accepted =
        admission.begin(
            auth,
            new UploadRequest(
                new RequestIdentity(
                    new Identity(scope.spaceId()),
                    new Identity(actor.actorId()),
                    "PACKAGE_UPLOAD",
                    new Identity(id())),
                null,
                null));
    admission.receive(
        auth, scope.spaceId(), accepted.operationId().value(), new ByteArrayInputStream(bytes));
    var source = env.store.get(scope, accepted.operationId().value());
    Path root = Files.createDirectory(temp.resolve(id()));
    if (policy == null) policy = (scope.spaceId() + " " + source.digest()).getBytes(StandardCharsets.UTF_8);
    var coordinator =
        new InstallationCoordinator(
            target,
            env.store,
            env.objects,
            new HostWorkspace(root, "t05-coordinator-host", "t05-coordinator-workspace"),
            ValidationProfile.defaults(),
            policy,
            supervisor,
            "t05-coordinator-service",
            Duration.ofSeconds(10),
            4);
    var row =
        target.accept(
            scope,
            actor,
            id(),
            source.operationId(),
            new PackageDigest(source.digest()),
            coordinator.binding());
    operations.add(row.operationId());
    return new Fixture(coordinator, row, root);
  }

  InstallationCoordinator.Progress finish(InstallationCoordinator coordinator, String operation)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
    InstallationCoordinator.Progress progress;
    do {
      progress = coordinator.advance(scope, operation);
      if (progress.resourcesReleased()) return progress;
      Thread.sleep(25);
    } while (System.nanoTime() < deadline);
    fail("coordinator did not finish: " + progress.reason());
    return progress;
  }

  record Fixture(InstallationCoordinator coordinator, Installation row, Path root) {}

  static String id() {
    return UUID.randomUUID().toString();
  }
}
