package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.SourceCatalog.RawRecord;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.NodeSpec;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.worker.host.OriginalPumpReports.*;
import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 只核生产来源映射。无运行、原批、可信进度与交付许可，不在测试里代算压差、窗口、告警或电量。 */
class SharedPumpSourceTest {
  @TempDir Path root;

  @Test void oneOriginalAcrossFiveViewsInEachDirectory() throws Exception {
    var local = replay(new OriginalPumpReports("local", root));
    var external = replay(new OriginalPumpReports("external", root));
    assertEquals(local.keySet(), external.keySet());
    assertTrue(Collections.disjoint(local.values(), external.values()));
  }

  private Map<String, Identity> replay(OriginalPumpReports input) throws Exception {
    var ids = new LinkedHashMap<String, Identity>();
    var latest = new HashMap<Identity, DataStreamContract.Reading>();
    var expected = new HashMap<String, String>();
    for (var line : Files.readAllLines(Path.of("../docs/pump-samples/v2/two-minutes.csv"))) {
      var row = line.split(",", -1);
      if ("realtime".equals(row[4]) && row[5].startsWith("s")) assertNull(expected.put(row[5], row[10]));
    }
    assertEquals(48, expected.size());
    var power = new PowerSource(input.multi, PowerSource.Evidence.MEASURED_GOOD);
    var before = new HashMap<String, Integer>();
    var boundary = new HashSet<String>();
    var actions = new ArrayList<String>();
    var single = input.temperature;
    assertNotEquals(single.ref().contentDigest(), input.multi.ref().contentDigest());
    for (var row : input.sample.required("actions")) {
      if (row.has("action")) {
        actions.add(row.required("action").stringValue() + "/" + ids.size());
        continue;
      }
      var name = row.required("id").stringValue();
      var raw = input.original(row);
      var taken = input.parse(row, raw);
      var member = input.byDevice.get(taken.report().deviceId().value());
      var at = input.base + row.required("sample").longValue() * 1000;
      var values = row.required("fields");
      var reading = values.required("temperature").intValue();
      var pressure = taken.select(input.pressureBranches);
      var realtime = taken.select(input.realBranches);
      var window = taken.frame(member, List.of(single.template().pointCode()));
      var alarm = taken.frame(single.ref().groupId(), window.points());
      var energy = taken.frame(member, List.of(id("power")));
      var original = SamplingEventJsonCodec.sampleGroupId(pressure.sample());
      assertNull(ids.put(name, original));
      assertEquals(List.of(id("inlet"), id("outlet")), pressure.points());
      assertEquals(List.of(id("temp")), realtime.points());
      assertEquals(4, taken.report().points().size());
      assertEquals(raw.offset(), taken.report().offset());
      assertEquals(input.partition, raw.offset().partition());
      assertEquals(ids.size() + ("external".equals(input.mode) ? 800 : 0), raw.offset().position());
      assertEquals(member, pressure.subject());
      assertEquals(member, realtime.subject());
      for (var frame : List.of(pressure, realtime, window, alarm, energy)) {
        assertEquals(original, SamplingEventJsonCodec.sampleGroupId(frame.sample()));
        assertEquals(taken.report(), frame.reading().report());
        assertEquals(at, frame.reading().report().timestampMillis());
        assertEquals(at + 15000, frame.reading().expiresAtMillis());
        assertEquals(raw.payload(), new String(PartitionUpdate.decode(frame.source()), UTF_8));
        assertTrue(frame.sample().rule().accept(taken.report(), Optional.of(taken.report()), Optional.empty()).isEmpty());
      }

      var pair = input.read(input.pressure, pressure);
      assertEquals(2, pair.inputs().size());
      assertEquals(List.of("inlet", "outlet"), pair.inputs().stream().map(v -> v.inputPortId()).toList());
      for (var item : pair.inputs()) {
        assertEquals(new Float64Value(Double.parseDouble(values.required(item.inputPortId()).stringValue())),
            item.event().payload().values().get("value"));
        assertEquals(Set.of("ORIGINAL_VALID"), item.event().quality().flags());
      }
      var temp = input.read(input.realtime, realtime);
      assertEquals(1, temp.inputs().size());
      var point = temp.inputs().get(0);
      assertEquals("temp", point.inputPortId());
      assertEquals(new Float64Value(reading), point.event().payload().values().get("value"));
      assertEquals(new TextValue(input.multi.ref().contentDigest().value()), point.event().payload().values().get("snapshot"));
      assertEquals(new Int64Value(raw.offset().position()), point.event().payload().values().get("offset"));
      assertEquals(at, point.event().eventTime().instant().toEpochMilli());

      var held = TemperatureInput.window(single, window, id("devices"));
      assertEquals(new TextValue(original.value()), held.payload().values().get("sampleId"));
      assertEquals(new DecimalValue(BigDecimal.valueOf(reading).setScale(6)), held.payload().values().get("value"));
      assertEquals(new Int64Value(at + 15000), held.payload().values().get("validUntil"));
      var measured = power.capture(energy.sample(), raw.payload().getBytes(UTF_8));
      assertEquals(new TextValue(original.value()), measured.payload().values().get("sampleId"));
      assertEquals(new DecimalValue(new BigDecimal("60.000000")), measured.payload().values().get("value"));
      assertEquals(List.of(original), measured.quality().origins());

      // 仅核对按原接管顺序得到的告警来源快照，不将原件中的动作冒充受信设备进度。
      var report = TemperatureInput.alarm(single, alarm);
      assertEquals(raw.offset().position(), report.source().position());
      assertEquals(point.event().payload().values().get("value"), report.value());
      latest.put(report.deviceId(), report);
      var group = GroupTemperatureSnapshot.capture(single, latest.values(), at, input.ttl, ids.size());
      if (at < input.base + 120000) {
        before.merge(member.value(), 1, Integer::sum);
        var mean = expected.remove(name);
        assertNotNull(mean);
        assertEquals(mean.isEmpty() ? NullValue.INSTANCE : new DecimalValue(new BigDecimal(mean).setScale(6)),
            group.payload().values().get("meanTemperature"), name);
        assertEquals(Set.of(mean.isEmpty() ? "UNKNOWN" : "GOOD"), group.quality().flags());
      } else {
        assertEquals(input.base + 120000, at);
        assertTrue(boundary.add(name));
      }
    }
    assertTrue(expected.isEmpty());
    assertEquals(Map.of("P101", 24, "P102", 24), before);
    assertEquals(Set.of("s49", "s50"), boundary);
    assertEquals(50, Set.copyOf(ids.values()).size());
    assertEquals(List.of("progress/24", "coverage/24", "timer/24", "timer/42", "progress/48",
        "coverage/48", "expire/50"), actions);
    return ids;
  }

