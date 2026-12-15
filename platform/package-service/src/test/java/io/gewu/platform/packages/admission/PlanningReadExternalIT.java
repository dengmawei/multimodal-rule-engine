package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.bootstrap.PackageServiceApplication;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.lifecycle.application.PackageRemovalCoordinator;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.planning.*;
import io.gewu.platform.packages.planning.persistence.*;
import io.gewu.platform.packages.preview.persistence.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.json.PlanningWire;
import io.gewu.platform.verifier.PlanningProcess;
import io.gewu.platform.verifier.RuntimeLayout;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** 真实安装、原材料、目录和引用事务。测试直接调用包服务内部用例，尚未经过工作台 HTTP。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(120)
class PlanningReadExternalIT {
  Path root;
  final Scope scope = new Scope("planning-read-test", "org-" + id());
  final AuditActor actor = new AuditActor("planner-author", "planner-workbench");
  final ValidationProfile profile = ValidationProfile.defaults();
  final Clock clock = Clock.systemUTC();
  ExternalEnvironment env;
  PlanningReadMapper reads;
  MyBatisPlanningReadStore store;
  InstallationStore catalog;
  MyBatisCatalogLifecycleStore lifecycle;
  MyBatisPackageRemovalStore removals;
  MyBatisPreviewGrantStore previews;
  PlanningReadStore.Owner owner;
  PlanningProcess process;

