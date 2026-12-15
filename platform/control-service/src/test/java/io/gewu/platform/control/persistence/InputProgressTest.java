package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.InputProgress.Cursor;
import io.gewu.platform.control.domain.InputProgress.Dependency;
import io.gewu.platform.control.domain.InputProgress.Request;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InputProgressTest {
  private static final Revision REVISION = new Revision("1");

  @Test void continuousPolicyIsExplicitInTheExistingRegistrationEnvelope() {
    var envelope = """
        {"dependencies":{"value":"1"},"partitions":[{"id":"p0","sourceEpoch":1}],
         "continuous":{"segmentSize":256,"maxRetainedPositions":512}}
        """;
    var parsed = WorkerPreparationCodec.read(envelope.getBytes(StandardCharsets.UTF_8),
        InputProgress.RegistrationRequest.class);
    assertEquals("p0", parsed.partitions().get(0).id());
    assertNull(parsed.analysisRange());
    assertTrue(WorkerPreparationCodec.write(parsed).contains("\"maxRetainedPositions\":512"));
  }

  @Test void legacySourceStillRejectsPositionBeyondItsFixedMaximum() {
    var partition = new Dependency("a", "lane-a", 1);
    var cursor = Cursor.initial("run", partition);
    for (long position = 1; position <= 256; position++) {
      cursor = InputProgress.admit(cursor, input(partition, position, Kind.WATERMARK, position));
    }
    var last = cursor;
    assertEquals("TIME_INPUT_FINITE_LANE_LIMIT", assertThrows(RunStartException.class,
        () -> InputProgress.admit(last, input(partition, 257, Kind.WATERMARK, 257))).code());
  }

  @Test void continuousLaneCrossesTheLegacyMaximumWithoutChangingPositionAndRejectsSourceEnd() {
    var partition = new Dependency("a", "lane-a", 1);
    var policy = new InputProgress.ContinuousPolicy(256, 512);
    var cursor = Cursor.initial("run", partition);
    for (long position = 1; position <= 260; position++) {
      cursor = InputProgress.admit(cursor, input(partition, position, Kind.WATERMARK, position), policy);
    }

    assertEquals(260, cursor.admitted());
    assertEquals(260, cursor.admittedSourcePosition());
    assertEquals(1, policy.segmentOf(256));
    assertEquals(2, policy.segmentOf(257));
    assertEquals(257, policy.firstPosition(2));
    assertEquals(512, policy.lastPosition(2));
    var last = cursor;
    assertEquals("TIME_INPUT_CONTINUOUS_END_UNSUPPORTED", assertThrows(RunStartException.class,
        () -> InputProgress.admit(last, input(partition, 261, Kind.INPUT_END, 0), policy)).code());
  }

  @Test void sourceRetentionPolicyHasFiniteSegmentAndPositionBounds() {
    assertThrows(IllegalArgumentException.class, () -> new InputProgress.ContinuousPolicy(257, 512));
    assertThrows(IllegalArgumentException.class, () -> new InputProgress.ContinuousPolicy(256, 255));
    assertThrows(IllegalArgumentException.class, () -> new InputProgress.ContinuousPolicy(256, 4097));
    var policy = new InputProgress.ContinuousPolicy(256, 512);
    long finalSegment = policy.segmentOf(Long.MAX_VALUE);
    assertEquals(Long.MAX_VALUE, policy.lastPosition(finalSegment));
    assertThrows(IllegalArgumentException.class, () -> policy.firstPosition(finalSegment + 1));
  }

  @Test void progressCannotSkipALanePositionOrSettleBeforeItsPredecessor() {
    var partition = new Dependency("a", "lane-a", 3);
    var initial = Cursor.initial("run", partition);
    var first = input(partition, 1, Kind.WATERMARK, 60);
    var second = input(partition, 2, Kind.WATERMARK, 70);
    assertEquals("TIME_INPUT_LANE_GAP", assertThrows(RunStartException.class,
        () -> InputProgress.admit(initial, second)).code());

    var admitted = InputProgress.admit(InputProgress.admit(initial, first), second);
    assertEquals(2, admitted.admitted());
    assertEquals(0, admitted.settled());
    assertNull(InputProgress.safeWatermark(null, List.of(admitted)));
    assertEquals("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER", assertThrows(RunStartException.class,
        () -> InputProgress.settle(admitted, second)).code());
    assertEquals(60_000L, InputProgress.settle(admitted, first).settledWatermarkMillis());
  }

  @Test void fixedUnknownDependencyBlocksProgressUntilItsEmptyWatermarkSettles() {
    var a = new Dependency("a", "lane-a", 1);
    var b = new Dependency("b", "lane-b", 1);
    var first = apply(Cursor.initial("run", a), input(a, 1, Kind.WATERMARK, 60));
    var neverReported = Cursor.initial("run", b);
    var emptyProgress = input(b, 1, Kind.WATERMARK, 65);
    var admitted = InputProgress.admit(neverReported, emptyProgress);

    assertNull(InputProgress.safeWatermark(null, List.of(first, neverReported)));
    assertNull(InputProgress.safeWatermark(null, List.of(first, admitted)));
    assertEquals(60_000L, InputProgress.safeWatermark(null,
        List.of(first, InputProgress.settle(admitted, emptyProgress))));
  }

  @Test void idleKeepsTheLastFiniteWatermarkAndResumeCannotRegressIt() {
    var a = new Dependency("a", "lane-a", 1);
    var b = new Dependency("b", "lane-b", 1);
    var first = apply(Cursor.initial("run", a), input(a, 1, Kind.WATERMARK, 60));
    var second = apply(Cursor.initial("run", b), input(b, 1, Kind.WATERMARK, 55));
    assertEquals(55_000L, InputProgress.safeWatermark(null, List.of(first, second)));

    second = apply(second, input(b, 2, Kind.INPUT_IDLE, 0));
    assertEquals(60_000L, InputProgress.safeWatermark(55_000L, List.of(first, second)));
    first = apply(first, input(a, 2, Kind.INPUT_IDLE, 0));
    assertEquals(60_000L, InputProgress.safeWatermark(60_000L, List.of(first, second)));
    second = apply(second, input(b, 3, Kind.INPUT_RESUME, 0));
    assertEquals(60_000L, InputProgress.safeWatermark(60_000L, List.of(first, second)));
  }

  @Test void sourceEpochAndOrderedControlTransitionsAreEnforcedAtAdmission() {
    var expected = new Dependency("a", "lane-a", 1);
    var initial = Cursor.initial("run", expected);
    var wrong = input(new Dependency("a", "lane-a", 2), 1, Kind.WATERMARK, 60);
    assertEquals("TIME_INPUT_SOURCE_FENCED", assertThrows(RunStartException.class,
        () -> InputProgress.admit(initial, wrong)).code());
    var watermark = InputProgress.admit(initial, input(expected, 1, Kind.WATERMARK, 60));
    assertEquals("TIME_INPUT_WATERMARK_REGRESSION", assertThrows(RunStartException.class,
        () -> InputProgress.admit(watermark, input(expected, 2, Kind.WATERMARK, 59))).code());
    var idle = InputProgress.admit(watermark, input(expected, 2, Kind.INPUT_IDLE, 0));
    assertEquals("TIME_INPUT_CONTROL_ORDER_INVALID", assertThrows(RunStartException.class,
        () -> InputProgress.admit(idle, input(expected, 3, Kind.WATERMARK, 62))).code());
    var end = InputProgress.admit(idle, input(expected, 3, Kind.INPUT_END, 0));
    assertEquals("TIME_INPUT_CONTROL_ORDER_INVALID", assertThrows(RunStartException.class,
        () -> InputProgress.admit(end, input(expected, 4, Kind.INPUT_RESUME, 0))).code());
  }

  static Cursor apply(Cursor cursor, Request request) {
    var admitted = InputProgress.admit(cursor, request);
    return InputProgress.settle(admitted, request);
  }

  static Request input(Dependency partition, long sequence, Kind kind, long watermarkSeconds) {
    var position = new LanePosition(new Identity(partition.sourcePartition()), partition.sourceEpoch(), sequence,
        new Identity(partition.laneId()), sequence);
    return new Request(REVISION, new Input(kind, position, new Identity(partition.laneId() + "-" + sequence),
        kind == Kind.WATERMARK ? new TimestampValue(watermarkSeconds, 0) : null, null));
  }
}
