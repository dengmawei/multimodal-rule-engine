package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.id;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PackagePlanningWire;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.ManagedTimeHost.Emission;
import io.gewu.platform.worker.publication.*;
import io.gewu.platform.worker.publication.PublicationPanel.Selection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 显式选跑。读取工作台回读的发布选择、服务目标目录和同轮归档规划回复。
 * 测试宿主只授予固定样本的动作和点写者，使用受控结果行，不签发执行计划或外发请求。 */
class ScenarioTargetsReplayFixture {
  private static final Path ROOT = Path.of("../target/scenario-targets");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity SPACE = id("plant"), PANEL = id("pressure"), POINT = id("point");
  private static final BusinessKey KEY = new BusinessKey(id("asset"), id("P101"));
  private static final Partition PART = new Partition(SPACE, id("run"), id("V2"), id("calc"), id("p0"));
  private static final BusinessPointKey DP = point("dp");

  // 编辑态身份和修订是字符串，进入宿主前必须按契约构造并校验值对象。
  private record Intent(String target, String revision, PublicationPlan.Mode mode, PublicationPanel.Stage stage,
                        Map<String, String> fields, Set<String> compare, long periodMillis, boolean repeat) {
    Selection selection() {
      return new Selection(new Identity(target), new Revision(revision), mode, stage, fields, compare, periodMillis, repeat);
    }
  }

  private static BusinessPointKey point(String role) {
    return new BusinessPointKey(SPACE, KEY.value(), id("P101." + role));
  }

  private PublicationPanel panel(boolean authorized, boolean cycle) throws Exception {
    var response = PackagePlanningWire.response(Files.readString(ROOT.resolve("calc.json")));
    var node = response.resolved();
    var panel = JSON.readTree(Files.readString(ROOT.resolve("panel.json")));
    assertEquals(node.nodeId().value(), panel.path("nodeId").stringValue());
    String port = panel.path("portId").stringValue();
    var edge = new InputContracts.Binding(id("result"), node.nodeId(), port, node.outputContracts().get(port));
    var selections = JSON.readValue(panel.path("selections").toString(), Intent[].class);

    var resources = new HashMap<Identity, ResourceSnapshot>();
    for (var row : JSON.readTree(Files.readString(ROOT.resolve("directory.json")))) {
      if (!"U01".equals(row.path("objectId").stringValue())) continue;
      var target = id(row.path("id").stringValue());
      var description = new ConfigurationJsonCodec().canonicalize(row.toString());
      var actions = Set.of(POINT.equals(target) ? "point.write" : "result.publish");
      resources.put(target, new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
          description.fingerprint(), description.value(), authorized ? actions : Set.of()));
    }
    var binding = new PointStream.Binding(POINT, DP, new Revision("3"), PublicationPanel.bindingId(PANEL, POINT),
        "dp", 15000, cycle ? Set.of(DP) : Set.of(point("inlet"), point("outlet")));
    return new PublicationPanel(PART, KEY, PANEL, edge, Arrays.stream(selections).map(Intent::selection).toList(),
        resources, Map.of(POINT, binding));
  }

  private Emission row(int second, Double value) {
    var time = new TimestampValue(second, 0);
    var group = id("s" + second);
    var owner = new ManagedFrame.Owner(SPACE, PART.runScope(), PART.stageId(), id("calc"), KEY);
    var times = new ArrayList<PublicValue>();
    for (String field : List.of("inlet", "outlet", "dp"))
      times.add(new ObjectValue(Map.of("field", new TextValue(field), "at", time)));
    var payload = new ObjectValue(Map.of("sampleGroup", new TextValue(group.value()),
        "changedRoles", new ListValue(List.of(new TextValue("outlet"))), "fieldTimes", new ListValue(times),
        "fieldErrors", new ListValue(value == null ? List.of(new TextValue("dp/UNAVAILABLE")) : List.of()),
        "inlet", new Float64Value(.1), "outlet", new Float64Value(value == null ? .9 : .1 + value),
        "dp", value == null ? NullValue.INSTANCE : new Float64Value(value)));
    return new Emission(owner, group, "row", new OutputRecord("ROW", new TextValue("P101"), time, payload,
        new Quality(Set.of("DERIVED"), null, List.of()), new RecordChange.Append()));
  }

  @Test void replay() throws Exception {
    assertEquals("OUTPUT_FORBIDDEN", assertThrows(IllegalArgumentException.class, () -> panel(false, false)).getMessage());
    assertEquals("POINT_DEPENDENCY_CYCLE", assertThrows(IllegalArgumentException.class, () -> panel(true, true)).getMessage());
    var actual = panel(true, false);
    assertEquals(3, actual.deliveries().size());
    assertEquals(1, actual.points().size());
    var runtime = new ManagedPublication(actual);
    var state = runtime.initial();
    var records = new TreeMap<String, List<Double>>();
    var periods = new ArrayList<String>();
    var samples = Map.of(1, .65, 3, .80, 4, .75, 6, .75, 8, .85);
    for (int second : List.of(1, 3, 4, 5, 6, 8, 10)) {
      var step = samples.containsKey(second)
          ? runtime.accept(state, row(second, samples.get(second)), 0, second * 1000L)
          : runtime.tick(state, id("period"), second * 1000L);
      state = runtime.restore(step.state().bytes());
      for (var update : step.points()) {
        var body = JSON.readTree(PartitionUpdate.decode(update.payload()));
        assertEquals("VALUE", body.path("kind").stringValue());
        records.computeIfAbsent("point", k -> new ArrayList<>()).add(body.at("/fields/dp").doubleValue());
      }
      for (var calculation : step.calculations()) for (var result : calculation.results()) for (var target : result.targets()) {
        String name = target.targetId().value();
        assertEquals(name.equals("each") ? "4" : "3", target.bindingVersion().value());
        var body = JSON.readTree(step.payloads().get(target.payloadRef()));
        records.computeIfAbsent(name, k -> new ArrayList<>()).add(body.at("/fields/dp").doubleValue());
        if (name.equals("period"))
          periods.add(body.path("plannedAt").longValue() + "/" + body.at("/eventTime/epochSeconds").longValue());
      }
    }
    var every = List.of(.65, .80, .75, .75, .85);
    assertEquals(Map.of("each", every, "change", List.of(.65, .80, .75, .85),
        "period", List.of(.75, .85), "point", every), records);
    assertEquals(List.of("5000/4", "10000/8"), periods);
    var invalid = runtime.accept(state, row(11, null), 0, 11000);
    assertEquals("INVALIDATED", JSON.readTree(PartitionUpdate.decode(invalid.points().get(0).payload()))
        .path("kind").stringValue());
    assertTrue(runtime.tick(invalid.state(), id("period"), 15000).calculations().isEmpty());
    System.out.println("Replay " + nodeSummary() + " " + records + " planned/original=" + periods
        + " INVALIDATED empty@15000 OUTPUT_FORBIDDEN POINT_DEPENDENCY_CYCLE");
  }

  private String nodeSummary() throws Exception {
    return PackagePlanningWire.response(Files.readString(ROOT.resolve("calc.json"))).resolved().packageDigest().value();
  }
}