  @Test void rejectBadOrAmbiguousOriginalsAndKeepPowerEvidenceSeparate() throws Exception {
    for (var mode : List.of("local", "external")) {
      var data = new OriginalPumpReports(mode, root);
      var row = data.sample.at("/actions/0");
      var raw = data.original(row);
      var first = data.parse(row, raw);
      var member = id("P101");
      var single = data.temperature;
      var code = List.of(single.template().pointCode());
      var window = first.frame(member, code);
      var group = single.ref().groupId();
      var property = data.stream.fields().get(2).propertyName();
      var field = "\"" + property + "\":90";

      for (var material : List.of(raw.payload().replace(field + ",", ""),
          raw.payload().replace(field, "\"" + property + "\":null"))) {
        var invalid = new RawRecord(1, raw.offset(), material);
        assertThrows(WireException.class, () -> data.parse(row, invalid));
      }
      var wrong = data.parse(row, new RawRecord(1, raw.offset(), raw.payload().replace(
          first.report().deviceId().value(), data.sample.at("/actions/1/" + mode + "/0").stringValue())));
      assertThrows(PointContractException.class, () ->
          window.sample().rule().accept(first.report(), Optional.of(wrong.report()), Optional.empty()));
      assertThrows(IllegalArgumentException.class, () ->
          TemperatureInput.window(single, wrong.frame(member, code), id("devices")));
      assertThrows(IllegalArgumentException.class, () ->
          data.read(data.realtime, wrong.frame(member, code)));
      assertThrows(IllegalArgumentException.class, () ->
          data.read(data.pressure, first.frame(member, List.of(id("inlet")))));
      assertThrows(IllegalArgumentException.class, () ->
          data.read(data.realtime, first.frame(member, List.of(id("inlet"), id("outlet"), id("temp"), id("power")))));
      assertThrows(IllegalArgumentException.class, () ->
          TemperatureInput.alarm(single, first.frame(group, List.of(id("power")))));

      // 功率逐报质量不可当作温度授权。原文包含未获准的质量声明时，不得继续以 GOOD 传递。
      for (String evidence : List.of(",\"measured\":true,\"quality\":\"BAD\"",
          ",\"measured\":false,\"quality\":\"GOOD\"", ",\"quality\":null", ",\"temperatureQuality\":\"BAD\"")) {
        var changed = new RawRecord(1, raw.offset(), raw.payload().replace(field, field + evidence));
        var bad = data.parse(row, changed);
        var power = new PowerSource(data.multi, PowerSource.Evidence.PER_REPORT);
        var energy = bad.frame(member, List.of(id("power"))).sample();
        if (evidence.contains("measured")) {
          var supplied = JSON.readTree(changed.payload()).required("properties");
          var result = power.capture(energy, changed.payload().getBytes(UTF_8));
          assertEquals(Set.of(supplied.required("quality").stringValue()), result.quality().flags());
          assertEquals(new BooleanValue(supplied.required("measured").booleanValue()),
              result.payload().values().get("measured"));
          assertEquals(List.of(SamplingEventJsonCodec.sampleGroupId(energy)), result.quality().origins());
        } else {
          assertThrows(IllegalArgumentException.class, () -> power.capture(energy, changed.payload().getBytes(UTF_8)));
        }
        assertThrows(PointContractException.class, () ->
            window.sample().rule().accept(bad.report(), Optional.of(first.report()), Optional.empty()));
        assertEquals("UNDECLARED_REPORT_QUALITY", assertThrows(IllegalArgumentException.class, () ->
            TemperatureInput.window(single, bad.frame(member, code), id("devices"))).getMessage());
        assertEquals("UNDECLARED_REPORT_QUALITY", assertThrows(IllegalArgumentException.class, () ->
            TemperatureInput.alarm(single, bad.frame(group, code))).getMessage());
        assertEquals("UNDECLARED_REPORT_QUALITY", assertThrows(IllegalArgumentException.class, () ->
            data.read(data.realtime, bad.select(data.realBranches))).getMessage());
        var forged = new Input(first.report(), bad.body(), first.at(), first.order(), first.ttl());
        assertEquals("GRAPH_REPORT_CONFLICT", assertThrows(IllegalArgumentException.class, () ->
            TemperatureInput.alarm(single, forged.frame(group, code))).getMessage());
      }
      var good = TemperatureInput.alarm(single, first.frame(group, code));
      var missing = GroupTemperatureSnapshot.capture(single, List.of(good), first.at(), data.ttl, 1);
      assertEquals(Set.of("UNKNOWN"), missing.quality().flags());
      assertEquals(NullValue.INSTANCE, missing.payload().values().get("meanTemperature"));
      var expiredRow = data.sample.at("/actions/7");
      var expiredInput = data.parse(expiredRow, data.original(expiredRow));
      var other = TemperatureInput.alarm(single, expiredInput.frame(group, code));
      assertEquals(first.at() + data.ttl, other.timestampMillis());
      var expired = GroupTemperatureSnapshot.capture(single, List.of(good, other), other.timestampMillis(), data.ttl, 2);
      assertEquals(Set.of("UNKNOWN"), expired.quality().flags());
      assertEquals(NullValue.INSTANCE, expired.payload().values().get("meanTemperature"));
    }
  }

