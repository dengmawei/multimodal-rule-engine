package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Result;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.SchedulerKafka;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.host.SamplingGroupRunner.Snapshot;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 精确压差样包、宿主受管状态和真实 Kafka。模拟输入映射、控制许可与原尝试保管。 */
class SamplingSchedulerIT {
  private static final Partition PARTITION = new Partition(id("plant-a"), id("run"), id("v1"), id("pressure"), id("p0"));
  private static final Boundary START = new Boundary(PARTITION, 0, 0, PackageDigest.ofBytes(new byte[0]));
  private static final Identity VERSION = id("pressure-v1");
  private static final Permit OWNER = new Permit(PARTITION, 1, id("writer"));
  private final SamplingEventJsonCodec codec = new SamplingEventJsonCodec();
  private final List<String> trace = new ArrayList<>();

  private static Identity id(String value) { return new Identity(value); }

  @Test void samePumpPreservesEveryCallbackAcrossBatchSizesAndKafkaReopen(@TempDir Path root) throws Exception {
    var input = codec.readEvent(Files.readString(Path.of("../execution-plan/src/test/resources/sampling/v1/event-2.json")));
    try (var broker = new SchedulerKafka()) {
      broker.start();
      SamplingPackageIT.withRunner(root, (runner, operator, context) -> {
        var baseline = replay(broker, runner, input, 1);
        var batched = replay(broker, runner, input, 4);
        assertEquals(baseline, batched);
        assertEquals(9, batched.stream().map(Step::trigger).distinct().count());
        assertEquals(18, batched.stream().flatMap(s -> s.downstream().stream()).map(StageInput::messageId).distinct().count());
        trace.add("equalSteps=" + batched.size() + " uniqueOutputs=18");
      });
    }
    Files.write(Path.of("target/scheduler-evidence.txt"), trace);
  }

  private List<Step> replay(SchedulerKafka broker, SamplingGroupRunner runner, SamplingEvent input, int batch)
      throws Exception {
    var log = broker.newLog();
    var capacity = new Capacity(16, 64_000);
    var limits = new Limits(batch, 1, 1, 1, capacity, capacity, new Capacity(batch, 32_000),
        Duration.ofSeconds(10), true);
    var first = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var retained = new ArrayList<Attempt>();
    var pool = new PartitionScheduler<Optional<Snapshot>>(limits, (space, run, version, stage, key) -> id("p0"));
    try (var journal = broker.open(log, START, VERSION, OWNER)) {
      try (pool) {
        pool.register(OWNER, START, VERSION, Optional.empty(), new Quota(1, 1, 1),
            (previous, event) -> pressure(runner, previous, event), candidate -> {
              retained.add(candidate.reference());
              if (candidate.predecessor().commitSeq() == 0) {
                first.countDown();
                try {
                  assertTrue(release.await(15, SECONDS));
                } catch (InterruptedException failure) {
                  throw new AssertionError(failure);
                }
              }
            }, journal);

        assertEquals(Admission.ACCEPTED, pool.offer(OWNER, Event.sampling(0, input)));
        assertTrue(first.await(15, SECONDS));
        for (int i = 1; i <= 8; i++) {
          assertEquals(Admission.ACCEPTED, pool.offer(OWNER, Event.sampling(i, shifted(input, i * 100))));
        }
        assertTrue(pool.status(OWNER).committed().isEmpty());
        release.countDown();
        await().atMost(45, SECONDS).untilAsserted(() ->
            assertEquals(Phase.IDLE, pool.status(OWNER).phase(), () -> pool.status(OWNER).toString()));
        assertEquals("9", pool.status(OWNER).committed().orElseThrow().values().get("groups"));
        assertEquals(1 + 8 / batch, journal.head().commitSeq());
        assertEquals(Phase.CANCELLED, pool.cancel(OWNER));
        assertEquals(Admission.STOPPED, pool.offer(OWNER, Event.sampling(9, shifted(input, 900))));
      } finally {
        release.countDown();
        assertTrue(pool.awaitTermination(Duration.ofSeconds(30)));
      }
    }

    var steps = new ArrayList<Step>();
    try (var recovered = broker.open(log, START, VERSION, new Permit(PARTITION, 2, id("successor")))) {
      assertEquals(9, recovered.head().nextPosition());
      assertEquals(retained.size(), recovered.head().commitSeq());
      for (var attempt : retained) {
        assertEquals(Outcome.COMMITTED, recovered.lookup(attempt).outcome());
        var committed = recovered.committed(attempt.result().commitSeq());
        steps.addAll(committed.steps());
        trace.add("batch=" + batch + " seq=" + attempt.result().commitSeq() + " steps=" + committed.steps().size()
            + " next=" + attempt.result().nextPosition() + " digest=" + attempt.result().frameDigest().value());
      }
      trace.add("epoch=2 confirmed=" + retained.size() + " groups=9 " + log);
    }
    return steps;
  }

  private static SamplingEvent shifted(SamplingEvent sample, int delta) {
    var reports = sample.reports().stream().map(report -> {
      var source = report.position();
      var next = new DataStreamContract.RecordPosition(source.stream(), source.partition(), source.position() + delta);
      return new SamplingEvent.Report(next, report.deviceId(), report.timestampMillis(), report.points(), report.payloadDigest());
    }).toList();
    return new SamplingEvent(1, sample.rule(), reports);
  }

  private Candidate<Optional<Snapshot>> pressure(SamplingGroupRunner runner, Optional<Snapshot> previous, Event event) {
    var sample = codec.readEvent(new String(PartitionUpdate.decode(event.source()), UTF_8));
    var inlet = SamplingPackageIT.input("in-" + event.position(), "inlet", "0.30");
    var outlet = SamplingPackageIT.input("out-" + event.position(), "outlet", "1.00");
    var result = runner.invoke(sample, List.of(inlet, outlet), new PublicValue.TimestampValue(0, 0), previous);
    assertEquals(event.trigger().itemId(), result.groupId());
    var state = result.state();
    assertEquals(Long.toString(event.position() + 1), state.values().get("groups"));
    assertEquals(Set.of("groups", "latest"), state.values().keySet());
    var changes = new TreeMap<>(state.values()).entrySet().stream().map(entry ->
        new Change(Store.STATE, state.nodeId(), state.subject(), id(entry.getKey()),
            PartitionUpdate.encode(entry.getValue().getBytes(UTF_8)))).toList();
    var outputs = result.outputs().stream().map(output -> {
      var identity = new Result(PARTITION.spaceId(), PARTITION.runScope(), state.nodeId(),
          event.trigger(), id(output.portId()), 0).outputId();
      var body = new EventRecordJsonCodec().encode(new EventRecord(identity, output.value(), Map.of()));
      return new StageInput(id("next"), id("p0"), identity, PartitionUpdate.encode(body.getBytes(UTF_8)));
    }).toList();
    var step = new Step(event.position(), event.kind(), event.trigger(), event.source(), changes,
        List.of(), outputs, List.of());
    return new Candidate<>(Optional.of(state), step);
  }
}