  @BeforeAll void setup(@TempDir Path testRoot) throws Exception {
    root = testRoot;
    env = new ExternalEnvironment(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try (var conn = env.ds.getConnection();
         var source = getClass().getResourceAsStream("/db/migration/V017__package_planning_read.sql");
         var migration = new InputStreamReader(Objects.requireNonNull(source), StandardCharsets.UTF_8)) {
      var runner = new ScriptRunner(conn);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      runner.runScript(migration);
    }
    var sessions = new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    var installations = sessions.getMapper(InstallationMapper.class);
    catalog = new MyBatisInstallationStore(installations, env.mapper, env.tx);
    reads = sessions.getMapper(PlanningReadMapper.class);
    store = new MyBatisPlanningReadStore(reads, env.mapper, installations, env.tx, clock, "planning-test-host-service");
    lifecycle = new MyBatisCatalogLifecycleStore(sessions.getMapper(CatalogLifecycleMapper.class), installations, env.mapper, env.tx);
    removals = new MyBatisPackageRemovalStore(sessions.getMapper(PackageRemovalMapper.class), installations, env.mapper, env.tx);
    previews = new MyBatisPreviewGrantStore(sessions.getMapper(PreviewGrantMapper.class), installations, env.mapper, env.tx);
    var host = new HostWorkspace(Files.createDirectory(root.resolve("planning-host")), "planning-host", "planning-workspace");
    var current = ProcessHandle.current();
    owner = new PlanningReadStore.Owner(host.fingerprint().value(), current.pid(),
        current.info().startInstant().orElseThrow().toString());
    process = PlanningProcess.currentExplodedOrPlainJars();
  }

  @AfterAll void close() throws Exception { if (env != null) env.close(); }

  @Test void plansTheInstalledDigestAndRetainsExactEvidenceAfterReleasingTheObjectRead() throws Exception {
    var installed = install();
    try {
      var service = planner(installed, store, env.objects);
      try (var session = prepare(service, installed)) {
        var proof = session.provenance();
        assertEquals(installed.attemptId(), proof.validationAttemptId());
        assertEquals(installed.catalogGeneration(), proof.catalogGeneration());
        assertEquals(catalog.attempt(scope, installed.operationId(), installed.attemptId()).inventoryDigest(),
            proof.inventoryDigest());
        var row = reads.find(scope, proof.readId());
        assertTrue(row.released());
        assertTrue(env.store.materialUse(scope, installed.sourceOperationId(), row.readId()).released());
        var discovered = session.planner().discover(Duration.ofSeconds(10));
        assertEquals("OK", discovered.code());
        assertEquals("temperature-out", discovered.ports().ports().get(0).portId());
        var resolved = session.planner().resolve(new InputContracts(Map.of()), Duration.ofSeconds(10));
        assertEquals("OK", resolved.code());
        assertEquals(proof.digest(), resolved.resolved().packageDigest());
      }
    } finally { remove(installed); }
  }

  @Test void readsAndEnforcesTheInstalledFixedDefinitionWithoutCallerPorts() throws Exception {
    var installed = T08InstalledFixture.install(env, catalog, scope, actor, root, PackageState.AVAILABLE,
        T05PackageFixture.fixedPlanning(id()));
    try (var session = prepare(planner(installed, store, env.objects), installed)) {
      var discovered = session.planner().discover(Duration.ofSeconds(10));
      assertEquals("OK",discovered.code());
      assertEquals(PortContract.OutputRule.FIXED,discovered.ports().require("temperature-out").outputRule());
      var resolved = session.planner().resolve(new InputContracts(Map.of()), Duration.ofSeconds(10));
      assertEquals("OK",resolved.code());
      assertEquals(new Identity("fixed-temperature"),resolved.resolved().outputContracts().get("temperature-out").contractId());
      assertTrue(reads.find(scope, session.provenance().readId()).released());
    } finally { remove(installed); }
  }

  @Test void rejectsStaleBindingsUnknownScopesAndMismatchedSdkEvidence() throws Exception {
    var installed = install();
    try {
      var binding = binding(installed);
      error("CATALOG_GENERATION_CONFLICT", () -> store.acquire(scope, actor, id(),
          new PlanningReadStore.Binding(binding.operatorType(), binding.digest(), binding.catalogGeneration() + 1),
          owner, process.sdkDigest(), deadline()));
      error("PLANNING_SDK_MISMATCH", () -> store.acquire(scope, actor, id(), binding, owner,
          PackageDigest.ofBytes(new byte[]{1}), deadline()));
      error("CATALOG_NOT_FOUND", () -> store.acquire(new Scope("another-tenant", "another-org"), actor, id(),
          binding, owner, process.sdkDigest(), deadline()));
      error("IDENTITY_EXPIRED", () -> store.acquire(scope, actor, id(), binding, owner, process.sdkDigest(), clock.millis()));
      lifecycle.disable(scope, actor, id(), binding.digest(), binding.catalogGeneration(), "验证禁用状态拒绝规划");
      error("CATALOG_NOT_AVAILABLE", () -> prepare(planner(installed, store, env.objects), installed));
      assertEquals(1, env.mapper.uses(scope, installed.sourceOperationId()));
    } finally { remove(installed); }
  }

  @Test void realRemovalWaitsForTheActualObjectStream() throws Exception {
    var installed = install();
    var removal = new AtomicReference<String>();
    var closeObserved = new AtomicBoolean();
    ObjectStore observed = decorate(original -> new FilterInputStream(original.stream()) {
      @Override public int read(byte[] bytes, int offset, int length) throws IOException {
        if (removal.get() == null) {
          var operation = removals.accept(scope, actor, id(), new PackageDigest(installed.digest()),
              installed.catalogGeneration(), "验证在途规划读保护");
          removal.set(operation.operationId());
          assertEquals("DRAINING", removalDriver().advance(scope, operation.operationId()).status());
          assertEquals(2, env.mapper.uses(scope, installed.sourceOperationId()));
        }
        return super.read(bytes, offset, length);
      }
      @Override public void close() throws IOException {
        try { assertEquals(2, env.mapper.uses(scope, installed.sourceOperationId())); }
        finally { super.close(); }
        closeObserved.set(true);
      }
    });
    try (var session = prepare(planner(installed, store, observed), installed)) {
      assertTrue(closeObserved.get());
      assertEquals("REMOVED", removalDriver().advance(scope, removal.get()).status());
      assertTrue(reads.find(scope, session.provenance().readId()).released());
      // 移除后宿主快照仍能完成原准入的计算。产物始终绑定旧代次，后续保存必须再次裁决。
      assertEquals("OK", session.planner().discover(Duration.ofSeconds(10)).code());
    }
  }

  @Test void aLostAcquireReplyNeverOpensAndALostReleaseReplyReconcilesTheSameRead() throws Exception {
    var installed = install();
    var fault = new AtomicReference<>("ACQUIRE");
    var opening = new AtomicInteger();
    var acquired = new AtomicReference<String>();
    var authority = new PlanningReadStore() {
      public Admitted acquire(Scope scope, AuditActor actor, String id, Binding binding, Owner owner,
          PackageDigest sdkDigest, long deadline) {
        var result = store.acquire(scope, actor, id, binding, owner, sdkDigest, deadline);
        acquired.set(id);
        if (fault.compareAndSet("ACQUIRE", "NONE")) throw new IllegalStateException("acquire reply lost");
        return result;
      }
      public void release(Scope scope, String id, Owner owner) {
        store.release(scope, id, owner);
        if (fault.compareAndSet("RELEASE", "NONE")) throw new IllegalStateException("release reply lost");
      }
      public List<Read> pending(String host, String after, int limit) { return store.pending(host, after, limit); }
    };
    try {
      var service = planner(installed, authority, decorate(original -> {
        opening.incrementAndGet();
        return original.stream();
      }), 1);
      assertEquals("acquire reply lost", assertThrows(IllegalStateException.class, () -> prepare(service, installed)).getMessage());
      assertTrue(reads.find(scope, acquired.get()).released());
      assertEquals(0, opening.get());
      fault.set("RELEASE");
      assertEquals("release reply lost", assertThrows(IllegalStateException.class, () -> prepare(service, installed)).getMessage());
      var settled = acquired.get();
      assertTrue(reads.find(scope, settled).released());
      assertEquals(1, opening.get());
      error("PLANNING_READER_BUSY", () -> prepare(service, installed));
      service.recoverClosedReads(32);
      assertTrue(env.store.materialUse(scope, installed.sourceOperationId(), settled).released());
      try (var session = prepare(service, installed)) {
        assertNotEquals(settled, session.provenance().readId());
      }
    } finally { remove(installed); }
  }

  @Test void theSameProcessCannotSettleAnUnconfirmedStreamClose() throws Exception {
    var installed = install();
    var closedByFixture = new AtomicBoolean();
    var observed = decorate(original -> new FilterInputStream(original.stream()) {
      @Override public void close() throws IOException {
        super.close();
        closedByFixture.set(true);
        throw new IOException("close result lost after real stream closed");
      }
    });
    try {
      var service = planner(installed, store, observed, 1);
      assertEquals("close result lost after real stream closed",
          assertThrows(IOException.class, () -> prepare(service, installed)).getMessage());
      var pending = store.pending(owner.hostFingerprint(), null, 32).stream()
          .filter(row -> row.sourceOperationId().equals(installed.sourceOperationId())).findFirst().orElseThrow();
      try {
        service.recoverClosedReads(32);
        assertFalse(reads.find(scope, pending.readId()).released());
        error("PLANNING_READER_BUSY", () -> prepare(service, installed));
      } finally {
        // 夹具亲自收到物理关闭完成，再向用例隐藏结果。只以该实际证据清理本轮测试材料。
        assertTrue(closedByFixture.get());
        store.release(scope, pending.readId(), owner);
      }
    } finally { remove(installed); }
  }

  @Test void onlyTheOriginalLocalProcessExitCanSettleAnAbandonedUse() throws Exception {
    var installed = install();
    var javaExecutable = ProcessHandle.current().info().command().orElseThrow();
    var sleeper = root.resolve("PlanningReadOwner.java");
    Files.writeString(sleeper, "class PlanningReadOwner { public static void main(String[] a) throws Exception { Thread.sleep(60000); } }");
    var child = new ProcessBuilder(javaExecutable, sleeper.toString()).redirectErrorStream(true).start();
    var readId = id();
    try {
      var origin = new PlanningReadStore.Owner(owner.hostFingerprint(), child.pid(),
          child.info().startInstant().orElseThrow().toString());
      store.acquire(scope, actor, readId, binding(installed), origin, process.sdkDigest(), deadline());
      var replacement = planner(installed, store, env.objects);
      replacement.recoverClosedReads(32);
      assertFalse(reads.find(scope, readId).released());
      error("PLANNING_READ_OWNER_MISMATCH", () -> store.release(scope, readId, owner));
      child.destroyForcibly();
      assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
      try (var app = startPackagePlanning(installed)) {
        assertNotNull(app.getBean(InstalledNodePlanner.class));
        long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!reads.find(scope, readId).released() && System.nanoTime() < until) Thread.sleep(100);
        assertTrue(reads.find(scope, readId).released());
      }
    } finally {
      if (child.isAlive()) child.destroyForcibly();
      remove(installed);
    }
  }

