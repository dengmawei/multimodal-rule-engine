package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PackagePath;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.ExecutionRound.Control;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import io.gewu.platform.plan.ExecutionRound.Timer;
import io.gewu.platform.sdk.NodeRequirements;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static io.gewu.platform.plan.TimeProfileTest.time;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionRoundTest {
  @Test void finalPublicationKeepsTheAnalysisRangeAndRejectsEpochMillisOverflow() {
    var profile = TimeProfile.POINT_EVENT_TIME_MS_V1;
    var end = new io.gewu.platform.contracts.PublicValue.TimestampValue(90, 0);
    var published = new io.gewu.platform.contracts.PublicValue.TimestampValue(120, 0);
    assertEquals(new io.gewu.platform.contracts.PublicValue.TimestampValue(120, 1_000_000),
        profile.finalPublication(end, published, published));
    var last = new io.gewu.platform.contracts.PublicValue.TimestampValue(125, 0);
    assertEquals(last, profile.finalPublication(end, published, last));
    var lastRepresentable = java.time.Instant.ofEpochMilli(Long.MAX_VALUE);
    var max = new io.gewu.platform.contracts.PublicValue.TimestampValue(lastRepresentable.getEpochSecond(), lastRepresentable.getNano());
    var overflow = assertThrows(IllegalArgumentException.class, () -> profile.finalPublication(end, max, last));
    assertEquals("FINAL_PUBLICATION_TIME_OVERFLOW", overflow.getMessage());
  }
  private static final LanePosition W_POSITION = new LanePosition(id("p0"), 1, 256, id("lane-a"), 17);
  private static final TimestampValue DUE = time("2026-01-01T00:01:00Z");
  private static final TimestampValue OBSERVED = time("2026-01-01T00:01:40Z");

  @Test void aProtectedBaseReplacesThePrefixWithoutChangingLegacyWorkEncoding() {
    var binding = binding("scope", "branch", 1);
    var watermark = ExecutionRound.input(binding, 1, null, OBSERVED,
        new Input(Kind.WATERMARK, W_POSITION, id("w"), DUE, null));
    var anchor = frame(watermark, 1);
    var round = ExecutionRound.control(binding, 2, anchor.reference(), OBSERVED,
        new Control(Kind.WATERMARK_CALLBACK, watermark.input().deliveryId(), DUE, null));
    var legacy = new TimeExecutionWork(round, "key", List.of(anchor), null, List.of());
    assertFalse(WorkerPreparationCodec.write(legacy).contains("replayBase"));
    var base = new TimeReplayBase(anchor, "key", List.of(), List.of());
    var compact = new TimeExecutionWork(round, "key", List.of(), null, List.of(), null, null, base);
    assertEquals(compact, WorkerPreparationCodec.read(
        WorkerPreparationCodec.write(compact).getBytes(StandardCharsets.UTF_8), TimeExecutionWork.class));
    assertThrows(IllegalArgumentException.class,
        () -> new TimeExecutionWork(watermark, "key", List.of(), null, List.of(), null, null, base));
    assertThrows(IllegalArgumentException.class,
        () -> new TimeReplayBase(anchor, "key", List.of(), List.of(
            new TimeReplayBase.TimerCell(timer(7), true), new TimeReplayBase.TimerCell(timer(7), false))));
  }

  @Test void aMigrationCopyRequiresAContinuousPrefixOfTheSameConfirmedUnit() {
    var owner = binding("scope", "branch", 1);
    var watermark = ExecutionRound.input(owner, 1, null, OBSERVED,
        new Input(Kind.WATERMARK, W_POSITION, id("w"), DUE, null));
    var anchor = frame(watermark, 1);
    var callback = ExecutionRound.control(owner, 2, anchor.reference(), OBSERVED,
        new Control(Kind.WATERMARK_CALLBACK, watermark.input().deliveryId(), DUE, null));
    var delta = frame(callback, 2);
    var base = new TimeReplayBase(anchor, "D42", List.of(), List.of());
    var initial = new TimeUnitPreparation.Copy(id("migration"), owner, "D42", null, base,
        List.of(), anchor.reference());
    var catchup = new TimeUnitPreparation.Copy(id("migration"), owner, "D42", anchor.reference(), null,
        List.of(delta), delta.reference());

    assertNotEquals(initial.digest(), catchup.digest());
    assertEquals(catchup, WorkerPreparationCodec.read(WorkerPreparationCodec.write(catchup)
        .getBytes(StandardCharsets.UTF_8), TimeUnitPreparation.Copy.class));
    assertThrows(IllegalArgumentException.class, () -> new TimeUnitPreparation.Copy(id("migration"), owner, "D42", null,
        null, List.of(delta), delta.reference()));
    assertThrows(IllegalArgumentException.class, () -> new TimeUnitPreparation.Copy(id("migration"), owner, "D42",
        anchor.reference(), null, List.of(delta), anchor.reference()));
    var different = binding("other-scope", "branch", 1);
    assertThrows(IllegalArgumentException.class, () -> new TimeUnitPreparation.Copy(id("migration"), different, "D42",
        null, base, List.of(), anchor.reference()));
  }

  @Test void sourceWatermarkAndItsDerivedRoundsUseIndependentSequences() {
    var binding = binding("scope", "branch", 1);
    var watermark = ExecutionRound.input(binding, 301, null, OBSERVED, new Input(
        Kind.WATERMARK, W_POSITION, id("watermark-60"), DUE, null));
    var first = frame(watermark, 1);

    var timer = timer(7);
    var fire = ExecutionRound.timer(binding, 302, first.reference(), OBSERVED, timer);
    var second = frame(fire, 2);

    var publish = ExecutionRound.control(binding, 303, second.reference(), OBSERVED,
        new Control(Kind.PUBLISH_WATERMARK, watermark.input().deliveryId(), DUE, null));
    var third = frame(publish, 3);

    assertEquals(256, watermark.sourcePosition().orElseThrow().sourcePosition());
    assertTrue(fire.sourcePosition().isEmpty());
    assertTrue(publish.sourcePosition().isEmpty());
    assertEquals(3, third.reference().stateSeq());
    assertEquals(third, ExecutionTimeCodec.readFrame(ExecutionTimeCodec.writeFrame(third)));
    assertEquals(fire, ExecutionTimeCodec.readRound(ExecutionTimeCodec.writeRound(fire)));
    assertNotEquals(fire.triggerId(), publish.triggerId());
  }

  @Test void sourceAndProgressPayloadsAreNotInterchangeable() {
    assertThrows(IllegalArgumentException.class, () ->
        new Input(Kind.WATERMARK, W_POSITION, id("invalid"), DUE, "{}"));
    assertThrows(IllegalArgumentException.class, () ->
        new Input(Kind.DATA, W_POSITION, id("invalid"), null, null));
    assertThrows(IllegalArgumentException.class, () ->
        new Input(Kind.TIMER, W_POSITION, id("invalid"), DUE, null));
    assertThrows(IllegalArgumentException.class, () ->
        new Input(Kind.WATERMARK, W_POSITION, id("invalid"), null, null));
    assertThrows(IllegalArgumentException.class, () ->
        new Control(Kind.FINALIZE, id("end"), DUE, OBSERVED));
  }

  @Test void dataUsesCanonicalAppendRecordsWithNoSubMillisecondTruncation() {
    var aligned = new Input(Kind.DATA, W_POSITION, id("original-data"), null, measurement(DUE));
    var round = ExecutionRound.input(binding("scope", "branch", 1), 301, null, OBSERVED, aligned);
    assertEquals(round, ExecutionTimeCodec.readRound(ExecutionTimeCodec.writeRound(round)));
    assertThrows(RuntimeException.class, () ->
        new Input(Kind.DATA, W_POSITION, id("unsupported-data"), null, measurement(new TimestampValue(60, 1))));
    assertThrows(RuntimeException.class, () ->
        new Input(Kind.DATA, W_POSITION, id("not-a-record"), null, "{}"));
  }

  @Test void completeUpsertRoundAndFrameRequireTheStageExchangeProfile() {
    var old = binding("scope", "branch", 1);
    var exchange = new Binding(old.runId(), old.runScope(), old.stageId(), old.unitId(), old.commitBranchId(),
        old.ownerEpoch(), old.permitId(), old.runSpecFingerprint(), id("stage-exchange-event-time-ms-v1"));
    var codec = new EventRecordJsonCodec();
    var event = new EventRecord(id("e2"), new OutputRecord("association", new PublicValue.TextValue("G1"),
        DUE, new PublicValue.ObjectValue(Map.of()), new Quality(Set.of("GOOD"), null, List.of()),
        new RecordChange.Upsert(id("G1"), new Revision("2"))), Map.of());
    String payload = codec.encode(event);
    var input = new Input(Kind.DATA, W_POSITION, id("exchange-data"), null, payload);
    assertThrows(IllegalArgumentException.class, () -> ExecutionRound.input(old, 1, null, OBSERVED, input));
    var round = ExecutionRound.input(exchange, 1, null, OBSERVED, input);
    assertEquals(round, ExecutionTimeCodec.readRound(ExecutionTimeCodec.writeRound(round)));

    var output = new ExecutionFrame.Emission(id("result"), id("out"), ExecutionFrame.OutputKind.DATA, null, payload);
    var frame = ExecutionFrame.of(round, 1, List.of(), List.of(), List.of(), null, List.of(output));
    assertEquals(frame, ExecutionTimeCodec.readFrame(ExecutionTimeCodec.writeFrame(frame)));
    var oldRound = ExecutionRound.input(old, 1, null, OBSERVED,
        new Input(Kind.DATA, W_POSITION, id("source-data"), null, measurement(DUE)));
    assertThrows(IllegalArgumentException.class, () ->
        ExecutionFrame.of(oldRound, 1, List.of(), List.of(), List.of(), null, List.of(output)));
  }

  @Test void aTimerFrameCannotDropItsConsumptionOrEmitProgressBeforeData() {
    var trigger = timer(3);
    var round = ExecutionRound.timer(binding("scope", "branch", 1), 1, null, OBSERVED, trigger);
    var consume = new ExecutionFrame.TimerChange(ExecutionFrame.TimerAction.CONSUME, trigger);
    var state = new ExecutionFrame.StateChange(new ExecutionFrame.StateKey(id("statistics"), id("sum"), "\"0\""),
        id("public-value-json"), new Revision("1"), null);
    var data = new ExecutionFrame.Emission(id("window-60"), id("out"), ExecutionFrame.OutputKind.DATA,
        null, measurement(DUE));
    var watermark = new ExecutionFrame.Emission(id("watermark-60"), id("out"), ExecutionFrame.OutputKind.WATERMARK,
        DUE, null);

    assertThrows(IllegalArgumentException.class, () ->
        ExecutionFrame.of(round, 1, List.of(state), List.of(), List.of(), null, List.of(data)));
    assertThrows(IllegalArgumentException.class, () ->
        ExecutionFrame.of(round, 1, List.of(state), List.of(consume), List.of(), null, List.of(watermark, data)));
    var candidate = ExecutionFrame.of(round, 1, List.of(state), List.of(consume), List.of(), null, List.of(data));
    var restored = ExecutionTimeCodec.readFrame(ExecutionTimeCodec.writeFrame(candidate));
    assertEquals(candidate, restored);
    assertEquals(candidate.reference(), restored.reference());
  }

  @Test void aCompletedFinalizationCannotRetainAPendingWatermarkOrReusePublishedTime() {
    var published = time("2026-01-01T00:00:30Z");
    var horizon = time("2026-01-01T00:01:30Z");
    assertThrows(IllegalArgumentException.class, () -> new ExecutionFrame.Progress(
        published, DUE, ExecutionFrame.WatermarkStep.TIMERS_PENDING, horizon, horizon, true));
    assertThrows(IllegalArgumentException.class, () -> new ExecutionFrame.Progress(
        horizon, null, ExecutionFrame.WatermarkStep.NONE, horizon, horizon, true));

    var round = ExecutionRound.control(binding("scope", "branch", 1), 8, null, OBSERVED,
        new Control(Kind.FINALIZE, id("end"), horizon, horizon));
    var completed = new ExecutionFrame.Progress(published, null, ExecutionFrame.WatermarkStep.NONE,
        horizon, horizon, true);
    var frame = ExecutionFrame.of(round, 1, List.of(), List.of(), List.of(), completed, List.of());
    assertEquals(completed, ExecutionTimeCodec.readFrame(ExecutionTimeCodec.writeFrame(frame)).progress());
  }

  @Test void legacyLoaderRejectsUnrecognizedAndUnavailableManifestDemands() {
    assertTrue(SamplePlanAdmission.meetsPackageRequirements(manifest(Set.of("PORT_DISCOVERY_V1"))));
    assertFalse(SamplePlanAdmission.meetsPackageRequirements(manifest(Set.of("EVENT_TIME_TIMER_V1"))));
    assertFalse(SamplePlanAdmission.meetsPackageRequirements(manifest(Set.of("NAMESPACED_VALUE_STATE_V1"))));
    assertFalse(SamplePlanAdmission.meetsPackageRequirements(manifest(Set.of("UNKNOWN_REQUIRED_V1"))));
  }

  @Test void rejectsCrossScopeCrossBranchAndSkippedPredecessors() {
    var binding = binding("scope", "branch", 1);
    assertThrows(IllegalArgumentException.class, () -> ExecutionRound.timer(binding, 8,
        new FrameRef(id("other"), id("stage"), id("unit"), id("branch"), 7, digest("frame")),
        OBSERVED, timer(1)));
    assertThrows(IllegalArgumentException.class, () -> ExecutionRound.timer(binding, 8,
        new FrameRef(id("scope"), id("stage"), id("unit"), id("other"), 7, digest("frame")),
        OBSERVED, timer(1)));
    var run = ExecutionRound.timer(binding, 8,
        new FrameRef(id("scope"), id("stage"), id("unit"), id("branch"), 2, digest("frame")),
        OBSERVED, timer(1));
    assertThrows(IllegalArgumentException.class, () -> frame(run, 4));
  }

  @Test void timerTriggerIdentityIgnoresReassignmentButIncludesGenerationAndScope() {
    var first = ExecutionRound.timer(binding("scope", "branch", 1), 7, null, OBSERVED, timer(3));
    var retry = ExecutionRound.timer(binding("scope", "new-branch", 2), 9, null, OBSERVED, timer(3));
    var newRegistration = ExecutionRound.timer(binding("scope", "new-branch", 2), 10, null, OBSERVED, timer(4));
    var otherScope = ExecutionRound.timer(binding("other", "branch", 1), 7, null, OBSERVED, timer(3));

    assertEquals(first.triggerId(), retry.triggerId());
    assertNotEquals(first.triggerId(), newRegistration.triggerId());
    assertNotEquals(first.triggerId(), otherScope.triggerId());
  }

  @Test void recoveredBranchCanReferenceOnlyTheOriginalUnitAndPreservesTriggerIdentity() {
    var prior = binding("scope", "branch", 1);
    var source = ExecutionRound.input(prior, 1, null, OBSERVED,
        new Input(Kind.WATERMARK, W_POSITION, id("watermark"), DUE, null));
    var base = frame(source, 1);
    String original = ExecutionTimeCodec.writeFrame(base);
    var target = binding("scope", "replacement", 2);
    var timer = timer(1);

    var resumed = ExecutionRound.afterRecovery(target, 2, base.reference(), OBSERVED, null, timer, null);
    assertEquals(resumed, ExecutionTimeCodec.readRound(ExecutionTimeCodec.writeRound(resumed)));
    assertEquals(ExecutionRound.timer(prior, 2, base.reference(), OBSERVED, timer).triggerId(), resumed.triggerId());
    assertEquals(original, ExecutionTimeCodec.writeFrame(base));
    assertThrows(IllegalArgumentException.class, () -> ExecutionRound.afterRecovery(
        binding("other-scope", "replacement", 2), 2, base.reference(), OBSERVED, null, timer, null));
    assertThrows(IllegalArgumentException.class, () -> ExecutionRound.afterRecovery(prior, 2, base.reference(),
        OBSERVED, null, timer, null));
  }

  @Test void millisecondRuntimeRejectsASubMillisecondTimerBeforeAnSdkCallback() {
    assertThrows(IllegalArgumentException.class, () ->
        new Timer(id("statistics"), id("end-60"), 1, 1, new TimestampValue(60, 1), null));
    assertEquals(DUE, timer(1).dueTime());
  }

  @Test void newWireRejectsUnknownRevisionAndDoesNotDecodeAsTheLegacyRound() {
    var round = ExecutionRound.timer(binding("scope", "branch", 1), 9, null, OBSERVED, timer(3));
    var wire = ExecutionTimeCodec.writeRound(round);

    assertThrows(RuntimeException.class, () ->
        ExecutionTimeCodec.readRound(wire.replace("event-time-round-v1", "event-time-round-v2")));
    assertThrows(RuntimeException.class, () ->
        WorkerPreparationCodec.read(wire.getBytes(StandardCharsets.UTF_8), SampleRound.Work.class));
    assertThrows(RuntimeException.class, () -> ExecutionTimeCodec.readRound(wire + "{}"));
  }

  @Test void legacyWorkRetainsStoredShapeAndDigestAtItsOriginalMaximumPosition() {
    String golden = """
        {"commandId":"command","sessionId":"session","runId":"run","commandDigest":"sha256:5d347fd948b66308f502c3f65c8f7e12ff1c5cf8c760bcdfb188ae1ec7b8b618","layoutDigest":"sha256:1dc5ae5b68174891b6aa9850aa05ee0d9ae8a20468d9517259951a2dd9e9c0f0","stageId":"stage","unitId":"unit","permitId":"permit","commitBranchId":"branch","ownerEpoch":1,"sequence":256,"deliveryId":"delivery","eventDigest":"sha256:b8e1f80bd70ae0784c7855a451731b745fddb67749d23f637be9082b75e9575b","event":"event","observedMillis":1735689600000,"state":null}
        """.strip();
    var work = WorkerPreparationCodec.read(golden.getBytes(StandardCharsets.UTF_8), SampleRound.Work.class);
    assertEquals(golden, WorkerPreparationCodec.write(work));
    assertEquals("sha256:66955c83f127347d05392d7f89d0dfc0ba72492cd7ff879177ce474975f83d8d", work.digest());
    assertThrows(RuntimeException.class, () -> WorkerPreparationCodec.read(
        golden.replace("\"sequence\":256", "\"sequence\":257").getBytes(StandardCharsets.UTF_8),
        SampleRound.Work.class));
    assertThrows(RuntimeException.class, () -> ExecutionTimeCodec.readRound(golden));
  }

  private static ExecutionFrame frame(ExecutionRound round, long sequence) {
    var timers = round.timer() == null ? List.<ExecutionFrame.TimerChange>of()
        : List.of(new ExecutionFrame.TimerChange(ExecutionFrame.TimerAction.CONSUME, round.timer()));
    return ExecutionFrame.of(round, sequence, List.of(), timers, List.of(), null, List.of());
  }

  private static Timer timer(long generation) {
    return new Timer(id("statistics"), id("end-60"), generation, 1, DUE, null);
  }

  private static Binding binding(String scope, String branch, long epoch) {
    return new Binding(id("run"), id(scope), id("stage"), id("unit"), id(branch), epoch, id("permit"), digest("plan"),
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);
  }

  private static Identity id(String value) {
    return new Identity(value);
  }

  private static PackageDigest digest(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8));
  }

  private static String measurement(TimestampValue time) {
    var value = new OutputRecord("measurement", new PublicValue.TextValue("D1"), time,
        new PublicValue.ObjectValue(Map.of()), new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    return new AppendEventJsonCodec().encode(new EventRecord(id("e1"), value, Map.of()));
  }

  private static Manifest manifest(Set<String> required) {
    return new Manifest("1.1-candidate", "fixture", "1", "test.statistics", new PackagePath("definition.json"),
        new PackagePath("schema.json"), new Manifest.Compatibility(1, 1, 17, "wp01-candidate-1"), required,
        Set.of(), Map.of(), new Manifest.Backend("java-plugin", new PackagePath("backend/entry.jar"),
            null, "fixture.Planner", "fixture.Factory"),
        new Manifest.Frontend("iframe", new PackagePath("frontend/index.html"), null, Set.of()),
        null, null, List.of(), Map.of());
  }
}
