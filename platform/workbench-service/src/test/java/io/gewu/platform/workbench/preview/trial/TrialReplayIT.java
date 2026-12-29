package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.api.IsolatedTrialController;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static io.gewu.platform.workbench.preview.trial.TrialFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 服务端受控样本走完整编译、发行包和回调；仅替代鉴权、已保存图读取与报告数据库。 */
public class TrialReplayIT {
  @TempDir Path root;
  static final String BASE = "/api/workbench/spaces/plant";
  static final String PATH = BASE + "/graphs/g";
  static final String AUTH = "Bearer " + "t".repeat(40);
  static final GraphRef GRAPH = new GraphRef("plant", "g", "1");
  static final GraphActor ACTOR = new GraphActor("tenant","org","plant","tester","service",Long.MAX_VALUE,true);
  static final WorkbenchJsonCodec CODEC = new WorkbenchJsonCodec();
  final HttpPackageGraphClient permissions = mock(HttpPackageGraphClient.class);
  final GraphDraftStore drafts = mock(GraphDraftStore.class);
  final GraphSaveStore saves = mock(GraphSaveStore.class);
  final PackageGraphClient references = mock(PackageGraphClient.class);
  final GraphRunPreparation preparation = new GraphRunPreparation(drafts, saves, references, null);
  final Map<String, IsolatedTrials.Evidence> reports = new HashMap<>();
  String revision = "1";

  @org.springframework.web.servlet.config.annotation.EnableWebMvc
  public static class Web {}

  /** 专项在独立回环端口装配真实 MVC，Worker 端从另一个类路径夹具比对提交及外部回执。 */
  public static void exercise(Path root) throws Exception {
    for (boolean window : List.of(true, false)) {
      var test = new TrialReplayIT();
      test.root = root;
      test.http(window);
    }
  }

