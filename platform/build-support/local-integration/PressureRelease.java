package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.control.client.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.persistence.SamplingRuleMapper;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** 回环联验。用户、图版本查询和包引用由夹具提供，资产、控制、Worker 与交付使用实际实现。 */
public final class PressureRelease {
  private static final String TOKEN = "Bearer " + UUID.randomUUID();
  private static final Identity SPACE = new Identity("plant");
  private static final List<String> PUMPS = List.of("P101", "P102");
  private final AssetManagement.Access access = new AssetManagement.Access(SPACE, true, Long.MAX_VALUE);
  private final Map<String, PackageDigest> archives = new TreeMap<>();
  private final Path root, evidence;
  private final List<PointLifecycle.Receipt> receipts = new ArrayList<>();
  private final IdentityProof host = new IdentityProof("worker", "session", PackageDigest.ofBytes(
      "release-sdk".getBytes(UTF_8)).value());
  private SamplingLifecycle service;
  private SamplingRuleMapper db;
  private DataStreamContract stream;
  private String graph;
  private GraphDraftStore drafts;
  private final GraphActor editor = new GraphActor("tenant", "org", "plant", "operator", "service", Long.MAX_VALUE, true);

  private PressureRelease(Path root, Path evidence) throws Exception {
    this.root = root;
    this.evidence = evidence;
    for (var item : Map.of("asset.input", "asset-input", "asset.associate", "same-asset",
        "field.arithmetic", "field-arithmetic", "gewu.result.publish", "result-output").entrySet()) {
      var name = item.getValue();
      var file = Path.of("operator-examples", name.equals("result-output") ? "result-output/target/result-output.zip"
          : "field-calculation/target/packages/" + name + "-2.0.0.zip");
      var digest = PackageDigest.ofBytes(Files.readAllBytes(file));
      Files.copy(file, root.resolve(digest.value().substring(7) + ".zip"));
      archives.put(item.getKey(), digest);
    }
  }

  private Properties settings(String role) throws Exception {
    var settings = new Properties();
    try (var in = Files.newInputStream(root.resolve(role + ".properties"))) { settings.load(in); }
    return settings;
  }

  private MultiRoleSnapshot seed(AssetCatalog catalog) throws Exception {
    var assets = catalog.management();
    stream = new DataStreamJsonCodec().readStream(Files.readString(Path.of(
        "contract-json/src/test/resources/source-catalog/v1/local/stream.json"))
        .replace("plant-a", "plant").replace("kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ", "sensors")
        .replace("pump-pressure", "pumps"));
    var group = new Identity("G1");
    var scope = new ReadScope(SPACE, Set.of(group));
    var grant = new AssetCatalog.Grant(scope, true, true);
    assets.template(access, "pump", "0", "泵", List.of(new Spec("pump.inlet", "入口", "inlet", "FLOAT64", "MPa"),
        new Spec("pump.outlet", "出口", "outlet", "FLOAT64", "MPa")));
    var origin = new Origin("plant", "pumps", "1", "1", "sensors");
    var members = new HashMap<Identity, MultiRoleSnapshot.Member>();
    for (var pump : PUMPS) {
      var device = "D" + pump.substring(1);
      catalog.register(grant, stream, new Identity(device), Map.of(
          "properties.inlet", new Identity(device + ".inlet"), "properties.outlet", new Identity(device + ".outlet")));
      assets.asset(access, pump, "0", pump, "pump", "1",
          List.of(new Inherited("pump.inlet", pump + ".inlet"), new Inherited("pump.outlet", pump + ".outlet")));
      assets.bind(access, pump, "1", pump + ".inlet", origin, device + ".inlet", device, "properties.inlet");
      assets.bind(access, pump, "2", pump + ".outlet", origin, device + ".outlet", device, "properties.outlet");
      members.put(new Identity(pump), new MultiRoleSnapshot.Member(new Identity("pump"), Map.of()));
    }
    assets.members(access, "G1", "0", PUMPS);
    var selection = new RoleSelection(Map.of(new Identity("inlet"), new Identity("pump.inlet"),
        new Identity("outlet"), new Identity("pump.outlet")), Map.of(), members);
    var ref = assets.freezeRoles(access, group, new Revision("1"), new Revision("1"), selection);
    return (MultiRoleSnapshot) catalog.readAny(scope, ref);
  }

  private JsonNode read(String file) throws Exception {
    return ControlJson.read(Files.readAllBytes(evidence.resolve(file + ".json")), JsonNode.class);
  }

  private SamplingResources save(MultiRoleSnapshot frozen, String draft, String expected) throws Exception {
    return ReleaseTrial.save(frozen, archives, read("targets").toString(), read(draft),
        evidence.resolve(draft + "-plan.json"), drafts, editor, graph, expected);
  }

