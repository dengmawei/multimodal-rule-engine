package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 每个模式只从原清单构造一次物理报文。角色分支只是同一引用的视图，不申请运行权、截止或可信进度。 */
final class OriginalPumpReports {
  static final Path ROOT = Path.of("../build-support/local-integration/pump-samples/v2");
  static final AssetBindingSnapshotJsonCodec CODEC = new AssetBindingSnapshotJsonCodec();
  final JsonNode sample;
  final String mode;
  final int partition;
  final long base;
  final long ttl;
  final DataStreamContract stream;
  final MultiRoleSnapshot multi;
  final AssetBindingSnapshot temperature;
  final NodeSpec pressure;
  final NodeSpec realtime;
  final Map<String, Identity> byDevice = new HashMap<>();
  final List<IngressBranch> pressureBranches;
  final List<IngressBranch> realBranches;

  OriginalPumpReports(String mode, Path root) throws Exception {
    this.mode = mode;
    var assets = JSON.readTree(Files.readString(ROOT.resolve("assets.json")));
    sample = JSON.readTree(Files.readString(ROOT.resolve("two-minutes.json")));
    var source = assets.required("sources").required(mode);
    partition = source.required("partition").intValue();
    base = LocalDate.parse(assets.required("date").stringValue()).atTime(LocalTime.parse(sample.required("start")
        .stringValue())).atZone(ZoneId.of(assets.required("timezone").stringValue())).toInstant().toEpochMilli();
    ttl = sample.at("/params/ttl").longValue() * 1000;
    // 原目录含斜线，平台标识不能含斜线。保留原目录全名的一一对应编码，不能串用两种登记来源。
    var origin = id("origin-" + HexFormat.of().formatHex(source.required("origin").stringValue().getBytes(UTF_8)));
    var ref = new StreamRef(SPACE, origin, id(sample.required("case").stringValue()), REV, REV);
    var names = mode.equals("local") ? List.of("inlet", "outlet", "temp", "power")
        : List.of("p_in", "p_out", "de", "kw");
    var roles = List.of("inlet", "outlet", "temp", "power");
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, TemplatePoint>();
    for (int i = 0; i < roles.size(); i++) {
      var code = id(roles.get(i));
      var unit = assets.required("units").required(i == 2 ? "temperature" : code.value()).stringValue();
      var field = new PointField("properties." + names.get(i), code, ValueType.Primitive.FLOAT64, unit);
      fields.add(field);
      templates.put(code, new TemplatePoint(id("pump." + code.value()), code, field.type(), unit));
    }
    stream = new DataStreamContract(1, ref, fields);
    var members = new LinkedHashMap<Identity, MultiRoleSnapshot.Member>();
    assets.required("members").forEach(name -> members.put(id(name.stringValue()),
        new MultiRoleSnapshot.Member(id("pump"), Map.of())));
    source.required("bindings").properties().forEach(entry -> {
      var member = id(entry.getValue().stringValue());
      if (members.containsKey(member)) byDevice.put(entry.getKey(), member);
    });
    assertEquals(2, byDevice.size());
    var bindings = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    var single = new HashMap<Identity, Binding>();
    byDevice.forEach((device, pump) -> {
      var points = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (var field : fields) {
        var name = pump.value() + "." + field.pointCode().value();
        var point = new Binding(id("raw." + name), id(device), field.fieldPath(), id(name), REV);
        points.put(field.pointCode(), new MultiRoleSnapshot.RoleBinding(ref, point));
        if (field.pointCode().equals(id("temp"))) assertNull(single.put(pump, point));
      }
      assertNull(bindings.put(pump, points));
    });

    // 单点正文按资产清单独立冻结。没有从 v2 快照下转、伪造安装审批或把目录输入作为运行许可。
    var unit = id(assets.required("unit").stringValue());
    temperature = CODEC.freeze(unit, REV, stream, templates.get(id("temp")), List.copyOf(members.keySet()), single);
    multi = CODEC.freezeRoles(SPACE, unit, new Revision("2"),
        new MultiRoleSnapshot.Content(Set.of(stream), templates, Map.of(), members, bindings));
    var field = EXAMPLES.resolve("field-calculation");
    try (var loader = new URLClassLoader(new java.net.URL[]{field.resolve("target/classes").toUri().toURL()},
        getClass().getClassLoader())) {
      var projection = (ResourceSnapshot) loader.loadClass("io.gewu.examples.fields.FrozenAssets")
          .getMethod("project", MultiRoleSnapshot.class, Set.class).invoke(null, multi, Set.of("readPoints"));
      pressure = source(root, field, projection, """
          {"snapshot":"U01","roles":[{"id":"inlet","unit":"MPa"},{"id":"outlet","unit":"MPa"}]}
          """);
      realtime = source(root, field, projection, """
          {"snapshot":"U01","roles":[{"id":"temp","unit":"℃"}]}
          """);
    }
    pressureBranches = SamplingSelection.branches(pressure, multi, partition, ttl);
    realBranches = SamplingSelection.branches(realtime, multi, partition, ttl);
  }

  private static NodeSpec source(Path root, Path field, ResourceSnapshot points, String config) throws Exception {
    var catalog = new FixtureCatalog(root, CAPS, "sampling");
    catalog.add("source", Role.SOURCE, field.resolve("target/packages/asset-input-2.0.0.zip"),
        config, points, Map.of(), false);
    return catalog.nodes.get("source");
  }

  RawRecord original(JsonNode row) {
    var address = row.required(mode);
    var fields = row.required("fields");
    var p = stream.fields();
    var raw = """
        {"deviceId":"%s","timestamp":%d,"properties":{"%s":%s,"%s":%s,"%s":%d,"%s":%d}}
        """.formatted(address.get(0).stringValue(), base + row.required("sample").longValue() * 1000,
        p.get(0).propertyName(), fields.required("inlet").stringValue(),
        p.get(1).propertyName(), fields.required("outlet").stringValue(),
        p.get(2).propertyName(), fields.required("temperature").intValue(),
        p.get(3).propertyName(), fields.required("power").intValue());
    return new RawRecord(1, new Offset(Source.of(stream.ref()), partition, address.get(1).longValue()), raw);
  }

  record Input(SamplingEvent.Report report, String body, long at, long order, long ttl) {
    Frame frame(Identity subject, List<Identity> points) {
      var reading = new RuntimeWindow.Reading(RuntimeMessage.VERSION, subject, report, RuntimeWindow.TimeSource.SAMPLE,
          at, at, order, report.position().partition(), 0, ttl);
      return new Frame(subject, subject, Action.DATA, order, at, body, new RuntimeJsonCodec().write(reading),
          points, null, null, null, List.of());
    }

    Frame select(List<IngressBranch> branches) {
      var lane = new IngressBranch.Lane(report.position().partition(), report.deviceId());
      for (var branch : branches) for (var input : branch.inputs())
        if (input.lane().equals(lane)) return frame(branch.subject(), input.points());
      throw new IllegalArgumentException("UNBOUND_DEVICE");
    }
  }

  Input parse(JsonNode row, RawRecord raw) {
    return new Input(new SamplingEventJsonCodec().report(stream, raw),
        PartitionUpdate.encode(raw.payload().getBytes(UTF_8)), base + row.required("at").longValue() * 1000,
        row.required("order").longValue(), ttl);
  }

  SamplingTopology.Reading read(NodeSpec source, Frame frame) {
    var event = SamplingTopology.event(frame.takeoverSeq(), frame.sample(), WorkerPreparationCodec.write(frame).getBytes(UTF_8));
    return SamplingTopology.source(event, multi, multi.resolver(), SPACE, source);
  }
}
