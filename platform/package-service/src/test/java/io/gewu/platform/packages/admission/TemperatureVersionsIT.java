package io.gewu.platform.packages.admission;

import static io.gewu.platform.packages.admission.GraphReferenceExternalIT.*;
import static io.gewu.platform.packages.installation.domain.VersionDecision.Action.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.planning.*;
import io.gewu.platform.packages.planning.persistence.MyBatisPlanningReadStore;
import io.gewu.platform.packages.references.application.RunMaterialReader;
import io.gewu.platform.packages.references.domain.*;
import io.gewu.platform.packages.references.persistence.MyBatisRunReferenceStore;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 真实 MySQL、对象存储、受控验证和规划 JVM。导出的是验证后的运行原材料与绑定，供 Worker 独立复验。 */
class TemperatureVersionsIT {
  private final GraphReferenceExternalIT db = new GraphReferenceExternalIT();
  private final JsonMapper json = JsonMapper.builder().build();
  private final Path output = Path.of("target/temperature-versions");
  private final Clock clock = Clock.systemUTC();
  private final String planId = id(), runId = id();
  private final AuditActor controller = new AuditActor("graph-author", "control");
  private final Map<String, Installation> packages = new LinkedHashMap<>();
  private final Map<String, GraphPackageReference> plans = new LinkedHashMap<>();
  private final Map<String, RunPackageReference> runs = new LinkedHashMap<>();
  private final List<ResolvedNode> nodes = new ArrayList<>();
  private MyBatisRunReferenceStore runStore;
  private InstalledNodePlanner planner;
  private RunMaterialReader reader;
  private AssetBindingSnapshot snapshot;
  private ObjectNode draft;
  private String fingerprint;