  // 以真实命令确定材料路径及响应身份。固定 Worker 通过 HTTP 读取本轮 ZIP，并重新核对摘要。
  private WorkerPreparationAuthority worker(PreparationLedger ledger, HttpServer packages, ExecutionPlan plan) {
    var worker = mock(WorkerPreparationAuthority.class);
    var capabilities = new HashSet<String>();
    plan.nodes().forEach(n -> capabilities.addAll(n.resolved().requiredCapabilities()));
    when(worker.identity()).thenReturn(host);
    when(worker.pointHost()).thenAnswer(i -> new PointAdmission.Host(host, capabilities, ledger.availableSlots()));
    var material = new PackageMaterialClient("http://127.0.0.1:" + packages.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
    var loader = new PassiveOperatorLoader(root, material, null, host.sdkDigest());
    when(worker.prepare(any())).thenAnswer(i -> {
      Command command = i.getArgument(0);
      for (var binding : command.bindings()) {
        packages.createContext("/internal/package-runs/spaces/plant/references/" + binding.referenceId() + "/material",
            exchange -> {
              try (exchange) {
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "application/octet-stream");
                headers.set("X-Gewu-Run-Id", command.runId());
                headers.set("X-Gewu-RunSpec-Fingerprint", command.runSpecFingerprint());
                headers.set("X-Gewu-Package-Digest", binding.packageDigest());
                headers.set("X-Gewu-Catalog-Generation", binding.catalogGeneration());
                headers.set("X-Gewu-Validation-Attempt", binding.validationAttemptId());
                headers.set("X-Gewu-Validated-Sdk", host.sdkDigest());
                var bytes = Files.readAllBytes(root.resolve(binding.packageDigest().substring(7) + ".zip"));
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
              }
            });
      }
      return ledger.prepare(command.commandId(), command.sessionId(), command.runId(), command.digest(),
          () -> loader.open(command));
    });
    when(worker.query(any())).thenAnswer(i -> {
      Command c = i.getArgument(0);
      return ledger.find(c.commandId(), c.sessionId());
    });
    when(worker.prepareUnits(any())).thenAnswer(i -> ledger.prepareUnits(i.getArgument(0)));
    when(worker.activate(any())).thenAnswer(i -> ledger.activate(i.getArgument(0)));
    when(worker.close(any())).thenAnswer(i -> {
      Command c = i.getArgument(0);
      return ledger.close(c.commandId(), c.sessionId(), c.runId(), c.digest());
    });
    return worker;
  }

  private SamplingLifecycle.Head head() {
    return ControlJson.read(db.state("plant", graph).getBytes(UTF_8), SamplingLifecycle.Head.class);
  }

  private void command(Action action, ExecutionPlan plan, String revision, String instance) {
    var key = action.name().toLowerCase(Locale.ROOT);
    Intent intent;
    if (action == Action.STOP) {
      var state = head().state();
      intent = new Intent(key, action, revision, null, null, null, state.operation(), state.operation(),
          state.run().version(), Long.toString(state.epoch()));
    } else {
      var fingerprint = plan.planFingerprint().value();
      var request = new RunStart.Command("check", graph, graph, "1", fingerprint);
      assertEquals(action == Action.START ? "STARTABLE" : "PUBLISHABLE",
          service.preview(TOKEN, "plant", request, PointAdmission.Phase.valueOf(action.name())).code());
      intent = new Intent(key, action, revision, graph, "1", fingerprint, null, null, null, null);
    }
    var reply = service.submit(TOKEN, "plant", intent, 0);
    assertEquals("CONFIRMED", reply.phase(), reply.reason());
    assertEquals(instance, reply.instance());
    assertEquals(reply, service.query(TOKEN, "plant", key, intent.operationId(), intent.graphId()));
    receipts.add(reply);
  }

