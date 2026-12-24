package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.ExecutionPlan.NodeSpec;
import io.gewu.platform.plan.SamplingTrial;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.InputEvent;
import java.util.*;

/** 每条固定样本占用一个虚拟位置。模拟值也只能放入本图已授权的角色槽，不能创建绑定。 */
record TrialInput(SamplingEvent event, List<InputEvent> readings) {
  static TrialInput of(String space, NodeSpec source, SamplingTrial.Row row, int position) {
    var points = SamplingTrial.points(space, source, row);
    var snapshot = source.resourceSnapshots().values().iterator().next().contentDigest();
    var asset = new Identity(row.assetId());
    var time = time(row.atMillis());
    var inputs = new ArrayList<InputEvent>();
    var codes = new HashSet<Identity>();
    RecordPosition offset = null;
    Identity device = null;
    for (var entry : row.values().entrySet()) {
      var point = (ObjectValue) points.values().get(entry.getKey());
      var stream = new StreamRef(new Identity(space), id(point, "source"), id(point, "stream"),
          new Revision(text(point, "revision")), new Revision(text(point, "parser")));
      var current = new RecordPosition(stream, 0, position);
      var owner = id(point, "device");
      SamplingTrial.require(offset == null || offset.equals(current) && device.equals(owner), "TRIAL_MIXED_REPORT");
      offset = current;
      device = owner;
      codes.add(id(point, "point"));

      var eventId = new Identity("trial-" + position + "-" + inputs.size());
      var payload = new ObjectValue(Map.of("pointId", point.values().get("id"),
          "value", new Float64Value(entry.getValue()), "snapshot", new TextValue(snapshot.value()),
          "partition", new Int32Value(0), "offset", new Int64Value(position)));
      var value = new OutputRecord("INPUT", new TextValue(asset.value()), time, payload,
          new Quality(Set.of("ORIGINAL_VALID"), null, List.of(eventId)), new RecordChange.Append());
      inputs.add(new InputEvent(entry.getKey(), new EventRecord(eventId, value, Map.of())));
    }
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(offset.stream()), device),
        asset, SamplingEvent.Policy.PER_REPORT, codes);
    var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(row).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var report = new SamplingEvent.Report(offset, device, row.atMillis(), codes, digest);
    return new TrialInput(new SamplingEvent(1, rule, List.of(report)), inputs);
  }

  static TimestampValue time(long millis) {
    return new TimestampValue(millis / 1000, (int) (millis % 1000) * 1_000_000);
  }

  static String text(ObjectValue object, String field) {
    return ((TextValue) object.values().get(field)).value();
  }

  private static Identity id(ObjectValue object, String field) {
    return new Identity(text(object, field));
  }
}