  @Test @Timeout(240)
  void upgradeDoesNotRetargetExistingPlansOrRuns(@TempDir Path temp) throws Exception {
    db.temp = temp;
    try {
      db.setup();
      Files.createDirectories(output);
      prepareResources();
      install("input", "point-input-1.0.0");
      install("associate", "member-association-1.0.0");
      install("mean", "set-mean-1.0.0");
      install("output", "result-output-1.0.0");
      install("upgrade", "set-mean-1.0.1");
      prepareHost();

      var old = packages.get("mean");
      var upgrade = packages.get("upgrade");
      error("VERSION_NOT_LISTED", () -> db.acquire(db.request(old)));
      error("VERSION_TRANSITION_CONFLICT", () -> decide(old, RECOMMEND));
      for (var row : packages.values()) decide(row, LIST);
      decide(old, RECOMMEND);
      assertEquals(VersionDecision.Selection.RECOMMENDED, selection(old));

      for (var role : List.of("input", "associate", "mean", "output")) {
        var node = resolve(role, packages.get(role));
        nodes.add(node);
        Files.writeString(output.resolve(role + ".json"), ResolvedNodeJson.write(node));
      }
      fingerprint = PackageDigest.ofBytes(nodes.stream().map(ResolvedNodeJson::write)
          .reduce("", String::concat).getBytes(UTF_8)).value();
      for (var role : List.of("input", "associate", "mean", "output")) {
        var row = packages.get(role);
        var plan = db.acquire(plan(row, row.attemptId()));
        assertEquals(PackageReference.Purpose.PLAN, plan.publicReference().purpose());
        plans.put(role, plan);
        runs.put(role, run(row, runId));
      }

      decide(upgrade, RECOMMEND);
      assertEquals(VersionDecision.Selection.LISTED, selection(old));
      assertEquals(VersionDecision.Selection.RECOMMENDED, selection(upgrade));
      decide(old, RESTRICT);
      assertEquals(VersionDecision.Selection.RESTRICTED, selection(old));
      error("VERSION_NOT_LISTED", () -> db.acquire(db.request(old)));
      error("VERSION_NOT_LISTED", () -> db.acquire(plan(old, old.attemptId())));
      error("VERSION_NOT_LISTED", () -> run(old, id()));
      error("VERSION_NOT_LISTED", () -> resolve("mean", old));
      error("CATALOG_VALIDATION_ATTEMPT_CONFLICT", () -> db.acquire(plan(upgrade, old.attemptId())));
      var selected = db.acquire(db.request(upgrade));
      assertEquals(upgrade.digest(), selected.digest());
      assertEquals(upgrade.digest(), resolve("mean", upgrade).packageDigest().value());
      db.store.close(db.scope, db.actor.serviceActor(), selected.referenceId());

      var references = new ArrayList<Map<String,Object>>();
      for (var role : plans.keySet()) {
        var row = packages.get(role);
        var plan = plans.get(role);
        var run = runs.get(role);
        assertEquals(plan, db.store.get(db.scope, db.actor.serviceActor(), plan.referenceId()));
        assertEquals(run, runStore.get(db.scope, controller.serviceActor(), run.referenceId()));
        assertEquals(plan.validationAttemptId(), run.validationAttemptId());
        assertEquals(plan.digest(), run.digest());
        assertEquals(plan.catalogGeneration(), run.catalogGeneration());

        var archive = output.resolve(role + ".zip");
        reader.send(db.scope, "worker", run.referenceId(), deadline(), (ref, sdk, length, bytes) -> {
          assertEquals(run, ref);
          assertEquals(row.sdkDigest(), sdk.value());
          assertEquals(length, Files.copy(bytes, archive, StandardCopyOption.REPLACE_EXISTING));
          assertEquals(row.digest(), PackageDigest.ofBytes(Files.readAllBytes(archive)).value());
        });
        references.add(Map.of("role", role, "plan", plan, "run", run, "sdkDigest", row.sdkDigest(),
            "version", manifest(row).packageVersion(), "packageId", manifest(row).packageId(),
            "validationReport", json.readTree(row.reportJson())));
        assertEquals("RELEASED", runStore.close(db.scope, controller.serviceActor(), run.referenceId()).state());
        assertEquals("ACTIVE", db.store.get(db.scope, db.actor.serviceActor(), plan.referenceId()).state());
        assertEquals("RELEASED", db.store.close(db.scope, db.actor.serviceActor(), plan.referenceId()).state());
      }
      for (var row : packages.values()) db.remove(row);
      Files.writeString(output.resolve("references.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(references));
    } finally {
      if (db.env != null) db.env.close();
    }
  }

  private void install(String role, String artifact) throws Exception {
    byte[] archive = Files.readAllBytes(Path.of("../operator-examples/group-temperature/target/packages", artifact + ".zip"));
    var row = T08InstalledFixture.installArchive(db.env, db.catalog, db.scope, db.actor, db.temp,
        InstallContracts.PackageState.AVAILABLE, archive);
    assertEquals(artifact, manifest(row).packageId() + "-" + manifest(row).packageVersion());
    assertEquals(PackageDigest.ofBytes(archive).value(), row.digest());
    assertEquals(HostFingerprint.sdk().value(), row.sdkDigest());
    packages.put(role, row);
  }

  private void prepareHost() throws Exception {
    var policy = packages.values().stream().map(row -> db.scope.spaceId() + " " + row.digest() + "\n")
        .reduce("", String::concat);
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream(policy.getBytes(UTF_8)));
    var process = ProcessHandle.current();
    var owner = new PlanningReadStore.Owner(PackageDigest.ofBytes(id().getBytes(UTF_8)).value(),
        process.pid(), process.info().startInstant().orElseThrow().toString());
    var reads = new MyBatisPlanningReadStore(db.reads, db.env.mapper, db.installations, db.env.tx, clock, "packages");
    var profile = ValidationProfile.defaults();
    planner = new InstalledNodePlanner(reads, db.env.objects,
        new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000), profile, owner, clock, 2);
    runStore = new MyBatisRunReferenceStore(db.runMapper, db.installations, db.env.mapper, db.env.tx, clock);
    reader = new RunMaterialReader(reads, db.runMapper, db.env.objects, owner, trust, HostFingerprint.sdk(), db.temp, clock, 2);
  }