  private void run(HttpServer packages) throws Exception {
    try (var control = ControlPersistence.dataSource(settings("control"));
         var asset = ControlPersistence.dataSource(settings("asset"));
         var workbench = ControlPersistence.dataSource(settings("workbench"));
         var ledger = new PreparationLedger(host, 2)) {
      var catalog = new AssetCatalog(asset);
      var assets = catalog.management();
      var snapshot = seed(catalog);
      var revision = assets.directory(access).directoryRevision();
      var browser = new ProcessBuilder("node", "tests/acceptance/pressure-release.mjs", evidence.toString(), revision)
          .directory(Path.of("workbench-ui").toFile()).inheritIO().start();
      assertEquals(0, browser.waitFor());
      var intent = read("form").get("intent");
      assertEquals(revision, intent.get("scopeRevision").asString());
      var create = intent.get("create").values().stream().map(JsonNode::asString).toList();
      assertEquals(PUMPS, create);
      assertTrue(intent.get("excluded").isEmpty());
      var mapper = new SqlSessionTemplate(GraphDraftPersistence.sessions(workbench)).getMapper(GraphDraftMapper.class);
      drafts = new MyBatisGraphDraftStore(mapper, new TransactionTemplate(new DataSourceTransactionManager(workbench)),
          java.time.Clock.systemUTC());
      graph = drafts.create(editor, "create", "两泵压差").graphId();
      var resources = save(snapshot, "form", "0");
      assertEquals(create, resources.outputs().get("point").create());
      var published = ReleaseTrial.stored(drafts.snapshot(editor, graph, new Revision("1")));
      var frozen = ExecutionPlanCodec.freeze(published);
      var auth = mock(HttpRunPreparationAuthority.class);
      when(auth.authorize(TOKEN, "plant")).thenReturn(new RunStart.Actor(
          "tenant", "org", "plant", "operator", "service", Long.MAX_VALUE));
      when(auth.authorizeAssets(TOKEN, "plant")).thenReturn(access);
      when(auth.acquired(any(), any())).thenReturn(true);
      when(auth.sampling(eq(TOKEN), any(), any(), anyBoolean())).thenAnswer(i -> {
        RunStart.Command requested = i.getArgument(2);
        assertEquals(graph, requested.graphId());
        var saved = i.<Boolean>getArgument(3)
            ? drafts.snapshot(editor, graph, new Revision(requested.graphRevision()))
            : drafts.get(editor, graph).snapshot();
        return new HttpRunPreparationAuthority.SamplingExport(ExecutionPlanCodec.freeze(ReleaseTrial.stored(saved)), resources);
      });
      // 联验进程合并了三个服务的类路径，控制库只允许扫描控制服务自己的 Mapper。
      var configuration = new org.apache.ibatis.session.Configuration();
      configuration.setMapUnderscoreToCamelCase(true);
      configuration.setArgNameBasedConstructorAutoMapping(true);
      var factory = new org.mybatis.spring.SqlSessionFactoryBean();
      factory.setConfiguration(configuration);
      factory.setDataSource(control);
      factory.setMapperLocations(new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
          .getResources("file:control-service/target/classes/mapper/*Mapper.xml"));
      db = new SqlSessionTemplate(factory.getObject()).getMapper(SamplingRuleMapper.class);
      var protection = new SamplingProtection(auth, catalog, assets, new PointDependencyGuard(assets),
          () -> "plant/worker/" + host.sdkDigest());
      service = new SamplingLifecycle(db, new TransactionTemplate(new DataSourceTransactionManager(control)),
          protection, worker(ledger, packages, published), "plant");

      command(Action.PUBLISH, published, "0", "IDLE");
      assertNull(head().gate());
      var owner = SamplingProtection.evidence(head().state().published()).publication();
      assertEquals(2, assets.production().boundWrites(access, owner).size());
      command(Action.START, published, "1", "RUNNING");
      var gate = head().gate();
      var activation = ledger.activation(gate.commandId());
      assertEquals(gate.permits(), activation.permits());
      assertEquals(2, activation.outputs().size());

      // 运行中保存另一个映射，之后所有检查必须仍能由原版引用通过。
      assertEquals(resources, save(snapshot, "edit", "1"));
      assertEquals("2", drafts.get(editor, graph).revision());
      var current = ReleaseTrial.stored(drafts.get(editor, graph).snapshot());
      assertEquals(published, ReleaseTrial.stored(drafts.snapshot(editor, graph, new Revision("1"))));
      assertNotEquals(published.planFingerprint(), current.planFingerprint());
      var trial = new ReleaseTrial(root, evidence, graph, snapshot, published, current);
      ReleasePartitions.verify(ledger, activation, published, stream, snapshot, evidence,
          permit -> service.withPermit(TOKEN, host, permit, () -> {}), trial);
      assertEquals(frozen, head().state().run().frozen());
      assertEquals(frozen, head().state().published().frozen());
      command(Action.STOP, published, "2", "STOPPED");
      assertNull(head().gate());
      assertThrows(IllegalStateException.class, () -> ledger.activation(gate.commandId()));
      assertThrows(RunStartException.class, () ->
          service.withPermit(TOKEN, host, gate.permits().get(0), () -> fail("stopped")));
      assertEquals("BOUND", assets.production().query(access, owner));
      Files.writeString(evidence.resolve("release.json"), ControlJson.write(Map.of("commands", receipts,
          "snapshot", snapshot.ref(), "outputs", activation.outputs(), "archives", archives,
          "original", published.planFingerprint(), "draft", current.planFingerprint(),
          "after", head().state().published().fingerprint(), "bindingAfterStop", "BOUND")));
    }
  }

  public static void main(String[] args) throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    try {
      new PressureRelease(Path.of(args[0]), Path.of(args[1])).run(server);
      System.out.println("PASS pressure release");
    } finally {
      server.stop(0);
    }
  }
}
