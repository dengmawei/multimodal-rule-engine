package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.graph.application.ScenarioForms.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.*;
import io.gewu.examples.fields.*;
import io.gewu.examples.members.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PluginClassLoader;
import io.gewu.platform.workbench.graph.api.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.preview.trial.*;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.*;

/** 原包规划器、本机两阶段 HTTP 和工作台入口。授权目录、安装回执、事务端口均是受控样本。 */
public class ScenarioPlanningTest implements GraphPointBindings.Reader {
  private static final Identity SPACE = id("plant");
  private static final Revision REV = new Revision("1");
  private static final String USER = "Bearer " + "x".repeat(32);
  private final GraphActor actor = new GraphActor("tenant", "org", "plant", "alice", "service", Long.MAX_VALUE, true);
  private final GraphDraftStore drafts = mock(GraphDraftStore.class);
  private final GraphSaveCoordinator saves = mock(GraphSaveCoordinator.class);
  private final GraphSaveStore store = mock(GraphSaveStore.class);
  private final Map<String, OperatorPlanner> operators = Map.ofEntries(
      Map.entry("asset.input", new DataInput()), Map.entry("asset.associate", new SameAsset()),
      Map.entry("field.arithmetic", new Calculation()), Map.entry("relation.group", new RelationGroup()),
      Map.entry("collection.statistics", new SetStatistics()),
      Map.entry("gewu.industrial.window-statistics", new io.gewu.examples.window.WindowStatistics()),
      Map.entry("gewu.industrial.same-window", new io.gewu.examples.window.SameWindow()),
      Map.entry("condition.evaluate", new io.gewu.examples.conditions.NamedCondition()),
      Map.entry("alarm.sustained", new io.gewu.examples.alarm.SustainedAlarm()),
      Map.entry("statistics.alarm-event-mapping", new io.gewu.examples.alarmmapping.AlarmEventMapping()),
      Map.entry("statistics.event-count", new io.gewu.examples.eventcount.EventCount()),
      Map.entry("gewu.industrial.meter-delta", new io.gewu.examples.change.MeterDelta.Planner()),
      Map.entry("gewu.industrial.interval-report", new io.gewu.examples.metershift.ReportPlanner()),
      Map.entry("gewu.industrial.power-integral", new io.gewu.examples.power.PowerPlanner()));
  private final Map<String, String> digests = new TreeMap<>();
  private final Map<String, OperatorPlanner> planners = new HashMap<>(operators);
  private final List<PluginClassLoader> loaders = new ArrayList<>();
  @TempDir Path root;
  private GraphWorkbenchService service;
  private HttpServer server;
  private MultiRoleSnapshot snapshot;
  private AssetBindingSnapshot approvedSnapshot;
  private ScenarioWindowSource.Approval approval;
  private JsonNode directory;
  private String grants = "[]";
  java.util.function.Supplier<String> outputDirectory = () -> "[]";
  private boolean denied, overlap;
  private String calendarId = "line";
  private static Identity id(String value) { return new Identity(value); }

  @BeforeEach void start() throws Exception {
    operators.keySet().forEach(type -> digests.put(type, PackageDigest.ofBytes(type.getBytes(UTF_8)).value()));
    if (Boolean.getBoolean("scenario.archives")) {
      digests.clear();
      try (var paths = Files.walk(Path.of("../operator-examples"), 4)) {
        for (var path : paths.filter(p -> p.toString().endsWith(".zip") && p.getParent().endsWith("packages")
            && !p.toString().endsWith("-3.0.0.zip")).toList()) {
          try (var zip = new ZipFile(path.toFile())) {
            var manifest = GraphDocuments.read(new String(zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(), UTF_8));
            var type = string(manifest, "operatorType");
            if (!operators.containsKey(type)) continue;
            var entry = manifest.path("backend");
            var name = string(entry, "plannerClass");
            assertEquals(operators.get(type).getClass().getName(), name);
            var jar = root.resolve(type + ".jar");
            try (var input = zip.getInputStream(zip.getEntry(string(entry, "entryJar")))) {
              Files.copy(input, jar);
            }
            var loader = new PluginClassLoader(new URL[]{jar.toUri().toURL()});
            loaders.add(loader);
            var implementation = loader.loadClass(name).asSubclass(OperatorPlanner.class);
            assertSame(loader, implementation.getClassLoader());
            planners.put(type, implementation.getConstructor().newInstance());
            assertNull(digests.put(type, PackageDigest.ofBytes(Files.readAllBytes(path)).value()));
          }
        }
      }
      assertEquals(operators.keySet(), digests.keySet());
    }
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/internal/package-planning/spaces/plant/nodes", this::reply);
    server.start();
    var settings = new Properties();
    settings.setProperty("package-service-url", "http://127.0.0.1:" + server.getAddress().getPort());
    var packages = new HttpPackagePlanningClient(new PackageServiceLocator(settings, null),
        "z".repeat(32), Duration.ofSeconds(5));
    when(saves.authorize(USER, "plant", true)).thenReturn(actor);
    when(saves.authorize(USER, "plant", false)).thenReturn(actor);
    when(drafts.get(actor, "graph")).thenReturn(new GraphDraft("graph", "tenant", "org", "plant", "1",
        PreparedGraphSnapshot.empty("空白")));
    service = new GraphWorkbenchService(drafts, store, saves, packages, new GraphSemanticAnalyzer(),
        new StagePlanner(), null, Duration.ofSeconds(30), new GraphPointBindings(this, () -> "", outputDirectory),
        null, () -> grants,
        Optional.of((bearer, space, group, revision, digest) -> {
          assertEquals(USER, bearer);
          assertEquals(SPACE, space);
          return Optional.ofNullable(approval);
        }));
  }

