package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class IntervalCoverageWireTest {
  private final EventRecordJsonCodec codec = new EventRecordJsonCodec();
  private final EventContract union = IntervalCoverageContract.contract();
  private final TimestampValue origin = new TimestampValue(1_000, 0);
  private final TimestampValue end = new TimestampValue(1_010, 0);

  @Test
  void validatesOnlyTheSelectedBranchAndPreservesItsExactValue() {
    var interval = interval(new DecimalValue(new BigDecimal("7.125000")), "KNOWN", NullValue.INSTANCE, "GOOD");
    codec.requireContract(interval, union);
    assertEquals(interval, codec.decode(codec.encode(interval)));
    codec.requireContract(boundary(end), union);
    assertThrows(WireException.class, () -> codec.requireContract(
        event("coverageBoundary", interval.payload().values(), "GOOD"), union));
    assertThrows(WireException.class, () -> codec.requireContract(
        event("quantityInterval", boundary(end).payload().values(), "GOOD"), union));
    assertThrows(WireException.class,
        () -> codec.requireContract(interval(NullValue.INSTANCE, "KNOWN", NullValue.INSTANCE, "GOOD"), union));
    assertThrows(WireException.class, () -> codec.requireContract(
        interval(new DecimalValue(new BigDecimal("0.000000")), "UNKNOWN", new TextValue("RESET"), "UNKNOWN"), union));
  }

  @Test
  void usesOrderedExplanationsToAdvanceCoverageAndKeepsUnknownExplicit() {
    var unknown = interval(NullValue.INSTANCE, "UNKNOWN", new TextValue("RESET"), "UNKNOWN");
    var start = new IntervalCoverageContract.Prefix(origin, end);
    assertThrows(IllegalArgumentException.class, () -> start.accept(IntervalCoverageContract.read(boundary(end))));
    var explained = start.accept(IntervalCoverageContract.read(unknown));
    assertEquals(origin, explained.closedThrough());
    var closed = explained.accept(IntervalCoverageContract.read(boundary(end)));
    assertEquals(end, closed.closedThrough());
    assertEquals(closed, closed.accept(IntervalCoverageContract.read(boundary(end))));
    assertThrows(IllegalArgumentException.class, () -> closed.accept(IntervalCoverageContract.read(boundary(origin))));
    assertThrows(IllegalArgumentException.class, () -> closed.accept(IntervalCoverageContract.read(unknown)));
  }

  @Test
  void modeIntervalsUseTheSameCoverageRulesAndKeepUnknownDurationExplicit() {
    var modeUnion = IntervalCoverageContract.modeContract();
    var unknown = mode("UNKNOWN", "UNKNOWN", origin, end);
    var prefix = new IntervalCoverageContract.Prefix(origin, end);

    codec.requireContract(unknown, modeUnion);
    assertEquals(unknown, codec.decode(codec.encode(unknown)));
    var interval = (IntervalCoverageContract.ModeInterval) IntervalCoverageContract.readMode(unknown);
    assertEquals(10_000L, interval.durationMillis());
    assertEquals(IntervalCoverageContract.Mode.UNKNOWN, interval.mode());
    assertThrows(IllegalArgumentException.class, () -> prefix.accept(IntervalCoverageContract.readMode(boundary(end))));
    assertEquals(end, prefix.accept(interval).accept(IntervalCoverageContract.readMode(boundary(end))).closedThrough());
    assertThrows(WireException.class, () -> codec.requireContract(unknown, union));
    assertThrows(WireException.class, () -> codec.requireContract(mode("FAULT", "UNKNOWN", origin, end), modeUnion));
    assertThrows(WireException.class, () -> codec.requireContract(mode("RUNNING", "GOOD", end, end), modeUnion));
  }

  @Test
  void keepsDiscriminatedSchemaOnTheWireAndOmitsItForLegacyContracts() {
    var encoded = JsonSupport.write(RecordWire.writeStable(union));
    assertTrue(encoded.contains("recordKindFields"));
    assertEquals(union, RecordWire.read(JsonSupport.parse(encoded), EventContract.class, ""));
    var legacy = new EventContract(union.contractId(), Set.of("measurement"), union.fields(), union.keySemantics(),
        union.timeSemantics(), union.changeSemantics(), union.qualityCodes());
    var original = JsonSupport.write(RecordWire.writeStable(legacy));
    assertFalse(original.contains("recordKindFields"));
    assertEquals(legacy, RecordWire.read(JsonSupport.parse(original), EventContract.class, ""));
  }

  private EventRecord interval(io.gewu.platform.contracts.PublicValue quantity, String quality,
      io.gewu.platform.contracts.PublicValue reason, String flag) {
    return event("quantityInterval", Map.of("coverageDomain", new TextValue("energy"), "intervalId", new TextValue("original"),
        "start", origin, "end", end, "quality", new TextValue(quality), "quantity", quantity,
        "unit", new TextValue("kWh"), "reason", reason), flag);
  }

  private EventRecord boundary(TimestampValue at) {
    return event("coverageBoundary", Map.of("coverageDomain", new TextValue("energy"), "closedThrough", at), "GOOD");
  }

  private EventRecord mode(String mode, String flag, TimestampValue start, TimestampValue finish) {
    return event("modeInterval", Map.of("coverageDomain", new TextValue("energy"), "intervalId",
        new TextValue("mode-original"), "start", start, "end", finish, "mode", new TextValue(mode)), flag);
  }

  private EventRecord event(String kind, Map<String, io.gewu.platform.contracts.PublicValue> values, String flag) {
    return new EventRecord(new Identity("position-1"), new OutputRecord(kind, new TextValue("M1"), end,
        new ObjectValue(values), new Quality(Set.of(flag), null, List.of()), new RecordChange.Append()), Map.of());
  }
}
