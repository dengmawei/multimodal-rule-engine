package io.gewu.platform.json;

import static io.gewu.platform.json.RuntimeIdentities.sampling;
import static io.gewu.platform.json.RuntimeVectors.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.SamplingEvent.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.sdk.TimerEvent;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

class RuntimeSamplingVectorTest {
  private final Identity pump = new Identity("pump");

  @Test void originalEventsAreReadWithoutInventingNewTimeOrDeliveryEvidence() throws IOException {
    var expected = JsonSupport.parse(fixture("v1/digests"));
    for (int i : List.of(1, 2)) {
      var body = fixture("v1/event-" + i);
      var receipt = fixture("v1/receipt-" + i);
      var view = WIRE.readLegacyEvent(body);
      var historical = WIRE.readLegacyReceipt(receipt);
      assertTrue(view.missing().contains(RuntimeJsonCodec.Missing.BRANCH_TAKEOVER));
      assertTrue(historical.missing().contains(RuntimeJsonCodec.Missing.TARGET_CONFIRMATION));
      assertEquals(SAMPLING.readEvent(body), view.value());
      assertEquals(SAMPLING.readReceipt(receipt), historical.value());
      assertEquals(expected.get("event-" + i).stringValue(), digest(SAMPLING.writeEvent(view.value())).value());
      assertEquals(expected.get("receipt-" + i).stringValue(),
          digest(SAMPLING.writeReceipt(historical.value())).value());
      var calculation = sampling(view.value(), pump, List.of());
      assertEquals(historical.value().sampleGroupId(), calculation.sampleGroupId());
      assertEquals(historical.value().triggerId(), calculation.triggerId());
      assertThrows(WireException.class, () -> WIRE.read(receipt, RuntimeCommit.Lookup.class));
      assertThrows(WireException.class, () -> WIRE.readLegacyEvent(
          body.replace("\"formatVersion\": 1", "\"formatVersion\": 7")));
    }
    var timer = new TimerEvent(new Identity("close"), new TimestampValue(10, 0), 1, 1, null);
    assertEquals(RuntimeWindow.Domain.EVENT_TIME, WIRE.legacyTimerDomain(timer));
    var newFrame = fixture("v2/commit");
    assertThrows(WireException.class, () -> SAMPLING.readEvent(newFrame));
    assertThrows(WireException.class, () -> SAMPLING.readReceipt(newFrame));
  }

  @Test void incompleteGroupMayCommitStateButCannotProduceResultsOrHandoffs() throws IOException {
    var waiting = roundTrip(vector("waiting-group"), RuntimeCommit.class);
    var event = WIRE.readLegacyEvent(fixture("v1/event-1")).value();
    WIRE.requireSample(waiting, 0, 0, event);
    var original = event.reports().get(0);
    var changed = new Report(original.position(), original.deviceId(), original.timestampMillis(),
        original.points(), digest("conflicting bytes"));
    var conflict = new SamplingEvent(1, event.rule(), List.of(changed));
    assertEquals(sampling(event, pump, List.of()), sampling(conflict, pump, List.of()));
    assertThrows(IllegalArgumentException.class, () -> WIRE.requireSample(waiting, 0, 0, conflict));
    assertEquals(digest(SAMPLING.writeEvent(event)), waiting.inputs().get(0).inputDigest());
    assertNull(waiting.calculations().get(0).triggerId());
    assertTrue(waiting.handoffs().isEmpty());
    waiting.requireAppend(new RuntimeCommit.Authority(waiting.predecessor(), 7, waiting.permitId(),
        Map.of(new Identity("pressure"), 20L), waiting.stateFormat(), null));
    var regular = WIRE.read(fixture("v2/commit"), RuntimeCommit.class);
    assertThrows(IllegalArgumentException.class, () ->
        sampling(event, pump, regular.calculations().get(0).results()));
    assertThrows(IllegalArgumentException.class, () -> new RuntimeCommit(2, waiting.predecessor(), 7,
        waiting.permitId(), 1, waiting.inputs(), waiting.stateFormat(), waiting.stateDigest(), List.of(),
        waiting.calculations(), regular.handoffs()));
    var complete = WIRE.readLegacyEvent(fixture("v1/event-2")).value();
    assertThrows(IllegalArgumentException.class, () -> WIRE.requireSample(waiting, 0, 0, complete));
  }

  @Test void sameReportTwoPointsReplayNewOffsetAndContentConflict() throws IOException {
    var vector = vector("replay");
    var source = new Source(new Identity("plant-a"), new Identity("pumps-1"));
    var ref = new StreamRef(source.spaceId(), source.sourceInstanceId(), new Identity("pressure"),
        new Revision("1"), new Revision("1"));
    var fields = List.of("inlet", "outlet").stream().map(name -> new PointField(
        "properties." + name, new Identity(name), ValueType.Primitive.FLOAT64, "MPa")).toList();
    var stream = new DataStreamContract(1, ref, fields);
    var rule = new Rule(new DeviceKey(source, new Identity("D001")), new Identity("P001"),
        Policy.COMPLETE_AT_TIME, Set.of(new Identity("inlet"), new Identity("outlet")));
    var committed = new HashMap<Offset, Report>();
    var triggered = new HashSet<Identity>();
    for (int i = 0; i < vector.get("positions").size(); i++) {
      var offset = new Offset(source, 0, Long.parseLong(vector.get("positions").get(i).stringValue()));
      var raw = new RawRecord(1, offset, """
          {"deviceId":"D001","timestamp":100,"properties":{"outlet":%s,"inlet":0.30}}"""
          .formatted(vector.get("values").get(i).stringValue()));
      var report = SAMPLING.report(stream, raw);
      assertEquals(2, report.points().size());
      var previous = Optional.ofNullable(committed.get(offset));
      var expected = vector.get("expected").get(i).stringValue();
      var identity = sampling(new SamplingEvent(1, rule, List.of(report)), pump, List.of());
      if (previous.isPresent()) {
        var prior = sampling(new SamplingEvent(1, rule, List.of(previous.get())), pump, List.of());
        assertEquals(prior, identity);
      }
      if ("REPORT_CONFLICT".equals(expected)) {
        var conflict = assertThrows(PointContractException.class,
            () -> rule.accept(report, previous, Optional.empty()));
        assertEquals(expected, conflict.code());
        continue;
      }

      var accepted = rule.accept(report, previous, Optional.empty());
      assertEquals(expected, accepted.isPresent() ? "TRIGGER" : "REPLAY");
      if (accepted.isPresent()) {
        assertTrue(accepted.get().triggersCalculation());
        assertTrue(triggered.add(Objects.requireNonNull(identity.triggerId())));
        committed.put(offset, report);
      }
    }
    assertEquals(2, triggered.size());
    assertEquals(2, committed.size());
  }
}
