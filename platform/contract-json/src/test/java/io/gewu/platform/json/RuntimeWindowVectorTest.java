package io.gewu.platform.json;

import static io.gewu.platform.json.RuntimeVectors.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.PointField;
import io.gewu.platform.contracts.RuntimeWindow.Reading;
import io.gewu.platform.contracts.SourceCatalog.RawRecord;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

class RuntimeWindowVectorTest {
  private record Value(Reading reading, int celsius) {}

  @Test void sameSourceTwoIndependentCutoffsAndNoRollbackOfCurrentReading() throws IOException {
    var sample = vector("unit-temperature-late-reading");
    assertEquals("unit-temperature-late-reading", sample.get("caseId").stringValue());
    assertEquals("v2", sample.get("caseVersion").stringValue());
    assertEquals("U01", sample.get("subjectId").stringValue());
    assertEquals("℃", sample.get("unit").stringValue());
    var timely = roundTrip(sample.get("timely"), RuntimeWindow.class);
    var waiting = roundTrip(sample.get("waiting"), RuntimeWindow.class);
    var complete = roundTrip(sample.get("complete"), RuntimeWindow.class);
    assertEquals(waiting.branchId(), complete.branchId());
    waiting.requireSuccessor(complete);
    assertEquals(10000L, timely.finalizedAtMillis());
    assertEquals(10000L, timely.marker().cutoffMillis());
    assertEquals(10000L, complete.marker().progressMillis());
    assertEquals(13000L, complete.marker().recordedAtMillis());
    assertEquals(13000L, complete.finalizedAtMillis());

    var fast = new ArrayList<Value>();
    var full = new ArrayList<Value>();
    var ids = List.of("s1", "s2", "t9", "t5");
    for (var row : sample.get("samples")) {
      var reading = roundTrip(row.get("reading"), Reading.class);
      var report = reading.report();
      assertEquals(ids.get(full.size()), row.get("id").stringValue());
      assertEquals(full.size() + 1, report.position().position());
      boolean first = report.deviceId().value().equals("D1");
      assertEquals(first ? "P101" : "P102", row.get("object").stringValue());
      assertEquals(first ? "iot-801" : "iot-802", row.at("/external/0").stringValue());
      assertEquals(801 + full.size(), row.at("/external/1").intValue());
      var raw = new RawRecord(1, report.offset(), row.get("raw").stringValue());
      var field = new PointField("properties.temperature", new Identity("temperature"),
          ValueType.Primitive.INT32, "℃");
      var stream = new DataStreamContract(1, report.position().stream(), List.of(field));
      assertEquals(report, SAMPLING.report(stream, raw));
      var value = (PublicValue.Int32Value) new SourceCatalogJsonCodec().parse(stream, raw).get(0).value();
      assertEquals(15000, reading.validForMillis());

      // 沿用案例的动作顺序，完整分支跳过只属于及时分支的第 4 个截止标记。
      var parallel = new Reading(2, timely.branchId(), report, reading.timeSource(),
          reading.firstReceivedAtMillis(), reading.takenAtMillis(), reading.takeoverSeq(),
          reading.sourceOrder(), reading.subItem(), reading.validForMillis());
      reading.requireSameSource(parallel);
      assertTrue(waiting.accepts(reading));
      assertTrue(complete.accepts(reading));
      full.add(new Value(reading, value.value()));
      if (timely.accepts(parallel)) fast.add(new Value(parallel, value.value()));
    }

    assertEquals(4, full.size());
    assertEquals(3, fast.size());
    var late = full.get(3).reading;
    assertEquals(5000, late.report().timestampMillis());
    assertEquals(12000, late.takenAtMillis());
    assertThrows(IllegalArgumentException.class, () -> late.requireSameSource(new Reading(
        2, late.branchId(), late.report(), late.timeSource(), late.firstReceivedAtMillis() - 1,
        late.takenAtMillis(), late.takeoverSeq(), late.sourceOrder(), late.subItem(), late.validForMillis())));
    assertFalse(waiting.inputClosed());
    assertNull(waiting.finalizedAtMillis());
    assertTrue(complete.inputClosed());
    assertEquals(30, byPump(full, "D1").get(2).celsius);
    assertEquals(List.of(10, 30), byPump(fast, "D1").stream().map(Value::celsius).toList());
    assertEquals(List.of(10, 20, 30), byPump(full, "D1").stream().map(Value::celsius).toList());

    assertEquals(26, mean(timely, fast, 12));
    assertEquals(28, mean(complete, full, 16));
    var commit = roundTrip(vector("commit"), RuntimeCommit.class);
    var work = commit.calculations().get(0);
    assertEquals(sample.get("subjectId").stringValue(), work.key().value().value());
    var result = work.results().get(0);
    assertEquals(new Identity("complete-10"), result.resultKey());
    assertEquals(new Revision("1"), result.revision());
    assertEquals(complete.endMillis(), result.effectiveAtMillis());
    assertEquals(complete.finalizedAtMillis(), result.finalizedAtMillis());
    var marker = JsonSupport.parse(WIRE.write(complete)).get("marker");
    assertEquals(digest(marker.toString()), commit.inputs().get(0).inputDigest());
  }

  @Test void expiredReadingAndObsoleteTimerAreNotRevivedByClockAdvance() throws IOException {
    var expiry = vector("expiry");
    var row = vector("unit-temperature-late-reading").at("/samples/1");
    assertEquals(expiry.get("sampleId"), row.get("id"));
    var d2 = roundTrip(row.get("reading"), Reading.class);
    assertTrue(d2.validAt(Long.parseLong(expiry.get("lastValidMillis").stringValue())));
    assertEquals(Long.parseLong(expiry.get("expiresAtMillis").stringValue()), d2.expiresAtMillis());
    assertFalse(d2.validAt(d2.expiresAtMillis()));

    var actions = roundTrip(vector("commit"), RuntimeCommit.class).pendingActions();
    long generation = Long.parseLong(expiry.get("currentGeneration").stringValue());
    long progress = Long.parseLong(expiry.get("eventProgressMillis").stringValue());
    long clock = Long.parseLong(expiry.get("clockMillis").stringValue());
    assertFalse(actions.get(0).due(1, progress, clock));
    assertTrue(actions.get(1).due(1, progress, clock));
    assertFalse(actions.get(1).due(generation, progress, clock));
  }

  private static List<Value> byPump(List<Value> rows, String device) {
    return rows.stream().filter(v -> v.reading.report().deviceId().value().equals(device))
        .sorted(Comparator.comparing(v -> v.reading.order())).toList();
  }

  // 仅核对固定向量的参与时长。每台泵都必须覆盖全窗，不能缺一台后缩小分母。
  private static double mean(RuntimeWindow window, List<Value> rows, int expectedD1) {
    var d1 = contribution(window, byPump(rows, "D1"));
    var d2 = contribution(window, byPump(rows, "D2"));
    assertEquals(expectedD1, d1);
    assertEquals(40, d2);
    return (d1 + d2) / 2;
  }

  private static double contribution(RuntimeWindow window, List<Value> pump) {
    long area = 0;
    long covered = 0;
    for (int i = 0; i < pump.size(); i++) {
      var current = pump.get(i);
      long next = i + 1 < pump.size() ? pump.get(i + 1).reading.report().timestampMillis() : window.endMillis();
      long duration = Math.min(next, current.reading.expiresAtMillis()) - current.reading.report().timestampMillis();
      assertTrue(duration > 0);
      area += duration * current.celsius;
      covered += duration;
    }
    assertEquals(window.endMillis() - window.startMillis(), covered);
    return (double) area / covered;
  }
}