  @AfterEach void stop() throws IOException {
    if (server != null) server.stop(0);
    for (var loader : loaders) loader.close();
  }

  private void reply(HttpExchange exchange) throws IOException {
    try (exchange) {
      assertEquals(USER, exchange.getRequestHeaders().getFirst("Authorization"));
      var raw = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
      var request = PackagePlanningWire.request(raw);
      var node = request.node();
      assertEquals(digests.get(node.operatorType()), node.packageDigest().value());
      var planner = planners.get(node.operatorType());
      var config = new ConfigurationJsonCodec().canonicalize(node.configJson());
      var view = new ConfigView(config.value());
      assertTrue(planner.validateConfig(view).valid(), node.operatorType() + config.json());
      var basis = new Basis(id("catalog"), id("verified"), node.packageDigest());
      var definition = new Definition(config.json(), config.fingerprint(), ((PortDescriber) planner).describePorts(view));
      var discovery = PackagePlanningWire.discoveryDigest(node, basis, definition);
      var context = new ResolveContext(node.nodeId(), REV, node.context().resources(),
          Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1", "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1"),
          new ResolveContext.Binding(node.packageDigest(), node.operatorType(), config.fingerprint()));
      var discover = request.phase() == PlanningWire.Phase.DISCOVER;
      Response result;
      try {
        result = new Response(PlanningWire.digest(raw), request.phase(), "OK", basis, discovery,
            discover ? definition : null, discover ? null : planner.resolve(context, view, request.inputs()), List.of());
      } catch (IllegalArgumentException invalid) {
        if (!"WINDOW_INPUT_MISMATCH".equals(invalid.getMessage())) throw invalid;
        result = new Response(PlanningWire.digest(raw), request.phase(), "WINDOW_INPUT_MISMATCH",
            null, null, null, null, List.of());
      }
      var body = PackagePlanningWire.write(result).getBytes(UTF_8);
      if (Files.exists(root.resolve("targets")) && !discover && node.nodeId().equals(id("calc")))
        Files.write(root.resolve("calc.json"), body);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
    } catch (RuntimeException | AssertionError error) {
      error.printStackTrace();
      throw error;
    }
  }

  @Override public BindingSnapshot read(String bearer, SnapshotRef ref, Duration remaining) {
    if (denied) return null;
    return approvedSnapshot == null ? snapshot : approvedSnapshot;
  }

  @Override public JsonNode directory(String bearer, Identity space) {
    assertEquals(USER, bearer);
    assertEquals(SPACE, space);
    return denied ? null : directory;
  }

  @Override public JsonNode metering(String bearer, Identity space, Identity group, AssetResourceRef ref) {
    if (denied) return null;
    if (ref == null) return json(Map.of("spaceId", "plant", "directoryRevision", "3",
        "target", Map.of("kind", "GROUP", "id", group.value()),
        "calendar", new WorkbenchMessages.Resource("plant", calendarId, "1", WorkbenchMessages.Origin.ASSET_INHERITED)));
    var codec = new MeteringResourceJsonCodec();
    if (ref.kind() == AssetResourceRef.Kind.METERING_SCOPE) {
      var meters = new ArrayList<MeteringScope.Point>();
      for (var asset : directory.path("assets")) {
        var member = string(asset, "assetId");
        meters.add(new MeteringScope.Point(id(member + ".reading"), MeteringScope.Direction.IMPORT, "kWh",
            MeteringScope.MultiplierOwner.SOURCE, BigDecimal.ONE,
            Set.of(id(overlap ? "P1" : member)), true, Set.of()));
      }
      return GraphDocuments.read(codec.writeScope(new MeteringScope(ref, 0, 86400000, meters)));
    }
    var shift = new ProductionCalendar.Shift(id("morning"), "白班", ProductionCalendar.Kind.SHIFT, 0, 86400000);
    var day = new ProductionCalendar.Day(LocalDate.ofEpochDay(0), false, List.of(shift));
    return GraphDocuments.read(codec.writeCalendar(new ProductionCalendar(ref, "UTC", LocalTime.MIDNIGHT,
        List.of(day), List.of())));
  }

  private static JsonNode json(Object value) { return GraphDocuments.read(write(value)); }

  private JsonNode request(Kind kind, String group, String... members) {
    return request(kind, group, kind.units(), members);
  }

