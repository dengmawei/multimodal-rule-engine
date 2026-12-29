package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.workbench.graph.api.GraphWorkbenchController;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.GraphScenarioMapper;
import io.gewu.platform.workbench.graph.persistence.GraphScenarioMapper.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.AUTH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 仅用进程管道传递受控页面的工作台请求。模板和试算依据只能由被测应用生成。 */
class TemperatureTemplateIT {
  @TempDir Path root;
  private static final String SPACE = "plant-a";
  private final AssetBindingSnapshotJsonCodec codec = new AssetBindingSnapshotJsonCodec();
  private final Map<String, Trial> reports = new LinkedHashMap<>();
  private final Map<String, Template> templates = new HashMap<>();
  private final Map<String, Command> commands = new HashMap<>();

  private GraphScenarioMapper scenarioRows(GraphActor actor) {
    var rows = mock(GraphScenarioMapper.class);
    doAnswer(c -> reports.put(c.getArgument(1), c.getArgument(2))).when(rows)
        .recordTrial(eq(actor), anyString(), any());
    when(rows.trial(eq(actor), anyString(), eq(true))).thenAnswer(c -> reports.get(c.getArgument(1)));
    when(rows.claim(eq(actor), anyString(), anyString(), anyString(), anyString())).thenAnswer(c ->
        commands.putIfAbsent(c.getArgument(1) + "/" + c.getArgument(2),
            new Command(c.getArgument(3), c.getArgument(4), null)) == null ? 1 : 0);
    when(rows.find(eq(actor), anyString(), anyString(), anyBoolean())).thenAnswer(c ->
        commands.get(c.getArgument(1) + "/" + c.getArgument(2)));
    when(rows.finish(anyString(), anyString())).thenAnswer(c -> {
      var entry = commands.entrySet().stream().filter(e -> e.getValue().operationId().equals(c.getArgument(0)))
          .findFirst().orElseThrow();
      entry.setValue(new Command(c.getArgument(0), entry.getValue().fingerprint(), c.getArgument(1)));
      return 1;
    });
    when(rows.insert(eq(actor), any())).thenAnswer(c -> {
      Template row = c.getArgument(1);
      return templates.putIfAbsent(row.templateId(), row) == null ? 1 : 0;
    });
    when(rows.update(eq(actor), any())).thenAnswer(c -> {
      Template row = c.getArgument(1);
      return templates.replace(row.templateId(), row) != null ? 1 : 0;
    });
    when(rows.lock(eq(actor), anyString())).thenAnswer(c -> templates.get(c.getArgument(1)));
    when(rows.directory(actor)).thenAnswer(c -> templates.values().stream().filter(t -> "ACTIVE".equals(t.state())).toList());
    return rows;
  }

