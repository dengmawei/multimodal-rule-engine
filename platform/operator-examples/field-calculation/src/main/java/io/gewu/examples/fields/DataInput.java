package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 来源持有者用 resolver 匹配已授权的读数，按原始位置查重后一次交给输入节点。 */
@SamplingEntry(packageId = "asset-input", packageVersion = "2.0.0", operatorType = "asset.input")
public final class DataInput extends FieldPlan {
  @Override public PortShape describePorts(ConfigView config) {
    new Identity(text(config.value(), "snapshot"));
    var ports = new ArrayList<PortContract>();
    fields(config.value(), "roles").forEach((id, unit) -> ports.add(port(id, false, "INPUT", List.of(
        number(id, unit, false), new PortContract.FieldRequirement("pointId", STRING, false),
        new PortContract.FieldRequirement("sampleGroup", STRING, false)))));
    return new PortShape(ports);
  }

  @Override ResolvedNode bind(ResolveContext context, ConfigView config, InputContracts inputs) {
    check(inputs.byPort().isEmpty(), "SOURCE_HAS_EDGES");
    var snapshot = FrozenAssets.require(config, context.resources(), "readPoints");
    var roles = fields(config.value(), "roles");
    for (var asset : snapshot.description().values().keySet()) {
      roles.forEach((role, unit) -> {
        var point = FrozenAssets.lookup(snapshot, asset, "points", role);
        check(text(point, "type").equals("FLOAT64") && unit.equals(text(point, "unit")),
            "POINT_CONTRACT/" + asset + "/" + role);
      });
    }
    return plan(context, config, List.of(), snapshot, false, Map.of());
  }

  @Override public Source create(ResolvedNode node, OperatorContext context) {
    return new Source(context, FrozenAssets.load(node, context, "readPoints"),
        Set.copyOf(node.outputContracts().keySet()));
  }

  /** 连接器边界。复用 v2 解析结果，组内的原始事件仍需与实际报文和快照核对。 */
  public static InputEvent reading(MultiRoleSnapshot.BusinessReading resolved, Identity eventId) {
    var reading = resolved.reading();
    var time = java.time.Instant.ofEpochMilli(reading.timestampMillis());
    var point = resolved.target().businessPoint();
    var payload = new ObjectValue(Map.of(
        "pointId", new TextValue(point.businessPointId().value()), "value", reading.value(),
        "snapshot", new TextValue(resolved.snapshotRef().contentDigest().value()),
        "partition", new Int32Value(reading.source().partition()), "offset", new Int64Value(reading.source().position())));
    return new InputEvent(resolved.target().componentRole().value(), new EventRecord(eventId,
        new OutputRecord("INPUT", new TextValue(point.assetId().value()),
            new TimestampValue(time.getEpochSecond(), time.getNano()), payload,
            new Quality(Set.of("ORIGINAL_VALID"), null, List.of(eventId)), new RecordChange.Append()), Map.of()));
  }

  public record Source(OperatorContext context, ResourceSnapshot snapshot, Set<String> roles)
      implements SamplingGroupOperator {
    public void open() {}
    public void close() {}

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      check(context.nodeId().equals(group.nodeId()) && context.current().businessKey().equals(group.businessKey()),
          "SOURCE_OWNER");
      var expected = new TreeMap<String, SamplingEvent.Report>();
      for (String role : roles) {
        var point = FrozenAssets.lookup(snapshot, group.businessKey().value(), "points", role);
        for (var report : group.sampling().reports()) {
          var stream = report.position().stream();
          if (report.points().contains(new Identity(text(point, "point")))
              && report.deviceId().value().equals(text(point, "device"))
              && stream.spaceId().value().equals(text(point, "space"))
              && stream.sourceInstanceId().value().equals(text(point, "source"))
              && stream.streamId().value().equals(text(point, "stream"))
              && stream.streamRevision().value().equals(text(point, "revision"))
              && stream.parserRevision().value().equals(text(point, "parser"))) {
            check(expected.put(role, report) == null, "AMBIGUOUS_ROLE/" + role);
          }
        }
      }

      var records = new TreeMap<String, OutputRecord>();
      for (var input : group.inputs()) {
        var role = input.inputPortId();
        var event = input.event();
        var report = expected.remove(role);
        var raw = event.payload();
        var point = FrozenAssets.lookup(snapshot, group.businessKey().value(), "points", role);
        check(report != null && event.entityKey().equals(group.businessKey())
            && event.recordKind().equals("INPUT") && event.change() instanceof RecordChange.Append
            && event.quality().flags().equals(Set.of("ORIGINAL_VALID"))
            && event.eventTime().instant().equals(java.time.Instant.ofEpochMilli(report.timestampMillis()))
            && raw.values().get("value") instanceof Float64Value
            && text(raw, "snapshot").equals(snapshot.contentDigest().value())
            && text(raw, "pointId").equals(text(point, "id"))
            && new Int32Value(report.position().partition()).equals(raw.values().get("partition"))
            && new Int64Value(report.position().position()).equals(raw.values().get("offset")), "SOURCE_MISMATCH/" + role);
        records.put(role, new OutputRecord("INPUT", group.businessKey(), event.eventTime(),
            new ObjectValue(Map.of(role, raw.values().get("value"), "pointId", raw.values().get("pointId"),
                "sampleGroup", new TextValue(group.groupId().value()))), event.quality(), new RecordChange.Append()));
      }
      check(expected.isEmpty(), "INCOMPLETE_HANDOFF/" + expected.keySet());
      records.forEach(output::emit);
    }
  }
}