  private InstalledNodePlanner.Session prepare(InstalledNodePlanner service, Installation installed) throws IOException {
    var context = new ResolveContext(new Identity("temperature"), new Revision("1"), Map.of(), Set.of("PORT_DISCOVERY_V1"));
    return service.prepare(scope, actor, binding(installed), deadline(), context, "{}", Defaults.APPLY_DIRECT_LITERALS,
        new ValidationContext(new Identity(id()), root, () -> false));
  }

  private ConfigurableApplicationContext startPackagePlanning(Installation installed) throws Exception {
    var directory = Files.createDirectory(root.resolve(id()));
    var policy = Files.writeString(directory.resolve("trust.txt"), scope.spaceId() + " " + installed.digest());
    var identity = new Properties();
    String prefix = "account." + actor.actorId() + ".";
    identity.putAll(Map.of("mode", "ISOLATED_TEST", "accounts", actor.actorId(),
        prefix + "tokenHash", TestIdentityRealm.hash(id()), prefix + "expiresAt", Instant.now().plusSeconds(600).toString(),
        prefix + "grantCount", "1", prefix + "grant.0.tenant", scope.tenantId(), prefix + "grant.0.org", scope.orgId(),
        prefix + "grant.0.permissions", "READ"));
    var identities = save(directory.resolve("identity.properties"), identity);
    var runtime = RuntimeLayout.currentExplodedOrPlainJars();
    var settings = new Properties();
    settings.putAll(Map.of("host.id", "planning-host", "workspace.id", "planning-workspace",
        "workspace.directory", root.resolve("planning-host").toString(), "trust.file", policy.toString(),
        "service.actor", "planning-test-host-service", "runtime.java", runtime.javaExecutable().toString(),
        "runtime.verifier", runtime.verifier().toString(), "runtime.contracts", runtime.contracts().toString(),
        "runtime.sdk", runtime.sdk().toString()));
    var installation = save(directory.resolve("installation.properties"), settings);
    for (var entry : Map.of("runtime.contract-json", PlanningWire.class,
        "runtime.jackson-annotations", com.fasterxml.jackson.annotation.JsonProperty.class,
        "runtime.jackson-core", tools.jackson.core.JsonParser.class,
        "runtime.jackson-databind", tools.jackson.databind.ObjectMapper.class).entrySet())
      settings.setProperty(entry.getKey(), Path.of(entry.getValue().getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    var planning = save(directory.resolve("planning.properties"), settings);
    return new SpringApplicationBuilder(PackageServiceApplication.class).profiles("t02-isolated-test")
        .web(WebApplicationType.NONE).run("--spring.main.banner-mode=off", "--spring.cloud.discovery.enabled=false",
            "--gewu.t02.enabled=true", "--gewu.t02.connections-file=" + System.getProperty("t02.connections"),
            "--gewu.t02.identity-file=" + identities, "--gewu.t02.temp-directory=" + directory.resolve("upload"),
            "--gewu.t05.enabled=true", "--gewu.t05.runtime-file=" + installation, "--gewu.package-planning.enabled=true",
            "--gewu.package-planning.runtime-file=" + planning, "--gewu.package-planning.recovery-delay-millis=100");
  }

  private static Path save(Path file, Properties properties) throws IOException {
    try (var out = Files.newBufferedWriter(file)) { properties.store(out, "isolated validation setup"); }
    return file;
  }

  private InstalledNodePlanner planner(Installation row, PlanningReadStore authority, ObjectStore objects) throws IOException {
    return planner(row, authority, objects, 2);
  }

  private InstalledNodePlanner planner(Installation row, PlanningReadStore authority, ObjectStore objects, int capacity) throws IOException {
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream((scope.spaceId() + " " + row.digest()).getBytes(StandardCharsets.UTF_8)));
    return new InstalledNodePlanner(authority, objects, new PackageNodePlanner(profile, trust, process, 10_000),
        profile, owner, clock, capacity);
  }

  private ObjectStore decorate(java.util.function.Function<ObjectStore.Stored, InputStream> wrap) {
    return new ObjectStore() {
      public Receipt put(String key, Path data, long size, String digest) { throw new AssertionError(); }
      public void delete(String key, String version) { throw new AssertionError(); }
      public Stored open(String key, String version) throws IOException {
        var original = env.objects.open(key, version);
        return new Stored(wrap.apply(original), original.size(), original.versionId(), original.etag());
      }
    };
  }

  private Installation install() throws Exception {
    return T08InstalledFixture.install(env, catalog, scope, actor, root, PackageState.AVAILABLE,
        T05PackageFixture.planning(id()));
  }

  private PlanningReadStore.Binding binding(Installation row) {
    return new PlanningReadStore.Binding("example.test.counter", new PackageDigest(row.digest()), row.catalogGeneration());
  }

  private PackageRemovalCoordinator removalDriver() {
    return new PackageRemovalCoordinator(removals, previews, env.objects);
  }

  private void remove(Installation row) throws IOException {
    var latest = catalog.get(scope, row.operationId());
    var removal = removals.accept(scope, actor, id(), new PackageDigest(row.digest()),
        latest.catalogGeneration(), "本轮原材料规划验收清理");
    assertEquals("REMOVED", removalDriver().advance(scope, removal.operationId()).status());
  }

  private long deadline() { return clock.millis() + 30_000; }
  private static String id() { return UUID.randomUUID().toString(); }
  private static void error(String code, org.junit.jupiter.api.function.Executable action) {
    assertEquals(code, assertThrows(AdmissionException.class, action).code());
  }
}