  private AssetBindingSnapshot snapshot(String revision) throws IOException {
    try (var file = getClass().getResourceAsStream("/point-contracts/v1/snapshot-" + revision + ".json")) {
      String json = new String(file.readAllBytes(), UTF_8);
      var ref = new SnapshotRef(new Identity(SPACE), new Identity("G1"), new Revision(revision),
          new PackageDigest(read(json).at("/ref/contentDigest").asString()));
      return codec.read(json, ref, new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
    }
  }

  /** 为第二组单独核准输入、成员、输出配置。两组共用均值包及一台泵，不共享目标。 */
  private GraphPlanningProfile profile(JsonNode other) throws IOException {
    var settings = read(Files.readString(Path.of("../config-examples/graph-temperature-profile.json.example")));
    var bindings = settings.withArray("bindings");
    for (var entry : bindings.valueStream().toList()) {
      var config = (ObjectNode) read(string(entry, "configJson"));
      var approved = (ObjectNode) entry.deepCopy();
      if (config.has("snapshot")) {
        config.set("snapshot", other.get("ref"));
        if (config.has("members")) {
          config.put("groupId", "G2");
          config.set("members", other.get("members"));
        }
      } else if (config.has("targets")) {
        config.put("ruleVersion", "V4");
        ((ObjectNode) config.at("/targets/0")).put("id", "B").put("bindingRevision", "8");
        approved.put("connectorDescriptorDigest", PackageDigest.ofBytes(write(config).getBytes(UTF_8)).value());
      } else continue;
      bindings.add(approved.put("configJson", write(config)));
    }
    return new GraphPlanningProfile(decode(write(settings), GraphPlanningProfile.Settings.class));
  }

  @Test void blankCanvasToIndependentGroup() throws Exception {
    var first = snapshot("1");
    var expanded = snapshot("2");
    var members = expanded.members().subList(1, 3);
    var second = codec.freeze(new Identity("G2"), new Revision("1"), first.stream(), first.template(), members,
        Map.of(members.get(0), expanded.bindings().get(members.get(0)), members.get(1), expanded.bindings().get(members.get(1))));
    var other = read(codec.write(second));
    var assets = Map.of(first.ref(), first, second.ref(), second);
    var clock = Clock.systemUTC();
    try (var packages = WindowTrialPackages.temperature(root)) {
      var actor = packages.actor();
      var rows = new WindowTrialRows(actor);
      var authority = new GraphSaveCoordinator(rows.saves, packages, clock);
      var permissions = mock(HttpPackageGraphClient.class);
      when(permissions.authorizeDebug(AUTH, SPACE, true)).thenReturn(actor);
      var scenarios = new ScenarioService(authority, permissions, rows.drafts, rows.graph, scenarioRows(actor), rows.tx, clock);
      var grants = new java.util.concurrent.atomic.AtomicReference<>("plant-a/A/7,plant-a/B/8");
      var bindings = new GraphPointBindings((bearer, ref, remaining) -> {
        assertEquals(AUTH, bearer);
        assertTrue(assets.containsKey(ref));
        return assets.get(ref);
      }, grants::get);
      var workbench = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), profile(other), Duration.ofSeconds(75), bindings, scenarios);
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var trials = new PointTrials(permissions, preparation, workbench, clock, scenarios::recordTrial);
      var controller = new GraphWorkbenchController(workbench, trials, scenarios, Optional.empty());
      browser(MockMvcBuilders.standaloneSetup(controller).build(), write(Map.of("digests", packages.digests(), "other", other)));
      assertEquals(2, reports.size());
      assertTrue(reports.values().stream().allMatch(Trial::passed));
      assertEquals(1, templates.size());
      var graphs = List.copyOf(reports.keySet());
      var original = graphs.get(0);
      var copy = graphs.get(1);
      var old = new Revision("1");
      var saved = rows.drafts.snapshot(actor, original, old);
      assertEquals(saved, rows.drafts.get(actor, original).snapshot());
      assertFalse(saved.graphJson().contains("P103"));
      assertEquals("GRAPH_REVISION_CONFLICT", assertThrows(GraphException.class,
          () -> scenarios.review(AUTH, SPACE, copy, "1")).code());
      assertEquals("TEMPLATE_TRIAL_REQUIRED", assertThrows(GraphException.class,
          () -> scenarios.review(AUTH, SPACE, copy, "2")).code());

      // 仅撤回原图的目标许可。旧计划及第二组写权都不能给原图续权。
      var proof = reports.get(original);
      grants.set("plant-a/B/8");
      var samples = Files.readAllLines(Path.of("target/test-classes/group-temperature/v1/readings.jsonl")).subList(0, 4);
      assertEquals("TARGET_SCOPE_DENIED", assertThrows(GraphException.class, () ->
          trials.run(AUTH, SPACE, original, old, new PackageDigest(proof.fingerprint()), null, samples)).code());
      assertEquals(proof, reports.get(original));
      grants.set("plant-a/A/7,plant-a/B/8");

      // 另一图的修订变化不能撤销原图的试算依据。失去调试授权后也不能再审阅。
      assertEquals(reports.get(original).reportId(),
          read(write(scenarios.review(AUTH, SPACE, original, "1"))).at("/trial/reportId").asString());
      when(permissions.authorizeDebug(AUTH, SPACE, true)).thenThrow(new GraphException("FORBIDDEN", 403));
      assertEquals(403, assertThrows(GraphException.class, () -> scenarios.review(AUTH, SPACE, original, "1")).status());
    }
  }

  private static void browser(MockMvc mvc, String catalog) throws Exception {
    var process = new ProcessBuilder("node", "tests/acceptance/temperature-template-local.mjs")
        .directory(Path.of("../workbench-ui").toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    try (var input = process.inputReader(UTF_8); var output = process.outputWriter(UTF_8)) {
      output.write(catalog + "\n");
      output.flush();
      for (String line; (line = input.readLine()) != null;) {
        var call = read(line);
        if (call.has("failure")) fail(string(call, "failure"));
        String path = string(call, "path");
        assertTrue(path.startsWith("/api/workbench/spaces/" + SPACE + "/"));
        var request = call.hasNonNull("body") ? post(path).contentType("application/json").content(write(call.get("body"))) : get(path);
        var result = mvc.perform(request.header("Authorization", AUTH)).andReturn().getResponse();
        output.write(write(Map.of("status", result.getStatus(), "json", read(result.getContentAsString(UTF_8)))) + "\n");
        output.flush();
      }
      assertEquals(0, process.waitFor());
    } finally {
      process.destroyForcibly();
    }
  }
}
