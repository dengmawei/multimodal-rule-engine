package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅为测试构造已冻结的三台泵，不访问共享目录或外部队列。 */
public final class Samples {
  public static final Identity SPACE = id("field-test");
  public static final Identity GROUP = id("G1");
  public static final Revision REV = new Revision("1");
  public static final StreamRef STREAM = new StreamRef(SPACE, id("sensors"), id("pumps"), REV, REV);
  public static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1",
      "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1", "EVENT_TIME_TIMER_V1");

  public static Identity id(String name) { return new Identity(name); }

  public static MultiRoleSnapshot snapshot(int firstRated) {
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, AssetBindingSnapshot.TemplatePoint>();
    for (String name : List.of("inlet", "outlet", "power")) {
      String unit = name.equals("power") ? "kW" : "MPa";
      fields.add(new PointField("properties." + name, id(name), FLOAT64, unit));
      templates.put(id(name), new AssetBindingSnapshot.TemplatePoint(id("pump." + name), id(name), FLOAT64, unit));
    }
    var members = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var points = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    Map.of("P101", firstRated, "P102", 100, "P103", 30).forEach((pump, power) -> {
      members.put(id(pump), new MultiRoleSnapshot.Member(id("pump"), Map.of(id("rated"),
          new MultiRoleSnapshot.Attribute(new Float64Value(power), "kW"))));
      var bindings = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (var field : fields) {
        String point = pump + "." + field.pointCode().value();
        bindings.put(field.pointCode(), new MultiRoleSnapshot.RoleBinding(STREAM,
            new AssetBindingSnapshot.Binding(id("raw." + point), id("device." + pump), field.fieldPath(), id(point), REV)));
      }
      points.put(id(pump), bindings);
    });
    var content = new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, STREAM, fields)), templates,
        Map.of(id("rated"), new MultiRoleSnapshot.AttributeSpec(FLOAT64, "kW")), members, points);
    return new AssetBindingSnapshotJsonCodec().freezeRoles(SPACE, GROUP,
        firstRated == 75 ? REV : new Revision("2"), content);
  }

  public static ResourceSnapshot resource(MultiRoleSnapshot snapshot) {
    return FrozenAssets.project(snapshot, Set.of("readPoints", "readAttributes"));
  }

  public static SamplingGroup sample(MultiRoleSnapshot snapshot, String asset, long offset, long millis,
      Map<String, Double> readings) {
    return sample(snapshot, asset, STREAM, id("device." + asset), offset, millis, readings);
  }

  public static SamplingGroup sample(MultiRoleSnapshot snapshot, String asset, StreamRef stream, Identity device,
      long offset, long millis, Map<String, Double> readings) {
    var source = new RecordPosition(stream, 0, offset);
    var points = new HashSet<Identity>();
    var inputs = new ArrayList<InputEvent>();
    var resolver = snapshot.resolver();
    for (var field : snapshot.content().streams().iterator().next().fields()) {
      var value = readings.get(field.pointCode().value());
      if (value == null) continue;
      var reading = new Reading(source, device, millis, field, new Float64Value(value));
      points.add(field.pointCode());
      inputs.add(DataInput.reading(resolver.resolve(reading).orElseThrow(), id("event." + offset + "." + inputs.size())));
    }
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(stream), device), id(asset),
        SamplingEvent.Policy.PER_REPORT, snapshot.content().componentRoles().keySet());
    var report = new SamplingEvent.Report(source, device, millis, points,
        PackageDigest.ofBytes(new TreeMap<>(readings).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    var event = rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow();
    assertTrue(rule.accept(report, Optional.of(report), Optional.empty()).isEmpty());
    return new SamplingGroup(id("source"), SamplingEventJsonCodec.sampleGroupId(event), event, inputs);
  }

  public static InputContracts edges(ResolvedNode upstream, Map<String, String> edges) {
    var bindings = new HashMap<String, List<InputContracts.Binding>>();
    edges.forEach((input, port) -> bindings.put(input, List.of(new InputContracts.Binding(
        id("edge." + input), upstream.nodeId(), port, upstream.outputContracts().get(port)))));
    return new InputContracts(bindings);
  }
}
