package io.gewu.platform.worker.ingress;

import static io.gewu.platform.contracts.RuntimeWindow.ProgressSource.*;
import static io.gewu.platform.worker.ingress.BranchTimeline.Action.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.RuntimeWindow.Policy;
import io.gewu.platform.contracts.RuntimeWindow.ProgressSource;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.IngressBranch.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class BranchTimelineTest {
  private static Identity id(String value) { return new Identity(value); }
  private static final Identity FAST = id("timely"), FULL = id("complete"), UNIT = id("U01");
  private static final Lane A = new Lane(0, id("D1")), B = new Lane(0, id("D2"));
  private static final Partition IN = new Partition(id("plant-a"), id("run"), id("v2"), id("read"), id("in"));
  private static final Partition TARGET = new Partition(IN.spaceId(), IN.runScope(), IN.version(), id("compute"), UNIT);
  private static final StreamRef REF = new StreamRef(IN.spaceId(), id("pumps-1"), id("temperature"),
      new Revision("1"), new Revision("2"));
  private static final DataStreamContract STREAM = new DataStreamContract(1, REF,
      List.of(new PointField("properties.temperature", id("temperature"), ValueType.Primitive.INT32, "℃")));
  private static final PackageDigest GRANT = PackageDigest.ofBytes("read".getBytes(UTF_8));
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final RuntimeJsonCodec WIRE = new RuntimeJsonCodec();

  private final InMemoryJournal log = new InMemoryJournal();
  private long now;
  private boolean authorized = true;
  private final Clock clock = new Clock() {
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
    @Override public Instant instant() { return Instant.ofEpochMilli(now); }
  };

  private static IngressBranch branch(Identity id, ProgressSource source, Lane... lanes) {
    return new IngressBranch(REF, id, UNIT, source == NONE ? Policy.TIMELY : Policy.STRICT,
        source, source == BOUNDED_DISORDER ? 2 : 0, 15000,
        Arrays.stream(lanes).map(l -> new Input(l, List.of(id("temperature")))).toList());
  }

  private static Subscription plan(IngressBranch... branches) {
    return Subscription.timed(new Key(STREAM, GRANT, id("live")), IN, Map.of(0, 1L, 1, 0L),
        TARGET.stageId(), List.of(branches));
  }

  private IngressRun open(Subscription plan, int epoch) {
    var owner = new Permit(IN, epoch, id("p" + epoch));
    return new IngressRun(plan, (space, run, version, stage, key) -> key, (s, p) -> {}, owner,
        log.open(plan.start(), plan.version(), owner), (s, p, c) -> {
          if (!authorized) throw new SecurityException();
        }, clock);
  }

  private static Control signal(Action action, Proof... proofs) {
    return new Control(REF, action, List.of(proofs), null, null, null);
  }

  private static Control cutoff(long end) {
    return new Control(REF, CUTOFF, List.of(), FAST, end, end);
  }

  private static Frame frame(IngressRun run, int index) {
    return Frame.decode(run.input(TARGET, index).orElseThrow().source());
  }

  private static String raw(String device, long time) {
    return "{\"deviceId\":\"" + device + "\",\"timestamp\":" + time + ",\"properties\":{\"temperature\":10}}";
  }

  private Read data(IngressRun run, String device, long sample) {
    var request = run.request(0);
    var read = new Read(request.cursor(), request.cursor().from(), raw(device, sample), now);
    assertTrue(request.commit(read, b -> {}));
    return read;
  }

  @Test void replayScenarioAgainstBothUpstreamVersionsAcrossTheCut() throws Exception {
    var name = "unit-temperature-late-reading.json";
    var fixture = JSON.readTree(Files.readString(Path.of("../build-support/local-integration/pump-samples/v2", name)));
    var vector = JSON.readTree(Files.readString(Path.of("../contract-json/src/test/resources/runtime/v2", name)));
    var fast = WIRE.read(vector.get("timely").toString(), RuntimeWindow.class);
    var full = WIRE.read(vector.get("complete").toString(), RuntimeWindow.class);
    var plan = plan(branch(FAST, NONE, A, B), branch(FULL, VERIFIED_MARKER, A, B));
    var run = open(plan, 1);
    var expected = new ArrayList<RuntimeWindow.Reading>();
    for (var action : fixture.get("actions")) {
      now = action.get("at").longValue() * 1000;
      if (action.has("sample")) {
        var row = vector.get("samples").get(expected.size());
        var reading = WIRE.read(row.get("reading").toString(), RuntimeWindow.Reading.class);
        expected.add(reading);
        assertEquals(action.get("id"), row.get("id"));
        var request = run.request(0);
        var record = new Read(request.cursor(), action.at("/local/1").longValue(), row.get("raw").stringValue(), now);
        assertTrue(request.commit(record, batch -> assertEquals(2, batch.steps().get(0).downstream().size())));
        assertFalse(request.commit(record, ignored -> fail()));
      } else if (action.get("action").stringValue().equals("deadline")) {
        run.control(cutoff(action.get("end").longValue() * 1000), b -> {});
        assertEquals(4L, run.next().get(0));
        assertNull(run.status(FULL).closedThrough());
        run = open(plan, 2);
      } else if (action.get("action").stringValue().equals("progress")) {
        long w = action.get("through").longValue() * 1000;
        run.control(signal(PROGRESS, new Proof(A, 1, 5, w), new Proof(B, 1, 5, w)), b -> {});
      }
    }

    var restored = open(plan, 3);
    assertEquals(Map.of(0, 5L, 1, 0L), restored.next());
    assertEquals(fast.marker(), frame(restored, 6).marker());
    assertEquals(List.of(4L, 4L), frame(restored, 6).positions().stream().map(Position::next).toList());
    assertEquals(full.marker(), frame(restored, 9).marker());
    assertTrue(restored.input(TARGET, 10).isEmpty());

    var accepted = new HashMap<Identity, List<Long>>();
    for (int i = 0; i < 10; i++) {
      var f = frame(restored, i);
      assertEquals(frame(run, i), f);
      if (f.action() != DATA) continue;
      var reading = f.reading();
      var original = expected.get((int) reading.report().position().position() - 1);
      original.requireSameSource(reading);
      if (f.branchId().equals(FULL)) assertEquals(original, reading);
      var window = f.branchId().equals(FULL) ? full : fast;
      assertEquals(window.accepts(reading), !f.late());
      if (!f.late()) accepted.computeIfAbsent(f.branchId(), ignored -> new ArrayList<>())
          .add(reading.report().position().position());
    }
    assertEquals(Map.of(FAST, List.of(1L, 2L, 3L), FULL, List.of(1L, 2L, 3L, 4L)), accepted);
    assertEquals(RuntimeIdentities.sampling(frame(restored, 7).sample(), UNIT, List.of()).triggerId(),
        RuntimeIdentities.sampling(frame(restored, 8).sample(), UNIT, List.of()).triggerId());
  }

  @Test void twoPointsOfTheSameReportCreateOneSamplingTriggerPerPump() throws Exception {
    var actions = JSON.readTree(Files.readString(Path.of(
        "../build-support/local-integration/pump-samples/v2/two-minutes.json"))).get("actions");
    var pressure = List.of(id("inlet"), id("outlet"));
    var ref = new StreamRef(IN.spaceId(), REF.sourceInstanceId(), id("pump"), new Revision("1"), new Revision("2"));
    var stream = new DataStreamContract(1, ref, List.of(
        new PointField("properties.inlet", id("inlet"), ValueType.Primitive.FLOAT64, "MPa"),
        new PointField("properties.outlet", id("outlet"), ValueType.Primitive.FLOAT64, "MPa"),
        new PointField("properties.temperature", id("temperature"), ValueType.Primitive.INT32, "℃"),
        new PointField("properties.power", id("power"), ValueType.Primitive.INT32, "kW")));
    var branches = List.of(A, B).stream().map(lane -> new IngressBranch(ref, lane.device(), lane.device(),
        Policy.TIMELY, NONE, 0, 15000, List.of(new Input(lane, pressure)))).toList();
    var plan = Subscription.timed(new Key(stream, GRANT, id("live")), IN, Map.of(0, 1L), TARGET.stageId(), branches);
    var run = open(plan, 1);
    var triggers = new HashSet<Identity>();
    var positions = new HashMap<Identity, Integer>();
    for (var row : actions) {
      if (!row.has("sample")) continue;
      now = row.get("at").longValue() * 1000;
      var device = id(row.at("/local/0").stringValue());
      var offset = row.at("/local/1").longValue();
      var fields = row.get("fields");
      // 样本压力小数文本按冻结字段转 JSON 数字，四点仍在同一原报内。
      var raw = """
          {"deviceId":"%s","timestamp":%d,"properties":{"inlet":%s,"outlet":%s,"temperature":%d,"power":%d}}
          """.formatted(device.value(), row.get("sample").longValue() * 1000, fields.get("inlet").stringValue(),
              fields.get("outlet").stringValue(), fields.get("temperature").intValue(), fields.get("power").intValue());
      var request = run.request(0);
      var read = new Read(request.cursor(), offset, raw, now);
      assertTrue(request.commit(read, b -> assertEquals(1, b.steps().get(0).downstream().size())));
      assertFalse(request.commit(read, b -> fail()));
      var target = new Partition(IN.spaceId(), IN.runScope(), IN.version(), TARGET.stageId(), device);
      var event = run.input(target, positions.merge(device, 1, Integer::sum) - 1).orElseThrow();
      var frame = Frame.decode(event.source());
      var sample = frame.sample();
      assertEquals(pressure, frame.points());
      assertEquals(device, sample.rule().subjectId());
      assertEquals(4, sample.reports().get(0).points().size());
      assertEquals(offset, event.trigger().offset());
      assertEquals(raw, new String(PartitionUpdate.decode(frame.source()), UTF_8));
      assertTrue(triggers.add(RuntimeIdentities.sampling(sample, id("pump"), List.of()).triggerId()));
      if (offset == 48) assertEquals(Map.of(A.device(), 24, B.device(), 24), positions);
    }
    assertEquals(50, triggers.size());
    assertEquals(51L, run.next().get(0));
  }

  @Test void minimumOnlyUsesRealDependenciesAndResumeDoesNotRollBack() {
    var only = id("only-A");
    var plan = plan(branch(FULL, VERIFIED_MARKER, A, B), branch(only, VERIFIED_MARKER, A));
    var run = open(plan, 1);
    now = 100;
    data(run, "D1", 50);
    run.control(signal(PROGRESS, new Proof(A, 1, 2, 60L)), b -> {});
    assertEquals(60, run.status(only).closedThrough());
    assertEquals(List.of(B), run.status(FULL).blocking());
    assertNull(run.status(FULL).closedThrough());
    assertNull(run.status(FULL).positions().get(1).lastOffset());

    run.control(signal(IDLE, new Proof(B, 1, 2, null)), b -> {});
    assertEquals(60, run.status(FULL).closedThrough());
    run.control(signal(IDLE, new Proof(A, 2, 2, null)), b -> {});
    assertTrue(run.status(FULL).blocking().isEmpty());
    assertEquals(60, run.status(FULL).closedThrough());
    assertThrows(IllegalStateException.class, () -> data(run, "D2", 40));

    var restored = open(plan, 2);
    restored.control(signal(RESUME, new Proof(B, 2, 2, null)), b -> {});
    assertEquals(60, restored.status(FULL).closedThrough());
    data(restored, "D2", 59);
    data(restored, "D2", 60);
    assertEquals(RESUME, frame(restored, 7).action());
    assertTrue(frame(restored, 8).late());
    assertFalse(frame(restored, 9).late());
    restored.control(signal(PROGRESS, new Proof(B, 3, 4, 55L)), b -> {});
    assertEquals(60, restored.status(FULL).closedThrough());
    restored.control(signal(PROGRESS, new Proof(B, 4, 4, 70L)), b -> {});
    assertEquals(70, restored.status(FULL).closedThrough());
    assertEquals(60, restored.status(only).closedThrough());
  }

  @Test void rejectStaleAuthorityWrongPrefixAndUncommittedOrRegressingProofs() {
    var plan = plan(branch(FULL, VERIFIED_MARKER, A));
    var run = open(plan, 1);
    var proof = signal(PROGRESS, new Proof(A, 1, 1, 80L));
    authorized = false;
    assertThrows(SecurityException.class, () -> run.control(proof, b -> fail()));
    authorized = true;
    assertThrows(SecurityException.class, () -> run.control(proof, b -> authorized = false));
    authorized = true;
    for (var stale : List.of(new Proof(A, 1, 2, 80L), new Proof(A, 2, 1, 80L), new Proof(B, 1, 1, 80L)))
      assertThrows(IllegalStateException.class, () -> run.control(signal(PROGRESS, stale), b -> fail()));
    assertThrows(IllegalStateException.class, () -> run.control(proof, b -> { throw new IllegalStateException(); }));
    assertNull(run.status(FULL).closedThrough());

    log.after = b -> { throw new IllegalStateException("lost"); };
    assertThrows(PartitionJournal.Uncertain.class, () -> run.control(proof, b -> {}));
    assertThrows(IllegalStateException.class, () -> run.status(FULL));
    var next = open(plan, 2);
    assertEquals(80, next.status(FULL).closedThrough());
    assertThrows(IllegalStateException.class, () -> next.control(proof, b -> fail()));
    assertThrows(IllegalStateException.class, () ->
        next.control(signal(PROGRESS, new Proof(A, 2, 1, 79L)), b -> fail()));
    assertThrows(IllegalStateException.class, () -> open(plan(branch(FULL, VERIFIED_MARKER, A, B)), 3));
  }

  @Test void boundedDisorderRequiresAcceptedMaximumAndCannotUseFutureOrOtherDevice() {
    var run = open(plan(branch(FULL, BOUNDED_DISORDER, A, B)), 1);
    now = 100;
    assertThrows(IllegalArgumentException.class, () -> data(run, "D1", 101));
    assertEquals(1L, run.next().get(0));
    data(run, "D1", 90);
    data(run, "D2", 80);
    data(run, "D1", 89);
    assertThrows(IllegalArgumentException.class, () ->
        run.control(signal(PROGRESS, new Proof(B, 1, 4, 88L)), b -> fail()));
    run.control(signal(PROGRESS, new Proof(A, 1, 4, 88L), new Proof(B, 1, 4, 78L)), b -> {});
    assertEquals(78, run.status(FULL).closedThrough());
    assertEquals(List.of(B), run.status(FULL).blocking());
    data(run, "D1", 83);
    assertTrue(frame(run, 4).violatesProgress());
    assertFalse(frame(run, 4).late());
    assertEquals(90L, run.status(FULL).positions().get(0).maximumMillis());
  }

  @Test void crossPartitionCutKeepsTheCommittedPrefixEvenWhenAPolledRecordIsPending() {
    var other = new Lane(1, B.device());
    var run = open(plan(branch(FAST, NONE, A, other), branch(FULL, VERIFIED_MARKER, A, other)), 1);
    now = 200;
    data(run, "D1", 20);
    var request = run.request(1);
    var pending = new Read(request.cursor(), 0, raw("D2", 30), 90L);
    run.control(new Control(REF, CUTOFF, List.of(), FAST, 100L, 200L), b -> {});
    var mark = frame(run, 2);
    assertEquals(List.of(2L, 0L), mark.positions().stream().map(Position::next).toList());
    assertEquals(200L, mark.marker().cutoffMillis());
    assertEquals(100L, mark.closedThrough());
    assertFalse(mark.delayed());
    assertTrue(request.commit(pending, b -> {}));
    assertTrue(frame(run, 3).late());
    assertFalse(frame(run, 4).late());
    assertEquals(90L, frame(run, 4).reading().firstReceivedAtMillis());
    assertEquals(1L, frame(run, 4).reading().sourceOrder());
    run.control(signal(PROGRESS, new Proof(A, 1, 2, 160L), new Proof(other, 1, 1, 110L)), b -> {});
    assertEquals(110L, run.status(FULL).closedThrough());
    assertEquals(List.of(other), run.status(FULL).blocking());
    assertEquals(List.of(2L, 1L), frame(run, 5).positions().stream().map(Position::next).toList());
  }

  @Test void rejectMixedGuaranteesStaleParsersAndProducerTimestamps() {
    var incompatible = plan(branch(FULL, VERIFIED_MARKER, A), branch(id("other"), BOUNDED_DISORDER, A));
    assertThrows(IllegalArgumentException.class, () -> open(incompatible, 1));
    var stale = new StreamRef(REF.spaceId(), REF.sourceInstanceId(), REF.streamId(),
        REF.streamRevision(), new Revision("1"));
    var wrong = new IngressBranch(stale, FULL, UNIT, Policy.STRICT, VERIFIED_MARKER, 0, 15000,
        List.of(new Input(A, List.of(id("temperature")))));
    assertThrows(IllegalArgumentException.class, () -> plan(wrong));
    assertThrows(IllegalStateException.class, () -> SharedKafkaReader.FirstReceipt.platformAppendTime()
        .require(new SourceCatalog.Offset(SourceCatalog.Source.of(REF), 0, 1), GRANT,
            org.apache.kafka.common.record.TimestampType.CREATE_TIME, 100));
  }

  @Test void receiptSurvivesReplayAndDelayedCutIsExplicit() {
    now = 100;
    var plan = plan(branch(FAST, NONE, A));
    var run = open(plan, 1);
    var request = run.request(0);
    var raw = raw("D1", 10);
    for (var invalid : Arrays.asList(null, 101L))
      assertThrows(IllegalArgumentException.class, () ->
          request.commit(new Read(request.cursor(), 1, raw, invalid), b -> fail()));
    assertTrue(request.commit(new Read(request.cursor(), 1, raw, 20L), b -> {}));
    run.control(cutoff(90L), b -> {});
    assertTrue(frame(run, 1).delayed());
    assertThrows(IllegalStateException.class, () -> run.control(cutoff(90L), b -> fail()));
    var restored = open(plan, 2);
    assertEquals(20, frame(restored, 0).reading().firstReceivedAtMillis());
    assertEquals(100, frame(restored, 0).reading().takenAtMillis());
    assertThrows(IllegalStateException.class, () ->
        restored.request(0).commit(new Read(request.cursor(), 1, raw, 30L), b -> fail()));
    data(restored, "D9", 10);
    assertTrue(restored.input(TARGET, 2).isEmpty());
    var other = restored.request(1);
    assertThrows(IllegalStateException.class, () ->
        other.commit(new Read(other.cursor(), 0, raw, 20L), b -> fail()));
  }
}
