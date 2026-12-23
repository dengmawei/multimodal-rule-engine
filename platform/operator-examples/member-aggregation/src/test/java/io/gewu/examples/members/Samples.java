package io.gewu.examples.members;

import io.gewu.examples.fields.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.FLOAT64;
import static org.junit.jupiter.api.Assertions.*;

/** 测试目录和路由。三点独立，设备与成员同码以符合当前 Worker 的跨键限制。 */
public final class Samples {
  public static Identity id(String name) { return new Identity(name); }
  public static final Identity SPACE = id("member-test");
  public static final Identity RELATION = id("membership");
  public static final Revision REV = new Revision("1");
  public static final StreamRef STREAM = new StreamRef(SPACE, id("sensors"), id("pumps"), REV, REV);
  public static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1",
      "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1");
  public static final Map<String, String> UNITS = Map.of("temp", "℃", "raw", "MPa", "power", "kW");
  public final MultiRoleSnapshot snapshot;
  public final List<FrozenRelation.Edge> edges = new ArrayList<>();
  public final Map<Identity, Identity> contributions = new HashMap<>();
  public final ResourceSnapshot resource;
  public final ResolvedNode source;
  public final ResolvedNode calc;
  private long offset;

  public Samples(String group, int first, int count) {
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, AssetBindingSnapshot.TemplatePoint>();
    new TreeMap<>(UNITS).forEach((field, unit) -> {
      fields.add(new PointField("properties." + field, id(field), FLOAT64, unit));
      templates.put(id(field), new AssetBindingSnapshot.TemplatePoint(id("pump." + field), id(field), FLOAT64, unit));
    });
    var members = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var points = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    for (int i = first; i < first + count; i++) {
      String pump = "P%03d".formatted(i);
      var member = id(pump);
      members.put(member, new MultiRoleSnapshot.Member(id("pump"), Map.of()));
      edges.add(new FrozenRelation.Edge(member, id(group)));
      contributions.put(member, id("shaft." + pump));
      var bindings = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (var field : fields) {
        String point = pump + "." + field.pointCode().value();
        bindings.put(field.pointCode(), new MultiRoleSnapshot.RoleBinding(STREAM,
            new AssetBindingSnapshot.Binding(id("raw." + point), member, field.fieldPath(), id(point), REV)));
      }
      points.put(member, bindings);
    }
    edges.add(edges.get(0));
    var content = new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, STREAM, fields)), templates,
        Map.of(), members, points);
    snapshot = new AssetBindingSnapshotJsonCodec().freezeRoles(SPACE, id(group), REV, content);
    resource = project();

    // 直接复用输入与四则规划得到真实字段契约。压差行事件由夹具注入，可独立指定原时间和失效值。
    source = plan(new DataInput(), "source", """
        {"snapshot":"%s","roles":[{"id":"temp","unit":"℃"},{"id":"raw","unit":"MPa"},{"id":"power","unit":"kW"}]}
        """.formatted(group), new InputContracts(Map.of()), FrozenAssets.project(snapshot, Set.of("readPoints")));
    calc = plan(new Calculation(), "calc", """
        {"node":"source","port":"raw","kind":"INPUT","inputs":[{"id":"raw","unit":"MPa"}],
         "formulas":[{"id":"dp","expression":"raw * 1"}],"retain":"results"}
        """, edge(source, "raw", "input"), resource);
  }

  public ResourceSnapshot project() {
    var scope = new AssetBindingSnapshot.ReadScope(SPACE, Set.of(snapshot.ref().groupId()));
    return FrozenRelation.project(RELATION, scope, snapshot, edges, Map.of(id("pump.power"), contributions));
  }

  public static ResolvedNode plan(OperatorPlanner planner, String node, String raw,
      InputContracts inputs, ResourceSnapshot resource) {
    var doc = new ConfigurationJsonCodec().canonicalize(raw);
    var type = planner.getClass().getAnnotation(SamplingEntry.class).operatorType();
    var ctx = new ResolveContext(id(node), REV, Map.of(resource.resourceId(), resource), CAPS,
        new ResolveContext.Binding(PackageDigest.ofBytes(new byte[0]), type, doc.fingerprint()));
    var result = planner.resolve(ctx, new ConfigView(doc.value()), inputs);
    if (!result.diagnostics().isEmpty()) throw new IllegalArgumentException(result.diagnostics().get(0).message());
    return result;
  }

  public static InputContracts edge(ResolvedNode from, String port, String to) {
    var binding = new InputContracts.Binding(id("edge." + to), from.nodeId(), port, from.outputContracts().get(port));
    return new InputContracts(Map.of(to, List.of(binding)));
  }

  public InputContracts input(String field) {
    return field.equals("dp") ? edge(calc, "row", "member") : edge(source, field, "member");
  }

  public static TimestampValue time(long millis) {
    return new TimestampValue(millis / 1000, (int) (millis % 1000) * 1_000_000);
  }

  public SamplingGroup sample(String pump, String field, long now, long at, Double value) {
    boolean row = field.equals("dp");
    var device = id(pump);
    var points = Set.of(id(row ? "raw" : field));
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(STREAM), device),
        snapshot.ref().groupId(), SamplingEvent.Policy.PER_REPORT, points);
    var report = new SamplingEvent.Report(new RecordPosition(STREAM, 0, ++offset), device, now, points,
        PackageDigest.ofBytes(("report." + offset).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    var sampling = rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow();
    assertTrue(rule.accept(report, Optional.of(report), Optional.empty()).isEmpty());
    var group = SamplingEventJsonCodec.sampleGroupId(sampling);
    var payload = new TreeMap<String, PublicValue>();
    payload.put("sampleGroup", new TextValue(group.value()));
    payload.put(field, value == null ? NullValue.INSTANCE : new Float64Value(value));
    if (row) {
      payload.put("fieldTimes", new ListValue(List.of(new ObjectValue(Map.of("field", new TextValue(field), "at", time(at))))));
      payload.put("changedRoles", new ListValue(List.of(new TextValue("raw"))));
      payload.put("fieldErrors", new ListValue(List.of()));
    } else {
      payload.put("pointId", new TextValue(pump + "." + field));
    }
    var event = new EventRecord(id("report." + offset), new OutputRecord(row ? "ROW" : "INPUT",
        new TextValue(pump), time(now), new ObjectValue(payload),
        new Quality(Set.of(row ? "DERIVED" : "ORIGINAL_VALID"), null, List.of(group)), new RecordChange.Append()), Map.of());
    new EventRecordJsonCodec().requireContract(event, input(field).byPort().get("member").get(0).contract());
    return new SamplingGroup(id("join"), group, sampling, List.of(new InputEvent("member", event)));
  }
}