  private void http(boolean window) throws Exception {
    var script = script(window, true, true, true);
    var fixture = new TrialFixture(root, window, true, List.of(script));
    var catalog = setup(fixture);
    var service = new IsolatedTrials(permissions, catalog, store, Clock.systemUTC());
    var server = new org.apache.catalina.startup.Tomcat();
    server.setBaseDir(Files.createTempDirectory(root, "tomcat").toString());
    server.setPort(0);
    server.getConnector().setProperty("address", "127.0.0.1");
    var context = server.addContext("", Files.createTempDirectory(root, "www").toString());
    var web = new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
    web.register(Web.class);
    web.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("trialApi", new IsolatedTrialController(service)));
    org.apache.catalina.startup.Tomcat.addServlet(context, "mvc",
        new org.springframework.web.servlet.DispatcherServlet(web)).setLoadOnStartup(1);
    context.addServletMappingDecoded("/", "mvc");
    try {
      server.start();
      var base = "http://127.0.0.1:" + server.getConnector().getLocalPort();
      var client = java.net.http.HttpClient.newHttpClient();
      var request = java.net.http.HttpRequest.newBuilder().header("Authorization", AUTH)
          .timeout(java.time.Duration.ofSeconds(15));
      var handler = java.net.http.HttpResponse.BodyHandlers.ofString(UTF_8);
      var response = client.send(request.uri(java.net.URI.create(base + PATH + "/revisions/1/isolated-trial-plan"))
          .GET().build(), handler);
      assertEquals(200, response.statusCode(), response::body);
      var plan = ((Plan) CODEC.read(response.body()).data()).plan();
      var trial = new Trial(new RequestRef(Action.TRIAL, GRAPH, "request"), plan, script.sampleVersion(),
          script.clockScriptId(), script.expectationId(), "ISOLATED");
      var json = CODEC.write(new WorkbenchJsonCodec.Message("trial", trial));
      var post = request.uri(java.net.URI.create(base + PATH + "/isolated-trials")).header("Content-Type","application/json")
          .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json)).build();
      var report = client.send(post, handler);
      assertEquals(200, report.statusCode(), report::body);
      assertTrue(((Report) CODEC.read(report.body()).data()).passed());
      var detail = client.send(request.uri(java.net.URI.create(base + BASE + "/trial-requests/request/output"))
          .GET().build(), handler);
      assertEquals(200, detail.statusCode(), detail::body);
      var output = GraphDocuments.decode(detail.body(), IsolatedTrials.Detail.class);
      assertEquals(script.expected(), output.output().actual());
      assertFalse(output.stale());
      var file = Path.of("target", window ? "trial-window.json" : "trial-alarm.json");
      Files.writeString(file, GraphDocuments.write(Map.of("trial", GraphDocuments.read(json),
          "report", GraphDocuments.read(report.body()), "output", output.output())));

      Files.writeString(root.resolve(plan.packageDigest().substring(7) + ".zip"), "broken");
      assertEquals(report.body(), client.send(post, handler).body());
      var invalid = request.uri(post.uri()).POST(java.net.http.HttpRequest.BodyPublishers.ofString(
          json.replace("\"requestId\":\"request\"", "\"requestId\":\"next\""))).build();
      assertEquals(409, client.send(invalid, handler).statusCode());
      assertEquals(1, reports.size());
    } finally {
      server.stop();
      server.destroy();
    }
  }
  final IsolatedTrials.Store store = new IsolatedTrials.Store() {
    public IsolatedTrials.Evidence find(GraphActor actor, String id) { return reports.get(id); }
    public IsolatedTrials.Evidence report(GraphActor actor, String id) {
      return reports.values().stream().filter(e -> e.report().reportId().equals(id)).findFirst().orElse(null);
    }
    public String revision(GraphActor actor, String graph) { return revision; }
    public IsolatedTrials.Evidence record(GraphActor actor, IsolatedTrials.Evidence evidence) {
      var key = evidence.report().trial().request().requestId();
      reports.putIfAbsent(key, GraphDocuments.decode(GraphDocuments.write(evidence), IsolatedTrials.Evidence.class));
      return reports.get(key);
    }
  };

  TrialCatalog setup(TrialFixture fixture) throws Exception {
    when(permissions.authorizeDebug(AUTH, "plant", true)).thenReturn(ACTOR);
    var snapshot = fixture.draft;
    when(drafts.get(ACTOR, "g")).thenAnswer(i -> new GraphDraft("g","tenant","org","plant",revision,snapshot));
    when(drafts.snapshot(ACTOR, "g", new Revision(revision))).thenReturn(snapshot);
    var intent = new GraphSaveIntent("op","tenant","org","plant","tester","service","save","g",
        Long.toString(Long.parseLong(revision) - 1),
        "fingerprint","COMMITTED",null,snapshot.title(),snapshot.graphJson(),snapshot.editorStateJson(),
        snapshot.analysisJson(),snapshot.analysisState(),Long.MAX_VALUE);
    when(saves.committedForRevision(ACTOR, "g", new Revision(revision))).thenReturn(intent);
    var held = new ArrayList<GraphSaveReference>();
    for (var spec : fixture.nodes) {
      var node = spec.resolved();
      var binding = new GraphPackageBinding(node.packageDigest().value(), node.operatorType(), 1);
      var ref = new GraphSaveReference("op",binding.key(),node.nodeId().value(),"request",binding.digest(),
          binding.operatorType(),1,"NEW","ACQUIRED","operation","source","attempt");
      held.add(ref);
      when(references.get(intent, ref)).thenReturn(new GraphReferenceProof(ref.referenceId(),"plant","g",
          binding.digest(),binding.operatorType(),1,"operation","source","attempt","ACTIVE"));
    }
    when(saves.references("op", "service")).thenReturn(held);
    var graph = new GraphRef("plant", "g", revision);
    Files.writeString(root.resolve(TrialCatalog.file(ACTOR,graph)), GraphDocuments.write(fixture.bundle));
    return new TrialCatalog(root, preparation, drafts);
  }

  static Script script(boolean window, boolean strict, boolean restart, boolean late) throws Exception {
    String sample = window ? "unit-temperature-" + (late ? "late-reading" : "on-time") : "alarm-interruption";
    var data = GraphDocuments.read(Files.readString(Path.of("../build-support/local-integration/pump-samples/v2/",
        sample + ".json")));
    var steps = new ArrayList<Step>();
    for (var row : data.get("actions")) {
      long at = row.get("at").asLong() * 1000;
      if (row.has("sample")) {
        var key = window ? (row.get("local").get(0).asString().equals("D1") ? "P101" : "P102") : "U01";
        long second = row.get("sample").asLong();
        var temp = row.at("/fields/temperature");
        var event = reading(window, row.get("id").asString(), key, second, row.get("order").asInt(),
            temp.isNull() ? null : temp.asInt());
        steps.add(new Step(Kind.DATA, at, key, at, null, event));
        if (!window) at++;
      }
      if (window) {
        if (restart && row.get("order").asInt() == 3)
          steps.add(new Step(Kind.RESTART, at, null, null, null, null));
        if (!(strict ? "progress" : "deadline").equals(row.path("action").asString(""))) continue;
        for (var key : List.of("P101","P102"))
          steps.add(new Step(strict ? Kind.PROGRESS : Kind.CUTOFF, at, key, null, 10000L, null));
      } else {
        steps.add(new Step(strict ? Kind.PROGRESS : Kind.CUTOFF, at, "U01", null, at, null));
        if (restart && (at == 50001 || at == 170001))
          steps.add(new Step(Kind.RESTART, at, null, null, null, null));
      }
    }
    return new Script(sample, restart ? "restart" : "continuous", "handbook", steps, window ? 10000 : 200000,
        window ? List.of(new Value(10000, strict || !late ? "28" : "26"))
            : List.of(new Value(110000, "TRIGGERED"), new Value(200000, "RECOVERED")));
  }

  static String reading(boolean window, String sample, String key, long second, int revision, Integer number) {
    var object = new TextValue(key);
    var time = new TimestampValue(second, 0);
    PublicValue value = number == null ? NullValue.INSTANCE : new DecimalValue(BigDecimal.valueOf(number).setScale(6));
    var fields = window ? new ObjectValue(Map.of("sampleId", new TextValue(sample), "value", value,
        "validUntil", new Int64Value((second + 15) * 1000))) : new ObjectValue(Map.of(
            "groupId", object, "effectiveTime", time, "meanTemperature", value, "membersComplete", new BooleanValue(true),
            "membersVersion", new TextValue("D1.D2"), "validUntil", new TimestampValue(second + 120,0)));
    var record = new OutputRecord(window ? "windowReading" : "group-temperature-snapshot", object, time, fields,
        new Quality(Set.of("GOOD"), null, List.of(id("source"))), window ? new RecordChange.Append()
        : new RecordChange.Upsert(id(key), new Revision(Integer.toString(revision))));
    return new EventRecordJsonCodec().encode(new EventRecord(id(sample), record, Map.of()));
  }

  @Test void compareRestartAndContinuous() throws Exception {
    for (boolean window : List.of(true, false)) {
      for (boolean strict : List.of(true, false)) {
        var fixture = new TrialFixture(root, window, strict, List.of());
        var catalog = setup(fixture);
        var plan = catalog.current(ACTOR, GRAPH).plan();
        for (boolean late : window ? List.of(true,false) : List.of(false)) {
          var first = catalog.execute(plan, script(window, strict, false, late));
          var second = catalog.execute(plan, script(window, strict, true, late));
          assertEquals("COMPLETED", first.status(), first::toString);
          assertEquals(first.actual(), second.actual());
          assertEquals(first.expected(), first.actual());
          assertNotEquals(first.namespace(), second.namespace());
          assertEquals(window && late && !strict ? 1 : 0,
              second.trace().stream().filter(t -> "LATE".equals(t.decision())).count());
          assertTrue(second.trace().stream().anyMatch(t -> t.kind() == Kind.RESTART));
          if (!window) {
            var codec = new EventRecordJsonCodec();
            assertEquals(2, second.records().size());
            var trigger = codec.decode(second.records().get(0)).payload().values();
            var recovery = codec.decode(second.records().get(1)).payload().values();
            assertEquals(trigger.get("episodeId"), recovery.get("episodeId"));
            assertNotEquals(trigger.get("eventId"), recovery.get("eventId"));
          }
          System.out.println("trial window=" + window + " strict=" + strict + " late=" + late + " " + first.actual());
        }
      }
    }
  }

  @Test void clockAloneCannotCloseAndLimitsNeverReturnPartialSuccess() throws Exception {
    var script = script(true,true,false,true);
    var fixture = new TrialFixture(root,true,true,List.of(script));
    var catalog = setup(fixture);
    var plan = catalog.current(ACTOR, GRAPH).plan();
    var steps = new ArrayList<>(script.steps());
    var last = steps.remove(steps.size() - 1);
    steps.add(new Step(Kind.CLOCK, 90000, null, null, null, null));
    var waiting = catalog.execute(plan, variant(script, steps));
    assertEquals("WAITING", waiting.status());
    assertTrue(waiting.actual().isEmpty());
    assertEquals(1, waiting.trace().get(waiting.trace().size() - 1).pending());

    steps.add(last);
    assertEquals("TRIAL_CLOCK_REGRESSION",
        assertThrows(GraphException.class, () -> catalog.execute(plan, variant(script, steps))).code());
    steps.clear();
    steps.add(new Step(Kind.CUTOFF, 10000, "P101", null, 10000L, null));
    assertEquals("TRIAL_CLOCK_MISMATCH",
        assertThrows(GraphException.class, () -> catalog.execute(plan, variant(script, steps))).code());
    steps.clear();
    for (int i = 0; i < 65; i++)
      steps.add(new Step(Kind.DATA, i, "P101", (long)i, null, reading(true, "s" + i, "P101", 0, i, 1)));
    assertEquals("TRIAL_BUFFER_LIMIT",
        assertThrows(GraphException.class, () -> catalog.execute(plan, variant(script, steps))).code());
    steps.clear();
    steps.add(script.steps().get(0));
    steps.add(new Step(Kind.PROGRESS, 2000000, "P101", null, 2000000L, null));
    assertEquals("TRIAL_STATE_LIMIT",
        assertThrows(GraphException.class, () -> catalog.execute(plan, variant(script, steps))).code());
    steps.clear();
    steps.addAll(script.steps().subList(0, 2));
    for (long at = 10000; at <= 500000; at += 10000) {
      for (var key : List.of("P101", "P102"))
        steps.add(new Step(Kind.PROGRESS, at, key, null, at, null));
    }
    assertEquals("TRIAL_OUTPUT_LIMIT",
        assertThrows(GraphException.class, () -> catalog.execute(plan, variant(script, steps))).code());
    assertEquals("COMPLETED", catalog.execute(plan, script).status());
  }

  private static Script variant(Script script, List<Step> steps) {
    return new Script("counterexample", "clock", "expected", steps, script.expectedThrough(), script.expected());
  }

  @Test void validZeroIsNeitherMissingNorAnAssertionFailure() throws Exception {
    var steps = new ArrayList<Step>();
    int index = 0;
    for (var key : List.of("P101","P102"))
      steps.add(new Step(Kind.DATA, 1, key, 0L, null, reading(true, "s" + index++, key, 0, 1, 0)));
    for (var key : List.of("P101","P102"))
      steps.add(new Step(Kind.CUTOFF, 10000, key, null, 10000L, null));
    var script = new Script("zero", "cutoff", "zero", steps, 10000, List.of(new Value(10000, "0")));
    var catalog = setup(new TrialFixture(root,true,false,List.of(script)));
    var plan = catalog.current(ACTOR, GRAPH).plan();
    var result = catalog.execute(plan, script);
    assertEquals("COMPLETED", result.status());
    assertEquals(script.expected(), result.actual());
    var failed = catalog.execute(plan, variant(script(true,false,false,false), steps));
    assertEquals("FAILED", failed.status());
    assertEquals(result.actual(), failed.actual());
  }

  @Test void packageLossOrAnotherGraphErrorBlocksBeforeReplay() throws Exception {
    var fixture = new TrialFixture(root, true, true, List.of());
    var catalog = setup(fixture);
    when(references.get(any(),any())).thenReturn(null);
    assertEquals("GRAPH_PLAN_PACKAGE_UNPROTECTED", assertThrows(GraphException.class,
        () -> catalog.current(ACTOR, GRAPH)).code());
    var draft = fixture.draft;
    var invalid = new PreparedGraphSnapshot(draft.title(), draft.graphJson(), draft.editorStateJson(),
        "{\"diagnostics\":[{\"code\":\"TARGET_SCOPE_DENIED\"}]}", "INVALID");
    when(drafts.get(ACTOR,"g")).thenReturn(new GraphDraft("g","tenant","org","plant","1",invalid));
    assertEquals("GRAPH_PLAN_NOT_VALID", assertThrows(GraphException.class,
        () -> catalog.current(ACTOR, GRAPH)).code());
    assertTrue(reports.isEmpty());
  }

  @Test void strictHttpAndOriginalEvidence() throws Exception {
    var script = script(true,true,true,true);
    var fixture = new TrialFixture(root,true,true,List.of(script));
    var catalog = setup(fixture);
    var service = new IsolatedTrials(permissions, catalog, store, Clock.systemUTC());
    var mvc = MockMvcBuilders.standaloneSetup(new IsolatedTrialController(service)).build();
    var planJson = mvc.perform(get(PATH + "/revisions/1/isolated-trial-plan").header("Authorization",AUTH))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(UTF_8);
    var plan = ((Plan) CODEC.read(planJson).data()).plan();
    var trial = new Trial(new RequestRef(Action.TRIAL, GRAPH, "request"), plan, script.sampleVersion(),
        script.clockScriptId(), script.expectationId(), "ISOLATED");
    String json = CODEC.write(new WorkbenchJsonCodec.Message("trial", trial));
    var post = post(PATH + "/isolated-trials").header("Authorization", AUTH).contentType("application/json");
    mvc.perform(post.content(json.replace("ISOLATED","HTTP"))).andExpect(status().isBadRequest());
    mvc.perform(post.content(json.replace(plan.packageDigest(), SOURCE.value()))).andExpect(status().isConflict());
    var report = mvc.perform(post.content(json)).andExpect(status().isOk()).andExpect(jsonPath("$.data.passed").value(true))
        .andReturn().getResponse().getContentAsString(UTF_8);
    mvc.perform(get(BASE + "/trial-requests/request/output").header("Authorization", AUTH))
        .andExpect(status().isOk()).andExpect(jsonPath("$.output.actual[0].value").value("28"));
    mvc.perform(post(PATH + "/release-reviews").header("Authorization", AUTH).contentType("application/json")
        .content("{\"candidate\":" + planJson + ",\"previousReportId\":null}")).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.decision").value("RETRIAL"));
    revision = "2";
    mvc.perform(get(BASE + "/trial-requests/request").header("Authorization", AUTH)).andExpect(status().isOk())
        .andExpect(header().string("X-Trial-Stale","true")).andExpect(content().string(report));
    mvc.perform(post.content(json)).andExpect(content().string(report));
    mvc.perform(post.content(json.replace("handbook","other"))).andExpect(status().isConflict());
    mvc.perform(post.content(json.replace("\"requestId\":\"request\"","\"requestId\":\"next\"")))
        .andExpect(status().isConflict());
    assertEquals(1, reports.size());
    verify(drafts, never()).save(any(),any(),any(),any(),any());
    verify(permissions, atLeastOnce()).authorizeDebug(AUTH, "plant", true);
    verifyNoMoreInteractions(permissions);
  }

  @Test void reviewRequiresUnchangedScriptForTitleOnlyRevision() throws Exception {
    var script = script(true,true,true,true);
    var fixture = new TrialFixture(root,true,true,List.of(script));
    var service = new IsolatedTrials(permissions, setup(fixture), store, Clock.systemUTC());
    var mvc = MockMvcBuilders.standaloneSetup(new IsolatedTrialController(service)).build();
    var first = service.plan(AUTH,"plant",GRAPH);
    var report = service.run(AUTH,"plant","g",new Trial(new RequestRef(Action.TRIAL,GRAPH,"review"),
        first.plan(), script.sampleVersion(), script.clockScriptId(), script.expectationId(), "ISOLATED"));
    var review = post(PATH + "/release-reviews").header("Authorization",AUTH).contentType("application/json");
    var body = "{\"candidate\":%s,\"previousReportId\":\"" + report.reportId() + "\"}";
    mvc.perform(review.content(body.formatted(CODEC.write(new WorkbenchJsonCodec.Message("plan", first)))))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TRIAL_NO_PLAN_DIFFERENCE"));

    revision = "2";
    var snapshot = fixture.draft;
    fixture.draft = new PreparedGraphSnapshot("修改标题", snapshot.graphJson(), snapshot.editorStateJson(),
        snapshot.analysisJson(), snapshot.analysisState());
    setup(fixture);
    var plan = mvc.perform(get(PATH + "/revisions/2/isolated-trial-plan").header("Authorization",AUTH))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(UTF_8);
    var payload = body.formatted(plan);
    var kept = mvc.perform(review.content(payload)).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.decision").value("KEEP"))
        .andExpect(jsonPath("$.data.changes[0]").value("DESCRIPTION"))
        .andReturn().getResponse().getContentAsString(UTF_8);
    Files.writeString(Path.of("target/trial-review.json"), GraphDocuments.write(Map.of(
        "original", report, "request", GraphDocuments.read(payload), "review", GraphDocuments.read(kept))));

    var material = root.resolve(TrialCatalog.file(ACTOR,new GraphRef("plant","g",revision)));
    Files.writeString(material, Files.readString(material).replace("\"expectedThrough\":10000", "\"expectedThrough\":11000"));
    mvc.perform(review.content(payload)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("TRIAL_SCRIPT_CHANGED"));
    assertEquals(1, reports.size());
  }
}