  @Test void wrongScopeRoleAndBindingAreRejected() throws Exception {
    var data = new OriginalPumpReports("local", root);
    var multi = data.multi;
    var wrongScope = new AssetBindingSnapshot.ReadScope(SPACE, Set.of(id("other")));
    assertEquals("SCOPE_DENIED", assertThrows(WireException.class, () ->
        CODEC.read(CODEC.write(data.temperature), data.temperature.ref(), wrongScope)).diagnostic().code());
    assertEquals("UNSUPPORTED_VERSION", assertThrows(WireException.class, () ->
        CODEC.read(CODEC.writeRoles(multi), multi.ref(), new AssetBindingSnapshot.ReadScope(SPACE,
            Set.of(multi.ref().groupId())))).diagnostic().code());
    var node = data.realtime;
    var resource = node.resourceSnapshots().get(multi.ref().groupId());
    for (var change : List.of("missing", "wrong-device", "wrong-stream", "wrong-role", "revoked")) {
      var members = new HashMap<>(resource.description().values());
      var second = (ObjectValue) members.get("P102");
      var points = new HashMap<>(((ObjectValue) second.values().get("points")).values());
      var temp = new HashMap<>(((ObjectValue) points.remove("temp")).values());
      if ("wrong-device".equals(change)) temp.put("device", new TextValue("D1"));
      if ("wrong-stream".equals(change)) temp.put("source", new TextValue("changed"));
      if (!"missing".equals(change)) points.put("temp", "wrong-role".equals(change) ? points.get("power") : new ObjectValue(temp));
      members.put("P102", new ObjectValue(Map.of("points", new ObjectValue(points))));
      var replacement = new ResourceSnapshot(resource.resourceId(), resource.kind(), resource.contentDigest(),
          new ObjectValue(members), "revoked".equals(change) ? Set.of("readAttributes") : resource.permittedActions());
      var denied = new NodeSpec(node.resolved(), node.catalogGeneration(), node.validationAttempt(), node.role(),
          node.connector(), node.resourceContextFingerprint(), Map.of(resource.resourceId(), replacement));
      assertThrows(SecurityException.class, () -> SamplingSelection.branches(denied, multi, data.partition, data.ttl), change);
    }
    var other = new OriginalPumpReports("external", root);
    assertThrows(SecurityException.class, () -> SamplingSelection.branches(node, other.multi, data.partition, data.ttl));
    var raw = data.original(data.sample.at("/actions/0"));
    assertEquals("SOURCE_MISMATCH", assertThrows(WireException.class, () ->
        new SamplingEventJsonCodec().report(other.stream, raw)).diagnostic().code());
  }
}
