package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static io.gewu.platform.worker.commit.PointStreamTest.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PointEvent;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory.Paused;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

/** 真实 Kafka、Redis、调度和恢复。授权、时钟与点输出由固定位次样本提供。 */
class PointStreamIT {
  private final List<String> trace = new ArrayList<>();
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private final List<PartitionBatch> retained = new ArrayList<>();

  @Test void orderInitializationRepairAndIdleExpiry() throws Exception {
    try (var kafka = new SchedulerKafka(); var redis = new ProjectionRedis()) {
      kafka.start();
      redis.start();
      var log = kafka.newLog();
      var mirror = new RedisPartitionMirror(redis.client);
      var key = RedisPartitionMirror.key(G1);
      trace.add("Kafka " + log + " Redis localhost:" + redis.port);
      PartitionSnapshot checkpoint;
      List<PointEvent> expected;
      try (var journal = kafka.open(log, START, VERSION, permit(1))) {
        var stream = journal.trackPoints(permit(1), List.of(BINDING), new Gate());
        var first = append(journal, 1, sample(20, 101, 0, "25"), sample(21, 102, 5, "30"));
        var cut = journal.head();
        var zero = PartitionSnapshot.initial(journal);
        var projection = new PartitionProjection(journal, permit(1), zero.checkpoint(), zero.bytes(), mirror, io, 2);
        assertNull(projection.status().failure());
        checkpoint = projection.checkpoint();
        var old = redis.client.hgetAll(key);
        var next = append(journal, 1, sample(22, 103, 9, "35"), sample(23, 104, 10, "35"));
        assertEquals(Outcome.COMMITTED, journal.submit(first).outcome());
        projection.committed(() -> {});
        await().atMost(15, SECONDS).until(() -> !projection.status().scheduled());
        assertNull(projection.status().failure());
        var current = redis.client.hgetAll(key);
        var field = RedisPartitionMirror.field(next.steps().get(1).changes().get(0));
        assertEquals(next.steps().get(1).changes().get(0).replacement(), current.get(field));
        assertEquals("30", stream.initialize(KEY, READER, cut, at(10)).value());
        var start = stream.initialize(KEY, id("first"), journal.head(), at(10));
        assertEquals(4, start.startAfter());
        assertEquals(List.of("35", "35"), stream.read(KEY, id("restored"), journal.head(), 2, 10)
            .events().stream().map(PointEvent::value).toList());
        trace.add("Redis position=4 value=35; frozen position=2 value=30; replay after=2 values=35,35");

        redis.client.hset(key, old);
        assertEquals(old, redis.client.hgetAll(key));
        projection.refresh();
        assertEquals(current, redis.client.hgetAll(key));
        assertEquals(1, redis.client.del(key));
        projection.refresh();
        assertEquals(current, redis.client.hgetAll(key));
        trace.add("rollback 4 -> 2 -> 4 and DEL -> 4; verified complete hash including header");

        var capacity = new Capacity(16, 200000);
        var limits = new Limits(1, 1, 1, 1, capacity, capacity, capacity, Duration.ofSeconds(1), true);
        try (var scheduler = new PartitionScheduler<Integer>(limits, (s, r, v, stage, group) -> G1.partitionId())) {
          var base = new PartitionProjection(journal, permit(1), checkpoint.checkpoint(), checkpoint.bytes(), mirror, io, 2);
          scheduler.registerRecovered(base, unused -> 0, new Quota(1, 1, 1),
              (state, event) -> fail("expiry must not call operator"), retained::add);
          assertTrue(scheduler.expirePoints(permit(1), at(25).minusNanos(1)).isEmpty());
          var clocks = Executors.newSingleThreadScheduledExecutor();
          try {
            var clock = scheduler.startPointClock(permit(1), clocks, Clock.fixed(at(25), ZoneOffset.UTC),
                Duration.ofMillis(50));
            await().atMost(20, SECONDS).until(() -> scheduler.status(permit(1)).phase() == Phase.IDLE
                && journal.head().commitSeq() == 3 && !base.status().scheduled());
            assertFalse(clock.isDone());
            clock.cancel(false);
          } finally {
            clocks.shutdownNow();
          }
          assertTrue(scheduler.expirePoints(permit(1), at(99)).isEmpty());
          assertEquals(1, retained.size());
          assertEquals(24, journal.head().nextPosition());
          assertEquals(PointStream.State.EXPIRED, stream.initialize(KEY, READER, journal.head(), at(99)).state());
          assertEquals(retained.get(0).steps().get(0).changes().get(0).replacement(), redis.client.hget(key, field));
          trace.add("idle expiry due=25 sample=10 timer=1 inputNext=24 still invalid at 99");
        }
        append(journal, 1, sample(24, 107, 100, "37"));
        var page = stream.read(KEY, READER, journal.head(), 0, 10);
        assertEquals(5, page.events().stream().filter(e -> e.value() != null).count());
        assertEquals(1, stream.read(KEY, id("first"), journal.head(), start.startAfter(), 10).events()
            .stream().filter(e -> e.value() != null).count());
        append(journal, 1, sample(25, 108, 101, null), sample(26, 109, 102, null));
        assertEquals(INPUT, stream.initialize(KEY, READER, journal.head(), at(102)).cause());
        append(journal, 1, sample(27, 110, 103, "37"));
        expected = stream.read(KEY, READER, journal.head(), 0, 10).events();
        assertEquals(8, expected.size());
        assertEquals("EXPIRED", expected.get(4).invalidReason());
        assertEquals("SENSOR_OFFLINE", expected.get(6).invalidReason());
        assertEquals(at(100).toString(), expected.get(6).sampleTime());
        trace.add("explicit invalidation x2 -> one event at 101, sample=100, cause=P101/de; recovery at 103");
      }

      try (var takeover = kafka.open(log, START, VERSION, permit(2))) {
        var stream = takeover.trackPoints(permit(2), List.of(BINDING), new Gate());
        var projection = new PartitionProjection(takeover, permit(2), checkpoint.checkpoint(), checkpoint.bytes(),
            mirror, io, 2);
        assertNull(projection.status().failure());
        assertEquals(expected, stream.read(KEY, READER, takeover.head(), 0, 10).events());
        assertEquals(6, takeover.head().commitSeq());
        assertEquals(8, stream.initialize(KEY, READER, takeover.head(), at(104)).startAfter());
        var snapshot = redis.client.hgetAll(key);
        var last = takeover.committed(6).steps().get(0).changes().get(0);
        assertEquals(last.replacement(), snapshot.get(RedisPartitionMirror.field(last)));
        trace.add("takeover epoch=2 checkpointBatch=1 headBatch=6 Redis=8 all 8 events equal");

        var broken = kafka.newLog();
        try (var fault = kafka.newFaultLog(broken)) {
          fault.fenceAndReplay(entry -> fail());
          fault.append(new Entry(Entry.FORMAT, permit(1), START, null), () -> {});
          for (int n : List.of(1, 3)) {
            var batch = takeover.committed(n);
            fault.append(new Entry(Entry.FORMAT, permit(1), batch.reference().result(), batch), () -> {});
          }
        }
        var gap = assertThrows(Paused.class, () -> kafka.open(broken, START, VERSION, permit(2)));
        assertEquals(2, gap.detail().fromSeq());
        assertEquals(2, gap.detail().toSeq());
        assertEquals("PARTITION_REPLAY_GAP", gap.detail().reason());
        assertEquals(snapshot, redis.client.hgetAll(key));
        trace.add("missing batch [2,2] -> PARTITION_REPLAY_GAP; Redis unchanged");
      }
      Files.writeString(Path.of("target/point-sequence.json"), WorkerPreparationCodec.write(expected));
      Files.write(Path.of("target/point-repair.txt"), trace);
    } finally {
      io.shutdownNow();
    }
  }
}
