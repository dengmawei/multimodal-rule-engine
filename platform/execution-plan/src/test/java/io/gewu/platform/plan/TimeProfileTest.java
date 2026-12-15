package io.gewu.platform.plan;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.WatermarkEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TimeProfileTest {
  private final TimeProfile profile = TimeProfile.require(NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);

  @Test void windowBoundaryAndLatenessAreHalfOpen() {
    var origin = time("2026-01-01T00:00:00Z");
    var boundary = time("2026-01-01T00:01:00Z");
    var last = time("2026-01-01T00:00:59.999Z");

    assertEquals(new TimeProfile.Window(origin, boundary), profile.windowAt(last, origin));
    assertEquals(new TimeProfile.Window(boundary, time("2026-01-01T00:02:00Z")),
        profile.windowAt(boundary, origin));
    assertEquals(new TimeProfile.Window(time("2025-12-31T23:59:00Z"), origin),
        profile.windowAt(time("2025-12-31T23:59:59.999Z"), origin));
    assertTrue(profile.isLate(last, boundary));
    assertFalse(profile.isLate(boundary, boundary));
    assertFalse(profile.isLate(last, null));
    assertFalse(profile.closes(new TimeProfile.Window(origin, boundary), last));
    assertTrue(profile.closes(new TimeProfile.Window(origin, boundary), boundary));
  }

  @Test void unsupportedPrecisionAndProfileAreRejected() {
    var watermark = time("2026-01-01T00:00:00.001Z");
    assertThrows(IllegalArgumentException.class,
        () -> profile.isLate(time("2026-01-01T00:00:00.000001Z"), watermark));
    assertThrows(IllegalArgumentException.class, () -> TimeProfile.require(new Identity("unknown")));
  }

  @Test void boundedProfilesRecognizeTheirWireContractAndRequireMillisecondControlEvents() {
    var intervalId = new Identity("interval-coverage-event-time-ms-v1");
    var gridId = new Identity("grid-alignment-event-time-ms-v1");
    var interval = TimeProfile.require(intervalId);
    var grid = TimeProfile.require(gridId);
    var coverage = IntervalCoverageContract.contract();
    var modeId = NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1;
    var mode = TimeProfile.require(modeId);
    var horizon = time("2026-01-01T00:01:30Z");
    var subMillisecond = time("2026-01-01T00:01:30.000001Z");

    assertTrue(interval.accepts(coverage));
    assertFalse(grid.accepts(coverage));
    assertFalse(profile.accepts(coverage));
    assertFalse(TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1.accepts(coverage));
    assertFalse(mode.accepts(coverage));
    assertTrue(mode.accepts(IntervalCoverageContract.modeContract()));
    assertFalse(interval.accepts(IntervalCoverageContract.modeContract()));
    for (var id : new Identity[] {intervalId, gridId, modeId}) {
      assertThrows(IllegalArgumentException.class, () -> new WatermarkEvent(id, subMillisecond, false, null, null));
      assertThrows(IllegalArgumentException.class, () -> new WatermarkEvent(id, null, true, horizon, subMillisecond));
      assertDoesNotThrow(() -> new WatermarkEvent(id, null, true, horizon, horizon));
    }
  }

  @Test void intervalProfileRecognizesCompleteDeviceRevisionsWithSingleBusinessKey() {
    var profile = TimeProfile.require(NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1);
    var base = IntervalCoverageContract.contract();
    var effective = Map.of("effectiveTime", new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null));
    var id = new Identity("mode-change-v1");
    var upsert = Set.of(EventContract.ChangeMode.UPSERT);
    var complete = new EventContract(id, Set.of("modeChange"), effective, base.keySemantics(), base.timeSemantics(),
        new EventContract.ChangeSemantics(upsert, List.of("entityKey"), true), Set.of("GOOD"));
    var partial = new EventContract(id, Set.of("modeChange"), effective, base.keySemantics(), base.timeSemantics(),
        new EventContract.ChangeSemantics(upsert, List.of("entityKey"), false), Set.of("GOOD"));
    assertTrue(profile.accepts(complete));
    assertFalse(profile.accepts(partial));
    assertFalse(TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1.accepts(complete));
  }

  @Test void oneSecondRangeCannotBeUsedAsANominalWindow() {
    var origin = time("2026-01-01T00:00:00.125Z");
    var oneSecondLater = time("2026-01-01T00:00:01.125Z");
    var sixtySecondsLater = time("2026-01-01T00:01:00.125Z");

    assertThrows(IllegalArgumentException.class,
        () -> profile.closes(new TimeProfile.Window(origin, oneSecondLater), oneSecondLater));
    assertThrows(IllegalArgumentException.class,
        () -> new TimeProfile.Window(origin, time("2026-01-01T00:01:00.126Z")));
    assertTrue(profile.closes(new TimeProfile.Window(origin, sixtySecondsLater), sixtySecondsLater));
  }

  @Test void boundedPublicationUsesHAndNeverReusesAlreadyPublishedProgress() {
    var horizon = time("2026-01-01T00:01:30Z");
    var lastEvent = time("2026-01-01T00:01:20Z");
    assertEquals(horizon, profile.finalPublication(horizon, time("2026-01-01T00:01:00Z"), lastEvent));
    assertEquals(horizon, profile.finalPublication(horizon, null, null));
    assertEquals(time("2026-01-01T00:01:30.001Z"), profile.finalPublication(horizon, horizon, lastEvent));
    assertEquals(lastEvent, profile.finalPublication(time("2026-01-01T00:01:15Z"), null, lastEvent));
    var maximum = new TimestampValue(Instant.MAX.getEpochSecond(), 999_000_000);
    assertThrows(IllegalArgumentException.class, () -> profile.finalPublication(horizon, maximum, null));
  }

  static TimestampValue time(String value) {
    var instant = Instant.parse(value);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }
}
