package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ExecutionPlan.Connector;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 已获权的单流四点快照。按角色选功率，物理字段名、采集设备名和业务键各自独立。 */
public final class PowerSource {
  private static final Identity POWER = new Identity("power");
  private static final Identity MEASURED = new Identity("measured-power");
  private static final Identity QUALIFIED = new Identity("qualified-power");
  private final MultiRoleSnapshot snapshot;
  private final MultiRoleSnapshot.Resolver resolver;
  private final DataStreamContract stream;
  private final Connector connector;
  private final Identity point;
  private final Set<Identity> codes;

  /** 仅来源方能承诺全流均为合格实测。逐报声明的来源缺少任一标志时不得退回全流承诺。 */
  public enum Evidence { MEASURED_GOOD, PER_REPORT }

  public PowerSource(MultiRoleSnapshot snapshot, Evidence evidence) {
    new AssetBindingSnapshotJsonCodec().writeRoles(snapshot);
    var content = snapshot.content();
    var roles = content.componentRoles();
    var power = roles.get(POWER);
    if (content.streams().size() != 1 || roles.size() != 4 || power == null || !"kW".equals(power.unit())
        || roles.values().stream().anyMatch(role -> role.type() != ValueType.Primitive.FLOAT64)
        || !roles.values().stream().map(AssetBindingSnapshot.TemplatePoint::unit).sorted().toList()
            .equals(List.of("MPa", "MPa", "kW", "℃")))
      throw new IllegalArgumentException("POWER_ROLES_REQUIRED");

    stream = content.streams().iterator().next();
    point = power.pointCode();
    var selected = new HashSet<Identity>();
    roles.values().forEach(role -> selected.add(role.pointCode()));
    codes = Set.copyOf(selected);
    if (stream.formatVersion() != 1 || stream.fields().size() != 4 || codes.size() != 4
        || stream.fields().stream().anyMatch(field -> Set.of("measured", "quality").contains(field.propertyName())))
      throw new IllegalArgumentException("POWER_STREAM_REQUIRED");
    for (var bindings : content.bindings().values()) {
      var device = bindings.get(POWER).point().deviceId();
      if (bindings.values().stream().anyMatch(role -> !device.equals(role.point().deviceId())))
        throw new IllegalArgumentException("POWER_DEVICE_MISMATCH");
    }

    this.snapshot = snapshot;
    resolver = snapshot.resolver();
    connector = new Connector(switch (evidence) {
      case MEASURED_GOOD -> MEASURED;
      case PER_REPORT -> QUALIFIED;
    }, snapshot.ref().contentDigest());
  }

  static boolean supports(Connector connector) {
    return MEASURED.equals(connector.profile()) || QUALIFIED.equals(connector.profile());
  }

  /** 质量承诺取自原计划。已核权的快照必须与来源摘要、空间和角色声明一起匹配。 */
  public static PowerSource restore(ExecutionPlan plan, BindingSnapshot binding) {
    PowerPlan.verify(plan);
    var connector = plan.nodes().get(0).connector();
    if (!(binding instanceof MultiRoleSnapshot snapshot)
        || !snapshot.ref().contentDigest().equals(connector.descriptorDigest()))
      throw new IllegalArgumentException("POWER_SOURCE_MISMATCH");
    return new PowerSource(snapshot, MEASURED.equals(connector.profile()) ? Evidence.MEASURED_GOOD : Evidence.PER_REPORT);
  }

  MultiRoleSnapshot snapshot() { return snapshot; }
  public DataStreamContract stream() { return stream; }
  public Connector connector() { return connector; }

