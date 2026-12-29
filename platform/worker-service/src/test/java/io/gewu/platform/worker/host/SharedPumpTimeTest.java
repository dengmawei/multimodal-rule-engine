package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.worker.host.PumpTimeOperators.Stage;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import io.gewu.platform.worker.ingress.PumpTestTimeline;
import io.gewu.platform.worker.ingress.PumpTestTimeline.Stop;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.worker.ingress.PumpTestTimeline.STOPS;
import static org.junit.jupiter.api.Assertions.*;

/** 两个来源分别读同一清单。分支共享原位置，保持两个连续窗口、逐报过渡和未到期动作。 */
class SharedPumpTimeTest {
  @TempDir Path root;

  @Test void localTimeline() throws Exception { replay("local", 1); }
  @Test void externalTimeline() throws Exception { replay("external", 801); }

  private void replay(String mode, long first) throws Exception {
    var input = new OriginalPumpReports(mode, root);
    assertEquals(15000, input.ttl);
    var timeline = new PumpTestTimeline(input.temperature, input.partition, first, input.base, input.ttl);
    try (var owner = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory(root, "time-"))) {
      var ops = new PumpTimeOperators(input, timeline, root, owner);
      try (var windows = ops.windows(); var alarms = ops.alarms()) {
        var prefix = buffer(input, timeline, ops, windows, alarms);
        finish(input, timeline, ops, windows, alarms, prefix);
      }
    }
  }

  /** 第 55 秒两泵都已接管。返回入口原件，不能将缓冲区或测试断言当成提交证明。 */
  static List<Frame> buffer(OriginalPumpReports input, PumpTestTimeline timeline,
                            PumpTimeOperators ops, Stage windows, Stage alarms) {
    var prefix = new ArrayList<Frame>();
    for (int index = 0; index < 24; index++) {
      var row = input.sample.required("actions").get(index);
      assertEquals(index + 1, row.required("order").intValue());
      assertFalse(row.has("action"));
      assertTrue(alarms.outputs.isEmpty());
      assertTrue(ops.groups.isEmpty());
      prefix.add(accept(input, timeline, windows, alarms, index + 1, row));
    }
    return List.copyOf(prefix);
  }

  private static Frame accept(OriginalPumpReports input, PumpTestTimeline timeline, Stage windows, Stage alarms,
                              int number, JsonNode row) {
    assertEquals("s" + number, row.required("id").stringValue());
    var frames = timeline.sample(input.original(row), input.base + row.required("at").longValue() * 1000);
    Frame member = null;
    for (var frame : frames) {
      if (timeline.alarm.branchId().equals(frame.branchId())) {
        alarms.accept(frame);
      } else {
        assertNull(member);
        member = frame;
        windows.accept(frame);
      }
    }
    return Objects.requireNonNull(member);
  }

  private static void remember(Map<Identity, List<TextValue>> ids, Frame member) {
    var id = SamplingEventJsonCodec.sampleGroupId(member.sample());
    ids.computeIfAbsent(member.subject(), ignored -> new ArrayList<>()).add(new TextValue(id.value()));
  }

  /** 重开组只从反序列化的原件取采样身份。两组都从第 25 行开始读取控制和余下输入。 */
  static void finish(OriginalPumpReports input, PumpTestTimeline timeline, PumpTimeOperators ops,
                     Stage windows, Stage alarms, List<Frame> prefix) {
    assertEquals(24, prefix.size());
    int order = prefix.size(), reports = prefix.size();
    var ids = new HashMap<Identity, List<TextValue>>();
    prefix.forEach(frame -> remember(ids, frame));
    List<Frame> queued = List.of();
    var actions = input.sample.required("actions");
    while (order < actions.size()) {
      var row = actions.get(order);
      assertEquals(++order, row.required("order").intValue());
      long at = row.required("at").longValue();
      if (!row.has("action")) {
        assertTrue(queued.isEmpty());
        reports++;
        // 输入前检查已经实际发出的结果。只核对末态会漏掉同刻输入先覆盖旧证据的错误。
        assertEquals(reports <= 42 ? 1 : 2, alarms.outputs.size());
        assertEquals(reports <= 48 ? 1 : 2, ops.groups.size());
        remember(ids, accept(input, timeline, windows, alarms, reports, row));
        continue;
      }

      var stop = STOPS.stream().filter(s -> s.seconds() == at).findFirst().orElseThrow();
      assertEquals(stop.count(), reports);
      switch (order) {
        case 25, 53 -> {
          assertEquals("progress", row.required("action").stringValue());
          assertEquals(at, row.required("through").longValue());
          queued = timeline.progress(stop);
          // 第 60 秒原件先 coverage 后 timer。进度记录先入队，等原 timer 行才交给告警宿主。
          if (order == 53) {
            advance(ops, alarms, queued, stop);
            queued = List.of();
          }
        }
        case 26, 54 -> {
          assertEquals("coverage", row.required("action").stringValue());
          assertEquals(at, row.required("end").longValue());
          close(input, timeline, ops, windows, stop, ids);
        }
        case 27, 46 -> {
          assertEquals("timer", row.required("action").stringValue());
          // 第 105 秒原件只有 timer。额外的逐设备测试标记不来自该行或采样值。
          advance(ops, alarms, order == 27 ? queued : timeline.progress(stop), stop);
          queued = List.of();
          boolean opening = order == 27;
          assertEquals(opening ? 1 : 2, alarms.outputs.size());
          transition(input.base, alarms.outputs.get(opening ? 0 : 1), ops.conditions.get(reports - 1),
              opening ? "TRIGGERED" : "RECOVERED", opening ? 0 : 75, opening ? 55 : 100, at);
        }
        case 57 -> {
          assertEquals("expire", row.required("action").stringValue());
          advance(ops, alarms, timeline.progress(stop), stop);
          assertEquals(0, alarms.current.timers());
          var state = alarms.current.branches().get(timeline.alarm.branchId()).frames().values().iterator().next();
          var status = (ObjectValue) state.states().values().iterator().next();
          assertEquals(new TextValue("EXPIRED"), status.values().get("reason"));
          assertEquals(new TextValue("INACTIVE"), status.values().get("phase"));
          assertEquals(new BooleanValue(false), status.values().get("active"));
          assertEquals(input.base + 135000,
              ((TimestampValue) status.values().get("processedThrough")).instant().toEpochMilli());
        }
        default -> fail("未核对的动作 " + order);
      }
    }

    assertEquals(57, order);
    assertEquals(50, reports);
    assertEquals(4, windows.outputs.size());
    assertEquals(2, ops.groups.size());
    // 末边界只留作下一窗的输入。没有第三次截止，不能再结算一窗。
    assertEquals(2, windows.current.items());
    assertEquals(2, windows.current.timers());
    for (var branch : windows.current.branches().values()) {
      assertEquals(1, branch.pending().size());
      assertEquals(input.base + 120000, branch.pending().firstKey().timeMillis());
    }
    assertEquals(2, alarms.outputs.size());
    var opening = alarms.outputs.get(0).payload().values();
    var closing = alarms.outputs.get(1).payload().values();
    assertEquals(opening.get("episodeId"), closing.get("episodeId"));
    assertNotEquals(opening.get("eventId"), closing.get("eventId"));
    assertEquals(50, ops.conditions.stream().map(EventRecord::eventId).distinct().count());
    assertEquals(Quality.unknown(), ops.snapshots.get(0).quality());
    assertEquals(NullValue.INSTANCE, ops.snapshots.get(0).payload().values().get("meanTemperature"));
    assertEquals(new TextValue("UNKNOWN"), ops.conditions.get(0).payload().values().get("condition_hot"));
    decimal("90", ops.snapshots.get(1).payload().values().get("meanTemperature"));
    assertEquals(new TextValue("TRUE"), ops.conditions.get(1).payload().values().get("condition_hot"));
    for (int index : List.of(30, 31)) {
      var snapshot = ops.snapshots.get(index);
      assertEquals(input.base + 75000, snapshot.eventTime().instant().toEpochMilli());
      decimal(index == 30 ? "84.5" : "79", snapshot.payload().values().get("meanTemperature"));
      assertEquals(new TextValue(index == 30 ? "FALSE" : "TRUE"),
          ops.conditions.get(index).payload().values().get("condition_cool"));
    }
  }

  private static void advance(PumpTimeOperators ops, Stage alarms, List<Frame> frames, Stop stop) {
    int previous = ops.snapshots.size();
    int buffered = stop.count() - previous;
    assertTrue(buffered > 0 && buffered <= 32);
    assertEquals(buffered, alarms.current.items());
    alarms.accept(frames.get(0));
    assertEquals(previous, ops.snapshots.size());
    assertEquals(buffered, alarms.current.items());
    var changes = alarms.accept(frames.get(1));
    assertEquals(stop.seconds() == 60 || stop.seconds() == 105 ? 1 : 0, changes.size());
    assertEquals(stop.count(), ops.snapshots.size());
    assertEquals(0, alarms.current.items());
    if (stop.count() < 50) {
      assertEquals(1, alarms.current.timers());
      var group = alarms.current.branches().get(frames.get(1).branchId());
      var state = group.frames().values().iterator().next();
      var due = state.timers().values().iterator().next().action();
      assertEquals(RuntimeWindow.Domain.EVENT_TIME, due.domain());
      assertEquals(frames.get(1).closedThrough().longValue() + 10000, due.dueMillis());
    }
  }

  private static void close(OriginalPumpReports input, PumpTestTimeline timeline, PumpTimeOperators ops,
                            Stage windows, Stop stop, Map<Identity, List<TextValue>> ids) {
    long end = input.base + stop.seconds() * 1000;
    int index = stop.count() == 24 ? 0 : 1;
    String expected = index == 0 ? "90" : "81.75";
    assertEquals(24, windows.current.items());
    for (var member : input.temperature.members()) {
      assertEquals(index, ops.groups.size());
      var cutoff = timeline.cutoff(stop, member);
      var emitted = windows.accept(cutoff);
      assertEquals(1, emitted.size());
      var row = emitted.get(0).value();
      assertEquals("windowMember", row.recordKind());
      assertEquals(new TextValue(member.value()), row.entityKey());
      window(row, end, expected);
      var fields = row.payload().values();
      assertEquals(new Int64Value(12), fields.get("count"));
      assertEquals(new Int64Value(60000), fields.get("coveredMillis"));
      assertEquals(new Int64Value(60000), fields.get("requiredMillis"));
      var segments = ((ListValue) fields.get("segments")).values();
      assertEquals(12, segments.size());
      for (int i = 0; i < 12; i++) {
        var part = ((ObjectValue) segments.get(i)).values();
        assertEquals(ids.get(member).get(index * 12 + i), part.get("id"));
        assertEquals(new Int64Value(end - 60000 + i * 5000L), part.get("from"));
        assertEquals(new Int64Value(end - 55000 + i * 5000L), part.get("to"));
      }
      ops.associate(emitted.get(0), cutoff.recordedAtMillis());
    }
    assertEquals(0, windows.current.items());
    assertEquals(2, windows.current.timers());
    for (var branch : windows.current.branches().values()) {
      var frame = branch.frames().values().iterator().next();
      var next = frame.timers().values().iterator().next().action();
      assertEquals(RuntimeWindow.Domain.RUNTIME_CLOCK, next.domain());
      assertEquals(end + 60000, next.dueMillis());
      assertEquals(index + 2L, next.generation());
    }
    assertEquals(index + 1, ops.groups.size());
    var group = ops.groups.get(index);
    assertEquals("windowGroup", group.recordKind());
    assertEquals(new TextValue(input.temperature.ref().groupId().value()), group.entityKey());
    window(group, end, expected);
    var fields = group.payload().values();
    assertEquals(new Int64Value(2), fields.get("participating"));
    assertEquals(new Int64Value(2), fields.get("expected"));
    assertEquals(new Int64Value(0), fields.get("partialCoverage"));
    assertEquals(new TextValue(input.temperature.ref().contentDigest().value()), fields.get("relationDigest"));
  }

  private static void window(OutputRecord row, long end, String expected) {
    var fields = row.payload().values();
    assertEquals(new TextValue("FINAL"), fields.get("stage"));
    assertEquals(new Int64Value(end - 60000), fields.get("start"));
    assertEquals(new Int64Value(end), fields.get("end"));
    assertEquals(end, row.eventTime().instant().toEpochMilli());
    assertEquals(Set.of("GOOD"), row.quality().flags());
    decimal(expected, fields.get("mean"));
  }

  private static void decimal(String expected, PublicValue actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(((DecimalValue) actual).value()));
  }

  private static void transition(long base, OutputRecord output, EventRecord evidence,
                                 String expected, long since, long prior, long effective) {
    assertEquals("alarm-event", output.recordKind());
    assertEquals(new TextValue("U01"), output.entityKey());
    var fields = output.payload().values();
    assertEquals(new TextValue(expected), fields.get("transition"));
    assertEquals(new TextValue(evidence.eventId().value()), fields.get("evidenceId"));
    assertEquals(base + prior * 1000, ((TimestampValue) fields.get("evidenceTime")).instant().toEpochMilli());
    assertEquals(base + since * 1000, ((TimestampValue) fields.get("conditionSince")).instant().toEpochMilli());
    assertEquals(base + 60000, ((TimestampValue) fields.get("triggeredAt")).instant().toEpochMilli());
    assertEquals(base + effective * 1000, ((TimestampValue) fields.get("effectiveTime")).instant().toEpochMilli());
    assertEquals(base + effective * 1000, output.eventTime().instant().toEpochMilli());
  }
}