  private JsonNode request(Kind kind, String group, Map<String, String> units, String... members) {
    var stream = new StreamRef(SPACE, id("sensors"), id("pumps"), REV, REV);
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, TemplatePoint>();
    var bindings = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    var roster = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var roles = new TreeMap<String, String>();
    var assets = new ArrayList<Object>();
    new TreeMap<>(units).forEach((role, unit) -> {
      if (kind.units().containsKey(role)) roles.put(role, role);
      fields.add(new PointField("properties." + role, id(role), ValueType.Primitive.FLOAT64, unit));
      templates.put(id(role), new TemplatePoint(id("pump." + role), id(role), ValueType.Primitive.FLOAT64, unit));
    });
    for (var member : members) {
      var points = new ArrayList<Object>();
      var mapping = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      roster.put(id(member), new MultiRoleSnapshot.Member(id("pump"), Map.of()));
      new TreeMap<>(units).forEach((role, unit) -> {
        String point = member + "." + role;
        String path = "properties." + role;
        mapping.put(id(role), new MultiRoleSnapshot.RoleBinding(stream,
            new Binding(id("raw." + point), id("d" + member), path, id(point), REV)));
        points.add(Map.of("pointCode", role, "businessPointId", point, "unit", unit, "type", "FLOAT64",
            "binding", Map.of("deviceId", "d" + member, "bindingRevision", "1", "fieldPath", path,
                "acquisitionPointId", "raw." + point, "stream", Map.of("spaceId", "plant", "streamId", "pumps",
                    "sourceInstanceId", "sensors", "streamRevision", "1", "parserRevision", "1"))));
      });
      bindings.put(id(member), mapping);
      assets.add(Map.of("assetId", member, "points", points));
    }
    snapshot = new AssetBindingSnapshotJsonCodec().freezeRoles(SPACE, id(group), REV,
        new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, stream, fields)), templates,
            Map.of(), roster, bindings));
    var digest = snapshot.ref().contentDigest().value();
    directory = json(Map.of("spaceId", "plant", "directoryRevision", "3", "assets", assets, "groups",
        List.of(Map.of("groupId", group, "revision", "1", "members", members, "snapshots",
            List.of(Map.of("revision", "1", "contentDigest", digest))))));
    var selection = new Selection(kind, group, roles, kind == Kind.METER ? "meters" : null,
        kind == Kind.METER ? "1" : null, kind == Kind.PRESSURE || kind == Kind.REALTIME ? digest : null);
    var pins = new TreeMap<String, Object>();
    for (var node : pattern(kind)) {
      var type = string(node, "operatorType");
      pins.put(type, Map.of("packageDigest", digests.get(type), "catalogGeneration", "1"));
    }
    var request = (ObjectNode) json(Map.of("selection", selection, "packages", pins, "saveId", "save",
        "expectedRevision", "1", "title", "场景"));
    request.putNull("template");
    return request;
  }

  public record WindowInput(JsonNode request, JsonNode directory, AssetBindingSnapshot snapshot, String digest) {}

  public record MeterInput(JsonNode request, GraphPointBindings.Reader reader, AssetBindingSnapshot snapshot,
                           String digest, String scopeDigest, String calendarDigest) {}

  /** 冻结同一测点的完整表底报文和两班一日。计量范围须覆盖日末右端的实测点。 */
  public static MeterInput meterInput(Map<String, String> installed, String revision) throws InterruptedException {
    var fixture = new ScenarioPlanningTest();
    fixture.digests.putAll(installed);
    var request = (ObjectNode) fixture.request(Kind.METER, "U01", "P101");
    request.put("expectedRevision", revision);
    var content = fixture.snapshot.content();
    var stream = content.streams().iterator().next();
    var fields = new ArrayList<>(stream.fields());
    for (var name : List.of("sampleId", "meter", "previousSample", "rollovers"))
      fields.add(new PointField("properties." + name, id(name),
          name.equals("rollovers") ? ValueType.Primitive.INT64 : ValueType.Primitive.STRING, "1"));
    var member = id("P101");
    var role = id("reading");
    var single = new AssetBindingSnapshotJsonCodec().freeze(id("U01"), REV,
        new DataStreamContract(1, stream.ref(), fields), content.componentRoles().get(role), List.of(member),
        Map.of(member, content.bindings().get(member).get(role).point()));
    ((ObjectNode) fixture.directory.at("/groups/0/snapshots/0")).put("contentDigest", single.ref().contentDigest().value());
    var reader = new GraphPointBindings.Reader() {
      public JsonNode directory(String bearer, Identity space) { return fixture.directory; }
      public BindingSnapshot read(String bearer, SnapshotRef ref, Duration remaining) {
        assertEquals(single.ref(), ref);
        return single;
      }
      public JsonNode metering(String bearer, Identity space, Identity group, AssetResourceRef ref) {
        if (ref == null) return fixture.metering(bearer, space, group, null);
        var codec = new MeteringResourceJsonCodec();
        if (ref.kind() == AssetResourceRef.Kind.METERING_SCOPE) {
          var point = new MeteringScope.Point(id("P101.reading"), MeteringScope.Direction.IMPORT, "kWh",
              MeteringScope.MultiplierOwner.SOURCE, BigDecimal.ONE, Set.of(member), true, Set.of());
          return GraphDocuments.read(codec.writeScope(new MeteringScope(ref, 0, 172800000, List.of(point))));
        }
        var first = new ProductionCalendar.Shift(id("early"), "早班", ProductionCalendar.Kind.SHIFT, 0, 43200000);
        var last = new ProductionCalendar.Shift(id("late"), "晚班", ProductionCalendar.Kind.SHIFT, 43200000, 86400000);
        var day = new ProductionCalendar.Day(LocalDate.ofEpochDay(0), false, List.of(first, last));
        return GraphDocuments.read(codec.writeCalendar(new ProductionCalendar(ref, "UTC", LocalTime.MIDNIGHT,
            List.of(day), List.of())));
      }
    };
    var selection = decode(request.get("selection").toString(), Selection.class);
    var assets = ScenarioAssets.load(new GraphPointBindings(reader), USER, SPACE, selection, Duration.ofSeconds(5));
    assertTrue(assets.issues().isEmpty());
    assertTrue(assets.matches(single));
    return new MeterInput(request, reader, single, assets.bindingDigest(),
        assets.resources().get("scope").contentDigest().value(), assets.resources().get("calendar").contentDigest().value());
  }

  public record PowerInput(JsonNode request, JsonNode directory, MultiRoleSnapshot snapshot, String digest) {}

  public static PowerInput powerInput(Map<String, String> installed, String revision) throws InterruptedException {
    var fixture = new ScenarioPlanningTest();
    fixture.digests.putAll(installed);
    var request = (ObjectNode) fixture.request(Kind.POWER, "U01",
        Map.of("inlet", "MPa", "outlet", "MPa", "temp", "℃", "power", "kW"), "P101", "P102");
    request.put("expectedRevision", revision);
    ((ObjectNode) request.get("selection")).put("snapshotDigest", fixture.snapshot.ref().contentDigest().value());
    var selection = decode(request.get("selection").toString(), Selection.class);
    var assets = ScenarioAssets.load(new GraphPointBindings(fixture), USER, SPACE, selection, Duration.ofSeconds(5));
    assertTrue(assets.matchesPower(fixture.snapshot));
    return new PowerInput(request, fixture.directory, fixture.snapshot, assets.bindingDigest());
  }

  /** 联验只借用新表单的测点目录与请求生成器。单角色冻结正文从相同绑定产生，修订由建图回执指定。 */
  public static WindowInput windowInput(Map<String, String> installed, String revision) throws InterruptedException {
    return temperatureInput(Kind.WINDOW, installed, revision);
  }

  public static WindowInput temperatureInput(Kind kind, Map<String, String> installed, String revision)
      throws InterruptedException {
    var fixture = new ScenarioPlanningTest();
    fixture.digests.putAll(installed);
    var request = (ObjectNode) fixture.request(kind, "U01", "P101", "P102");
    request.put("expectedRevision", revision);
    var role = id("temperature");
    var content = fixture.snapshot.content();
    var bindings = new HashMap<Identity, Binding>();
    content.bindings().forEach((member, roles) -> bindings.put(member, roles.get(role).point()));
    var single = new AssetBindingSnapshotJsonCodec().freeze(id("U01"), REV, content.streams().iterator().next(),
        content.componentRoles().get(role), List.of(id("P101"), id("P102")), bindings);
    ((ObjectNode) fixture.directory.at("/groups/0/snapshots/0")).put("contentDigest", single.ref().contentDigest().value());
    var selection = decode(request.get("selection").toString(), Selection.class);
    var assets = ScenarioAssets.load(new GraphPointBindings(fixture), USER, SPACE, selection, Duration.ofSeconds(5));
    assertTrue(assets.issues().isEmpty());
    assertTrue(assets.matches(single));
    return new WindowInput(request, fixture.directory, single, assets.bindingDigest());
  }

  private DraftInput draft(JsonNode request) throws InterruptedException {
    var result = service.applyForm(USER, "plant", "graph", request);
    assertTrue(result.diagnostics().isEmpty(), result.diagnostics().toString());
    var edit = result.edit();
    return input(edit.saveId(), edit.expectedRevision(), edit.title(), edit.graphJson(), edit.editorStateJson());
  }

  private void grant(DraftInput draft) {
    grants = write(List.of(new ScenarioPlanning.TimeGrant("plant", scope(draft.editorStateJson()).bindingDigest(),
        RuntimeWindow.ProgressSource.VERIFIED_MARKER, true, List.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1",
            "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE",
            "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP",
            "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP"))));
  }

  private GraphWorkbenchService.Preview preview(DraftInput draft) throws Exception {
    return service.preview(USER, "plant", "graph", draft);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(Kind.class)
  void plansEveryBranch(Kind kind) throws Exception {
    var request = request(kind, "U01", "P1", "P2");
    var draft = draft(request);
    grant(draft);
    var result = preview(draft);
    assertEquals("PRECHECKED", result.scenario().status(), result.analysis().diagnostics().toString());
    assertNull(result.analysis().plan());
    assertEquals("PARTIAL", result.analysis().status());
    assertEquals(2, result.scenario().members().size());
    assertEquals(pattern(kind).size(), result.analysis().nodes().size());
    assertFalse(result.scenario().capabilities().isEmpty());
    for (var node : result.analysis().nodes())
      assertTrue(node.ports().stream().anyMatch(p -> "OUTPUT".equals(p.direction()) && p.fields() != null));
    assertEquals(result.scenario().fingerprint(), preview(draft).scenario().fingerprint());
    verifyNoInteractions(store);
    if (Boolean.getBoolean("scenario.archives")) {
      var path = Files.createDirectories(Path.of("target/scenario-snapshots"));
      var edit = new Edit("save", "1", draft.title(), draft.graphJson(), draft.editorStateJson());
      Files.writeString(path.resolve(kind + ".json"), write(Map.of("request", request, "edit", edit,
          "scenario", result.scenario(), "analysisState", result.analysis().status())));
    }
  }

  @Test void clockGrantIsBoundToTheWholeInputAndUnknownClientFieldsAreRejected() throws Exception {
    var draft = draft(request(Kind.WINDOW, "U01", "P1", "P2"));
    assertEquals("RELIABLE_CUTOFF_REQUIRED", preview(draft).analysis().diagnostics().get(0).code());
    var strict = input("save", "1", "窗口", draft.graphJson().replace("TIMELY", "STRICT"), draft.editorStateJson());
    var issue = preview(strict).analysis().diagnostics().get(0);
    assertEquals("TRUSTED_PROGRESS_REQUIRED", issue.code());
    assertEquals("/policy", issue.fieldPath());
    grant(draft);
    assertEquals("PRECHECKED", preview(strict).scenario().status());
    var next = draft(request(Kind.WINDOW, "U02", "P3"));
    assertEquals("BLOCKED", preview(next).scenario().status());
    var editor = GraphDocuments.read(next.editorStateJson());
    ((ObjectNode) editor.get("scenarioPlan")).put("trustedProgress", true);
    assertThrows(RuntimeException.class, () -> scope(write(editor)));
  }

  @Test void missingPointAndWrongConnectionsLocateObjectAndEdge() throws Exception {
    var request = request(Kind.PRESSURE, "U01", "P1");
    var row = directory.path("assets").get(0).get("points").valueStream()
        .filter(p -> "outlet".equals(string(p, "pointCode"))).findFirst().orElseThrow();
    ((ObjectNode) row).remove("binding");
    var problem = service.applyForm(USER, "plant", "graph", request).diagnostics().get(0);
    assertEquals("POINT_MISSING", problem.code());
    assertEquals("/members/P1/points/outlet", problem.fieldPath());
    var draft = draft(request(Kind.PRESSURE, "U01", "P1"));
    var graph = GraphDocuments.read(draft.graphJson());
    ((ObjectNode) graph.get("edges").get(0).get("from")).put("portId", "outlet");
    var bad = input("save", "1", "错接", write(graph), draft.editorStateJson());
    var issue = preview(bad).analysis().diagnostics().get(0);
    assertEquals("SCENARIO_EDGE_MISMATCH", issue.code());
    assertEquals("join.inlet", issue.edgeId());
    assertEquals("inlet", issue.portId());
  }

  @Test void rejectsStaleGroupMissingHostCapabilityAndChangedWindowAtConsumer() throws Exception {
    var draft = draft(request(Kind.WINDOW, "U01", "P1", "P2"));
    grants = write(List.of(new ScenarioPlanning.TimeGrant("plant", scope(draft.editorStateJson()).bindingDigest(),
        RuntimeWindow.ProgressSource.VERIFIED_MARKER, true, List.of("KEYED_STATE_V1"))));
    assertEquals("MANAGED_COMBINATION_MISSING", preview(draft).analysis().diagnostics().get(0).code());
    grant(draft);
    var graph = GraphDocuments.read(draft.graphJson());
    var node = (ObjectNode) graph.path("nodes").get(1);
    node.put("configJson", string(node, "configJson").replace("10000", "20000"));
    var edited = input("save", "1", "改窗", write(graph), draft.editorStateJson());
    var rejected = preview(edited).analysis();
    assertEquals("INVALID", rejected.status());
    assertTrue(rejected.diagnostics().stream().anyMatch(i -> i.code().equals("WINDOW_INPUT_MISMATCH")));
    var problem = rejected.diagnostics().get(0);
    assertEquals("WINDOW_MISMATCH", problem.code());
    assertEquals("equal", problem.nodeId());
    assertEquals("/window", problem.fieldPath());
    request(Kind.WINDOW, "U01", "P2", "P1");
    assertEquals("PRECHECKED", preview(draft).scenario().status());
    request(Kind.WINDOW, "U01", "P2");
    assertEquals("GROUP_BINDINGS_CHANGED", preview(draft).analysis().diagnostics().get(0).code());
  }

  @Test void templateInheritsParametersButNeverTargetsOrLayout() throws Exception {
    var old = draft(request(Kind.POWER, "U01", "P1"));
    var editor = (ObjectNode) GraphDocuments.read(old.editorStateJson());
    editor.put("position", "old");
    ((ObjectNode) editor.get("scenarioPlan")).putArray("targets").addObject()
        .put("id", "old-output").put("bindingRevision", "2");
    var edit = input("save", "1", "编辑", old.graphJson(), write(editor));
    assertEquals("TARGET_SCOPE_DENIED", preview(edit).analysis().diagnostics().get(0).code());
    var graph = GraphDocuments.read(old.graphJson());
    var node = (ObjectNode) graph.get("nodes").get(0);
    var config = (ObjectNode) GraphDocuments.read(string(node, "configJson"));
    node.put("configJson", write(config.put("validForMillis", 7453)));
    var template = new PreparedGraphSnapshot("功率", write(graph), write(editor), "{}", "PARTIAL");
    when(drafts.snapshot(actor, "old", REV)).thenReturn(template);
    var request = (ObjectNode) request(Kind.POWER, "U02", "P2");
    request.set("template", json(Map.of("graphId", "old", "revision", "1")));
    var next = draft(request);
    assertTrue(next.graphJson().contains("7453"));
    assertFalse(next.editorStateJson().contains("old"));
    assertTrue(scope(next.editorStateJson()).targets().isEmpty());
    grant(next);
    assertEquals("PRECHECKED", preview(next).scenario().status());
    var conflict = input("save", "0", next.title(), next.graphJson(), next.editorStateJson());
    assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class, () -> preview(conflict)).code());
  }

  @Test void retargetRechecksCalendarMembersCoverageAndRevocation() throws Exception {
    var first = draft(request(Kind.METER, "U01", "P1", "P2"));
    grant(first);
    assertEquals("PRECHECKED", preview(first).scenario().status());
    var template = new PreparedGraphSnapshot("班报", first.graphJson(), first.editorStateJson(), "{}", "PARTIAL");
    when(drafts.snapshot(actor, "original", REV)).thenReturn(template);
    calendarId = "other";
    assertEquals("CALENDAR_VERSION_CHANGED", preview(first).analysis().diagnostics().get(0).code());
    var request = (ObjectNode) request(Kind.METER, "U02", "P3");
    request.set("template", json(Map.of("graphId", "original", "revision", "1")));
    var next = draft(request);
    assertFalse(next.graphJson().contains("line"));
    assertEquals("other", scope(next.editorStateJson()).calendar().resourceId());
    assertEquals("BLOCKED", preview(next).scenario().status());
    grant(next);
    var second = preview(next).scenario();
    assertEquals(List.of("P3"), second.members());
    assertEquals("PRECHECKED", second.status());
    denied = true;
    assertEquals(403, assertThrows(GraphException.class, () -> preview(next)).status());
    denied = false;
    overlap = true;
    var rejected = service.applyForm(USER, "plant", "graph", request(Kind.METER, "U01", "P1", "P2"));
    assertEquals("UNPROVEN_ADDITIVITY", rejected.diagnostics().get(0).code());
  }

  @Test void disconnectedDraftSavesOnlyAnInvalidProjectionAndReplaysOriginalIntent() throws Exception {
    var draft = draft(request(Kind.WINDOW, "U01", "P1"));
    grant(draft);
    var graph = GraphDocuments.read(draft.graphJson());
    ((ArrayNode) graph.get("edges")).removeAll();
    var edit = input("save", "1", "断线", write(graph), draft.editorStateJson());
    assertEquals("SCENARIO_EDGE_MISSING", preview(edit).analysis().diagnostics().get(0).code());
    when(saves.submit(eq(USER), eq(actor), eq("save"), eq("graph"), eq(REV), any(), anyList())).thenAnswer(call -> {
      PreparedGraphSnapshot row = call.getArgument(5);
      assertEquals("INVALID", row.analysisState());
      assertNull(GraphPlanStorage.plan(row.analysisJson()));
      var intent = new GraphSaveIntent("op", "tenant", "org", "plant", "alice", "service", "save", "graph",
          "1", row.fingerprint().value(), "COMMITTED", null, row.title(), row.graphJson(), row.editorStateJson(),
          row.analysisJson(), row.analysisState(), Long.MAX_VALUE);
      when(store.query(actor, "save")).thenReturn(intent);
      when(drafts.snapshot(actor, "graph", new Revision("2"))).thenReturn(row);
      return new GraphSaveCoordinator.Progress(intent, null);
    });
    assertEquals("2", service.save(USER, "plant", "graph", edit).resultRevision());
    assertEquals(edit.graphJson(), service.revision(USER, "plant", "graph", new Revision("2")).graphJson());
    denied = true;
    assertEquals("COMMITTED", service.save(USER, "plant", "graph", edit).phase());
    assertEquals("GRAPH_SAVE_REQUEST_CONFLICT",
        assertThrows(GraphException.class, () -> service.save(USER, "plant", "graph", draft)).code());
  }

  @Test void readsOriginalLegacyStringsIncludingUnknownPreciseData() throws Exception {
    try (var stream = getClass().getResourceAsStream("/workbench/v1/draft.json")) {
      var legacy = GraphDocuments.read(new String(stream.readAllBytes(), UTF_8));
      var row = new PreparedGraphSnapshot(string(legacy, "title"), string(legacy, "graphJson"),
          string(legacy, "editorStateJson"), write(legacy.get("analysis")), "PARTIAL");
      when(drafts.snapshot(actor, "temperature", new Revision("7"))).thenReturn(row);
      var view = service.revision(USER, "plant", "temperature", new Revision("7"));
      assertEquals(row.graphJson(), view.graphJson());
      assertEquals(row.editorStateJson(), view.editorStateJson());
      assertNull(scope(view.editorStateJson()));
    }
  }

  /** 故意把真实统计包错配到来源位置。服务端选包仍必须通过逐边输入检查。 */
  private JsonNode incompatibleWindowSource() {
    var request = request(Kind.WINDOW, "U01", "P1");
    var point = id("temperature");
    var field = "properties.temperature";
    var stream = new DataStreamContract(1, new StreamRef(SPACE, id("sensors"), id("pumps"), REV, REV),
        List.of(new PointField(field, point, ValueType.Primitive.FLOAT64, "℃")));
    approvedSnapshot = new AssetBindingSnapshotJsonCodec().freeze(id("U01"), REV, stream,
        new TemplatePoint(id("pump.temperature"), point, ValueType.Primitive.FLOAT64, "℃"), List.of(id("P1")),
        Map.of(id("P1"), new Binding(id("raw.P1.temperature"), id("dP1"), field, id("P1.temperature"), REV)));
    var type = "gewu.industrial.window-statistics";
    var binding = new GraphPackageBinding(digests.get(type), type, 1);
    approval = new ScenarioWindowSource.Approval(binding, write(pattern(Kind.WINDOW).get(0).path("config")),
        new io.gewu.platform.plan.ExecutionPlan.Connector(id("wrong"), approvedSnapshot.ref().contentDigest()),
        approvedSnapshot.ref());
    return request;
  }

  @Test void approvedPinDoesNotReplaceARealSourceOrGrantAccessAfterRevocation() throws Exception {
    var draft = draft(incompatibleWindowSource());
    grant(draft);
    assertEquals(3, draft.graph().nodes().size());
    assertTrue(draft.graph().edges().contains(SOURCE_EDGE));
    assertEquals("DISCARD_AUDITED", draft.terminals().get(0).mode().name());
    var rejected = preview(draft).analysis();
    assertEquals("INVALID", rejected.status());
    assertTrue(rejected.diagnostics().stream().anyMatch(issue -> "INPUT_CARDINALITY".equals(issue.code())
        && "source".equals(issue.nodeId())), rejected.diagnostics().toString());

    var graph = GraphDocuments.read(draft.graphJson());
    ((ObjectNode) graph.path("nodes").get(2)).put("catalogGeneration", "2");
    var changed = input("save", "1", draft.title(), write(graph), draft.editorStateJson());
    assertEquals("SCENARIO_TRIAL_SOURCE_MISMATCH", preview(changed).analysis().diagnostics().get(0).code());
    approval = null;
    var problem = preview(draft).analysis().diagnostics().get(0);
    assertEquals("SCENARIO_TRIAL_SOURCE_MISMATCH", problem.code());
    assertEquals("/nodes/source", problem.fieldPath());
    assertEquals("GRAPH_CONFIGURATION_NOT_ADMITTED",
        assertThrows(GraphException.class, () -> service.save(USER, "plant", "graph", draft)).code());
  }

  @Test void refusesStaleSnapshotAndMissingAuditTerminal() throws Exception {
    var request = incompatibleWindowSource();
    var draft = draft(request);
    var graph = (ObjectNode) GraphDocuments.read(draft.graphJson());
    graph.remove("terminals");
    var changed = input("save", "1", draft.title(), write(graph), draft.editorStateJson());
    assertEquals("SCENARIO_TERMINAL_INVALID", preview(changed).analysis().diagnostics().get(0).code());
    var binding = (ObjectNode) directory.path("assets").get(0).path("points").get(0).path("binding");
    binding.put("bindingRevision", "2");
    assertEquals("SCENARIO_TRIAL_BINDING_CHANGED", assertThrows(GraphException.class, () -> draft(request)).code());
  }

  @Test void fullAlarmCounterNeverBecomesAThreeNodeTrial() throws Exception {
    var draft = draft(request(Kind.ALARM, "U01", "P1", "P2"));
    grant(draft);
    var result = preview(draft);
    assertEquals(4, result.analysis().nodes().size());
    assertEquals("PRECHECKED", result.scenario().status());
    var issue = result.analysis().diagnostics().get(0);
    assertEquals("SCENARIO_TRIAL_CHAIN_UNSUPPORTED", issue.code());
    assertEquals("mapping", issue.nodeId());
    assertEquals("WARNING", issue.severity());
    var graph = GraphDocuments.read(draft.graphJson());
    ((ArrayNode) graph.path("nodes")).remove(3);
    var truncated = input("save", "1", draft.title(), write(graph), draft.editorStateJson());
    assertEquals("BLOCKED", preview(truncated).scenario().status());
  }

  @Test void evenStoredFingerprintCannotSubstituteForCurrentAuthorizationAndProofs() throws Exception {
    var draft = draft(incompatibleWindowSource());
    grant(draft);
    // 模拟残留的服务端标记。即使有该字段，也必须重新核准原件，不能仅按字段存在放行。
    var original = draft.withAnalysis("PARTIAL", Map.of("status", "PARTIAL", "diagnostics", List.of(),
        "scenarioTrialFingerprint", approval.snapshot().contentDigest().value()));
    var revision = new Revision("2");
    when(drafts.get(actor, "graph")).thenReturn(new GraphDraft("graph", "tenant", "org", "plant", "2", original));
    when(drafts.snapshot(actor, "graph", revision)).thenReturn(original);
    assertFalse(service.revision(USER, "plant", "graph", revision).analysis().has("scenarioTrialFingerprint"));
    var other = new GraphActor("tenant", "org", "plant", "bob", "service", Long.MAX_VALUE, true);
    assertEquals(403, assertThrows(GraphException.class, () ->
        service.recheckScenarioTrial(USER, other, "graph", revision, original)).status());
    assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class, () ->
        service.recheckScenarioTrial(USER, actor, "graph", REV, original)).code());

    var permissions = mock(HttpPackageGraphClient.class);
    when(permissions.authorizeDebug(USER, "plant", true)).thenReturn(actor);
    var preparation = mock(GraphRunPreparation.class);
    var catalog = new TrialCatalog(root, preparation, drafts, Optional.of(service));
    var trials = new IsolatedTrials(permissions, catalog, mock(IsolatedTrials.Store.class), Clock.systemUTC());
    var ref = new WorkbenchMessages.GraphRef("plant", "graph", "2");
    approval = null;
    assertEquals("SCENARIO_TRIAL_PLAN_CHANGED",
        assertThrows(GraphException.class, () -> trials.plan(USER, "plant", ref)).code());
    denied = true;
    assertEquals(403, assertThrows(GraphException.class, () -> trials.plan(USER, "plant", ref)).status());
    verifyNoInteractions(preparation);
  }

  @Test void savedPreflightCannotBeUsedAsTrialMaterial() throws Exception {
    var draft = draft(request(Kind.WINDOW, "U01", "P1", "P2"));
    grant(draft);
    assertEquals("PRECHECKED", preview(draft).scenario().status());
    assertEquals(2, draft.bindings().size());
    var mvc = savedScenario(Kind.WINDOW, draft.bindings(), "save");
    var graph = "/api/workbench/spaces/plant/graphs/graph";
    var edit = new Edit("save", "1", draft.title(), draft.graphJson(), draft.editorStateJson());
    mvc.perform(post(graph + "/saves").header("Authorization", USER).contentType("application/json").content(write(edit)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.resultRevision").value("2"));
    mvc.perform(get(graph + "/revisions/2").header("Authorization", USER)).andExpect(status().isOk())
        .andExpect(jsonPath("$.graphJson").value(draft.graphJson()))
        .andExpect(jsonPath("$.editorStateJson").value(draft.editorStateJson()));
    mvc.perform(get(graph + "/revisions/2/isolated-trial-plan").header("Authorization", USER))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("GRAPH_PLAN_NOT_VALID"));
  }

  // 仅联验夹具在启动时预置授权。浏览器表单不能提交能力或可信进度。
  void browser(Kind kind) throws Exception {
    var request = request(kind, "U01", "P1", "P2");
    var original = draft(request);
    grant(original);
    ScenarioPortsBrowserFixture.run(root, savedScenario(kind, original.bindings(), null), request, USER);
  }

  // 只读身份只能取原稿。让预检与保存请求走控制器的授权拒绝路径，不由代理代答。
  void windowPanel(String metric) throws Exception {
    var request = request(Kind.WINDOW, "U01", "P1", "P2");
    var original = draft(request);
    grant(original);
    var reader = "Bearer " + "r".repeat(32);
    var readOnly = new GraphActor("tenant", "org", "plant", "reader", "service", Long.MAX_VALUE, false);
    when(saves.authorize(reader, "plant", false)).thenReturn(readOnly);
    when(saves.authorize(reader, "plant", true)).thenThrow(new GraphException("GRAPH_WRITE_FORBIDDEN", 403));
    when(drafts.snapshot(actor, "graph", REV)).thenReturn(PreparedGraphSnapshot.empty("空白"));
    when(drafts.snapshot(readOnly, "graph", REV)).thenReturn(PreparedGraphSnapshot.empty("空白"));
    ScenarioPortsBrowserFixture.run(root, savedScenario(Kind.WINDOW, original.bindings(), null), request,
        USER, metric, reader);
  }

  void targetsBrowser() throws Exception {
    var request = request(Kind.PRESSURE, "U01", "P101", "P102");
    var original = draft(request);
    grant(original);
    when(saves.authorize(USER, "plant", true)).thenAnswer(call -> {
      if (Files.exists(root.resolve("revoked"))) throw new GraphException("ACCESS_DENIED", 403);
      return actor;
    });
    Files.createFile(root.resolve("targets"));
    ScenarioPortsBrowserFixture.run(root, savedScenario(Kind.PRESSURE, original.bindings(), null), request, USER);
  }

  private org.springframework.test.web.servlet.MockMvc savedScenario(
      Kind kind, List<GraphPackageBinding> bindings, String expectedId) throws Exception {
    when(saves.submit(eq(USER), eq(actor), expectedId == null ? anyString() : eq(expectedId),
        eq("graph"), eq(REV), any(), anyList())).thenAnswer(call -> {
      PreparedGraphSnapshot row = call.getArgument(5);
      assertEquals("PARTIAL", row.analysisState());
      assertNull(GraphPlanStorage.plan(row.analysisJson()));
      assertFalse(GraphDocuments.read(row.analysisJson()).has("scenarioTrialFingerprint"));
      if (kind == Kind.WINDOW)
        assertEquals("SCENARIO_TRIAL_SOURCE_REQUIRED",
            GraphDocuments.read(row.analysisJson()).path("diagnostics").get(0).path("code").asString());
      assertEquals(bindings, call.<List<GraphPackageBinding>>getArgument(6));
      when(drafts.snapshot(actor, "graph", new Revision("2"))).thenReturn(row);
      when(drafts.get(actor, "graph")).thenReturn(new GraphDraft("graph", "tenant", "org", "plant", "2", row));
      var intent = new GraphSaveIntent("op", "tenant", "org", "plant", "alice", "service", call.getArgument(2), "graph",
          "1", row.fingerprint().value(), "COMMITTED", null, row.title(), row.graphJson(), row.editorStateJson(),
          row.analysisJson(), row.analysisState(), Long.MAX_VALUE);
      return new GraphSaveCoordinator.Progress(intent, null);
    });
    var permissions = mock(HttpPackageGraphClient.class);
    when(permissions.authorizeDebug(USER, "plant", true)).thenReturn(actor);
    var catalog = new TrialCatalog(root, mock(GraphRunPreparation.class), drafts, Optional.of(service));
    var trials = new IsolatedTrials(permissions, catalog, mock(IsolatedTrials.Store.class), Clock.systemUTC());
    return MockMvcBuilders.standaloneSetup(new GraphWorkbenchController(service, null, null, Optional.empty()),
        new IsolatedTrialController(trials)).build();
  }
}