  /** 按本次订阅中的物理分区和设备建分支。没有任何到报时也要为冻结成员保留进度依赖。 */
  public List<IngressBranch> branches(ExecutionPlan plan, int partition) {
    PowerPlan.verify(plan);
    if (!connector.equals(plan.nodes().get(0).connector())) throw new IllegalArgumentException("POWER_SOURCE_MISMATCH");
    var value = plan.nodes().get(1).resolved().canonicalConfig().value().values().get("validForMillis");
    if (!(value instanceof DecimalValue duration)) throw new IllegalArgumentException("POWER_VALIDITY_REQUIRED");
    long ttl = duration.value().longValueExact();
    return snapshot.content().members().keySet().stream().sorted(Comparator.comparing(Identity::value)).map(asset -> {
      var device = snapshot.content().bindings().get(asset).get(POWER).point().deviceId();
      var input = new IngressBranch.Input(new IngressBranch.Lane(partition, device), List.of(point));
      return new IngressBranch(stream.ref(), asset, asset, RuntimeWindow.Policy.STRICT,
          RuntimeWindow.ProgressSource.VERIFIED_MARKER, 0, ttl, List.of(input));
    }).toList();
  }

  /** 从同一已接管原报重建采样，不接受从刷新时刻、其它点、另一个位置补入的值或质量。 */
  public EventRecord capture(SamplingEvent sample, byte[] original) {
    var report = sample.reports().get(0);
    var pos = report.position();
    if (sample.rule().policy() != SamplingEvent.Policy.PER_REPORT || !sample.rule().requiredPoints().equals(Set.of(point))
        || !stream.ref().equals(pos.stream()) || !codes.equals(report.points())
        || !report.payloadDigest().equals(PackageDigest.ofBytes(original)))
      throw new IllegalArgumentException("POWER_REPORT_MISMATCH");

    var packet = new DataStreamJsonCodec().parse(stream, pos.partition(), pos.position(),
        new String(original, StandardCharsets.UTF_8));
    var reading = packet.stream().filter(row -> point.equals(row.field().pointCode())).findFirst().orElseThrow();
    var target = resolver.resolve(reading).orElseThrow().target();
    var subject = target.businessPoint().assetId();
    if (!POWER.equals(target.componentRole()) || !subject.equals(sample.rule().subjectId())
        || !report.deviceId().equals(reading.deviceId()) || report.timestampMillis() != reading.timestampMillis())
      throw new IllegalArgumentException("POWER_BINDING_MISMATCH");

    var properties = WorkerPreparationCodec.read(original, JsonNode.class).get("properties");
    boolean explicit = QUALIFIED.equals(connector.profile());
    if (properties.size() != stream.fields().size() + (explicit ? 2 : 0)
        || explicit && (!properties.path("measured").isBoolean()
            || !Set.of("GOOD", "BAD").contains(properties.path("quality").asString(""))))
      throw new IllegalArgumentException("POWER_EVIDENCE_REQUIRED");

    boolean measured = !explicit || properties.get("measured").booleanValue();
    String quality = explicit ? properties.get("quality").stringValue() : "GOOD";
    BigDecimal number;
    try {
      number = BigDecimal.valueOf(((Float64Value) reading.value()).value()).setScale(6);
    } catch (ArithmeticException invalid) {
      throw new IllegalArgumentException("POWER_READING_PRECISION", invalid);
    }
    if (number.precision() > 30) throw new IllegalArgumentException("POWER_READING_OVERFLOW");

    var origin = RuntimeIdentities.sampling(sample, new Identity("devices"), List.of());
    var payload = new ObjectValue(Map.of("field", new TextValue(POWER.value()),
        "sampleId", new TextValue(origin.sampleGroupId().value()), "measured", new BooleanValue(measured),
        "value", new DecimalValue(number)));
    long at = reading.timestampMillis();
    var time = new TimestampValue(Math.floorDiv(at, 1000), Math.floorMod(at, 1000) * 1_000_000);
    var event = new OutputRecord("instantReading", new TextValue(subject.value()), time, payload,
        new Quality(Set.of(quality), null, List.of(origin.sampleGroupId())), new RecordChange.Append());
    return new EventRecord(origin.triggerId(), event, Map.of("sourceInstance", stream.ref().sourceInstanceId(),
        "acquisitionPoint", target.binding().point().acquisitionPointId(),
        "businessPoint", target.businessPoint().businessPointId()));
  }
}