  private void prepareResources() throws IOException {
    draft = (ObjectNode) json.readTree(Files.readString(Path.of(
        "../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json")));
    var ref = new SnapshotRef(new Identity("plant-a"), new Identity("G1"), new Revision("1"),
        new PackageDigest(draft.at("/snapshot/contentDigest").asString()));
    var codec = new AssetBindingSnapshotJsonCodec();
    var original = codec.read(Files.readString(Path.of(
        "../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json")), ref,
        new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
    var stream = original.stream().ref();
    var source = new DataStreamContract.StreamRef(new Identity(db.scope.spaceId()), stream.sourceInstanceId(),
        stream.streamId(), stream.streamRevision(), stream.parserRevision());
    // 按本轮真实隔离空间重新冻结，不能用离线 plant-a 的授权跨空间读取。
    snapshot = codec.freeze(ref.groupId(), ref.revision(), new DataStreamContract(1, source, original.stream().fields()),
        original.template(), original.members(), original.bindings());
    Files.writeString(output.resolve("snapshot.json"), codec.write(snapshot));
    ((ObjectNode) draft.get("snapshot")).put("spaceId", db.scope.spaceId())
        .put("contentDigest", snapshot.ref().contentDigest().value());
  }

  private ResolvedNode resolve(String role, Installation row) throws Exception {
    var config = (ObjectNode) draft.at("/nodes/" + role + "/config");
    var resources = new HashMap<Identity, ResourceSnapshot>();
    if (role.equals("input") || role.equals("associate")) {
      config.set("snapshot", draft.get("snapshot"));
      resources.put(snapshot.ref().groupId(), PointResources.relation(snapshot, Set.of("group.read", "stream.read")));
    }
    if (role.equals("output")) {
      var target = new Identity("A");
      resources.put(target, new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
          PackageDigest.ofBytes("A/7".getBytes(UTF_8)), new ObjectValue(Map.of("bindingRevision", new TextValue("7"))),
          Set.of("result.publish")));
    }
    var context = new ResolveContext(new Identity(role), new Revision("1"), resources, Set.of("KEYED_STATE_V1"));
    var binding = new PlanningReadStore.Binding(manifest(row).operatorType(), new PackageDigest(row.digest()), row.catalogGeneration());
    try (var session = planner.prepare(db.scope, db.actor, binding, deadline(), context, config.toString(),
        Defaults.PRESERVE_MISSING, new ValidationContext(new Identity(id()), db.temp, () -> false))) {
      assertEquals(row.attemptId(), session.provenance().validationAttemptId());
      var limit = Duration.ofSeconds(15);
      var discovery = session.planner().discover(limit);
      assertEquals("OK", discovery.code(), discovery::toString);
      Map<String,List<InputContracts.Binding>> inputs = new HashMap<>();
      if (!role.equals("input")) {
        var upstream = nodes.get(List.of("associate","mean","output").indexOf(role));
        var edge = upstream.outputContracts().entrySet().iterator().next();
        var port = discovery.ports().ports().stream().filter(p -> p.direction() == PortContract.Direction.INPUT)
            .findFirst().orElseThrow();
        inputs.put(port.portId(), List.of(new InputContracts.Binding(new Identity("edge-" + role),
            upstream.nodeId(), edge.getKey(), edge.getValue())));
      }
      var result = session.planner().resolve(new InputContracts(inputs), limit);
      assertEquals("OK", result.code(), result::toString);
      return result.resolved();
    }
  }

  private void decide(Installation row, VersionDecision.Action action) {
    String request = id();
    var receipt = db.lifecycle.decide(db.scope, db.actor, request, new PackageDigest(row.digest()),
        row.catalogGeneration(), action, "核对验证报告与版本");
    assertEquals(receipt, db.lifecycle.decide(db.scope, db.actor, request, new PackageDigest(row.digest()),
        row.catalogGeneration(), action, "核对验证报告与版本"));
  }

  private VersionDecision.Selection selection(Installation row) {
    return db.catalog.selections(db.scope, db.catalog.catalogEntries(db.scope, null, 20)).get(row.digest());
  }

  private Manifest manifest(Installation row) { return new ManifestJsonCodec().read(row.manifestJson()); }
  private long deadline() { return clock.millis() + 60000; }

  private GraphReferenceStore.Acquire plan(Installation row, String attempt) {
    return new GraphReferenceStore.Acquire(id(), id(), planId, row.digest(), manifest(row).operatorType(),
        row.catalogGeneration(), attempt);
  }

  private RunPackageReference run(Installation row, String run) {
    return runStore.acquire(db.scope, controller, new RunReferenceStore.Acquire(id(), id(), run, fingerprint,
        row.digest(), manifest(row).operatorType(), row.catalogGeneration(), row.attemptId()), deadline());
  }
}
