package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory.Paused;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

/** 独占 Kafka 和 Redis。双目标逐请求核对原始调用和生效记录，避免幂等处理掩盖重复派发。 */
class PartitionProjectionIT {
  private final List<String> trace = new ArrayList<>();
  private final List<PartitionBatch> committed = new ArrayList<>();
  private final ExecutorService io = Executors.newFixedThreadPool(2);

  @Test void redisLossAndJournalTakeover() throws Exception {
    try (var kafka = new SchedulerKafka(); var redis = new ProjectionRedis();
         var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B")) {
      var routes = List.of(a.route(2), b.route(2));
      kafka.start();
      redis.start();
      var binding = kafka.newLog();
      var other = kafka.newLog();
      var mirror = new RedisPartitionMirror(redis.client);
      var key = RedisPartitionMirror.key(G1);
      var file = Path.of("target", "projection-checkpoint.json");
      Checkpoint proof;
      trace.add("redis=" + redis.port + " G1=" + binding);
      trace.add("other=" + other);

      var partition = new Partition(G1.spaceId(), G1.runScope(), G1.version(), G1.stageId(), id("p1"));
      var start = new Boundary(partition, 0, 80, START.frameDigest());
      var owner = new Permit(partition, 1, id("other"));
      var independent = new PartitionBatch(owner, start, id("other-state"), VERSION, List.of(input(80, "75", null)));
      try (var first = kafka.open(binding, START, VERSION, permit(1));
           var second = kafka.open(other, start, VERSION, owner);
           var delivery = new HttpDelivery(first, permit(1), (p, t) -> {}, routes)) {
        var base = PartitionSnapshot.initial(first);
        var projection = new PartitionProjection(first, permit(1), base.checkpoint(), base.bytes(), mirror, io, 2);
        assertNull(projection.status().failure());
        append(projection, batch(1, START, "first", input(20, "10", null)));
        assertEquals(first.head(), projection.status().applied());
        var snapshot = projection.checkpoint();
        proof = snapshot.checkpoint();
        Files.write(file, snapshot.bytes());
        var stale = redis.client.hgetAll(key);
        trace.add("base=" + proof);

        append(projection, batch(1, first.head(), "second", input(21, "40", "25"), input(22, "20", "30")));
        assertEquals(first.head(), projection.status().applied());
        assertCells(redis, key, "20", "40");
        for (int i = 0; i < 2; i++) {
          for (var target : List.of(id("A"), id("B"))) {
            var result = delivery.poll(target).toCompletableFuture().get(15, SECONDS);
            assertEquals(HttpDelivery.Operation.PUT, result.operation());
            assertEquals(State.ACKNOWLEDGED, result.status().progress().state());
          }
        }
        checkTargets(delivery, a, b);

        assertEquals(1, redis.client.del(key));
        redis.client.hset(key, stale);
        assertEquals(stale, redis.client.hgetAll(key));
        projection.refresh();
        assertNull(projection.status().failure());
        assertCells(redis, key, "20", "40");
        trace.add("rollback p0 seq=1 repaired to seq=2 next=23 values=20,40");

        assertEquals(1, redis.client.del(key));
        projection.refresh();
        assertNull(projection.status().failure());
        assertCells(redis, key, "20", "40");
        checkTargets(delivery, a, b);
        trace.add("DEL and rebuild p0 seq=2 next=23 values=20,40");

        second.submit(independent);
        redis.disconnect();
        append(projection, batch(1, first.head(), "third", input(23, "30", null)));
        var error = assertInstanceOf(PartitionProjection.Unavailable.class, projection.status().failure());
        assertTrue(projection.canAdvance(first.head()));
        append(projection, batch(1, first.head(), "fourth", input(24, "32", null)));
        assertFalse(projection.canAdvance(first.head()));
        assertEquals(2, projection.status().applied().commitSeq());
        trace.add("redis stopped " + error.getCause().getClass().getSimpleName()
            + " applied=2 head=4 lagLimit=2 canAdvance=false");
      }

      try (var takeover = kafka.open(binding, START, VERSION, permit(2));
           var peer = kafka.open(other, start, VERSION, new Permit(partition, 2, id("peer")));
           var delivery = new HttpDelivery(takeover, permit(2), (p, t) -> {}, routes)) {
        var recovered = new PartitionProjection(takeover, permit(2), proof, Files.readAllBytes(file), mirror, io, 2);
        assertInstanceOf(PartitionProjection.Unavailable.class, recovered.status().failure());
        assertFalse(recovered.canAdvance(takeover.head()));
        assertEquals(25, recovered.restored().at().nextPosition());
        assertEquals(4, recovered.restored().at().commitSeq());
        assertEquals(List.of(bytes("32"), bytes("40")),
            recovered.restored().cells().stream().map(PartitionBatch.Change::replacement).toList());
        trace.add("offline takeover epoch=2 p0 seq=4 next=25 values=32,40 paused");

        redis.start();
        assertFalse(redis.client.exists(key));
        recovered.refresh();
        assertNull(recovered.status().failure());
        assertTrue(recovered.canAdvance(takeover.head()));
        assertEquals(takeover.head(), recovered.status().applied());
        assertCells(redis, key, "32", "40");
        checkTargets(delivery, a, b);
        var zero = PartitionSnapshot.initial(peer);
        var peerProjection = new PartitionProjection(peer, new Permit(partition, 2, id("peer")),
            zero.checkpoint(), zero.bytes(), mirror, io, 2);
        assertNull(peerProjection.status().failure());
        assertEquals(81, peerProjection.status().applied().nextPosition());
        assertEquals(independent.reference().result(), peerProjection.status().applied());
        var peerKey = RedisPartitionMirror.key(partition);
        assertEquals(bytes("75"), redis.client.hget(peerKey, RedisPartitionMirror.field(input(80, "75", null).changes().get(0))));
        trace.add("restart p0 seq=4 next=25 p1 seq=1 next=81 value=75");

        var previous = redis.client.hgetAll(key);
        var denied = assertThrows(IllegalStateException.class, () -> mirror.reconcile(permit(1), recovered.restored(), () -> {}));
        assertEquals("STATE_MIRROR_FENCED", denied.getMessage());
        assertThrows(IllegalStateException.class, () -> mirror.append(permit(1), committed.get(1)));
        missingBatch(kafka);
        assertEquals(previous, redis.client.hgetAll(key));
        redis.client.hset(key, "unexpected", "stale");
        recovered.refresh();
        assertEquals(previous, redis.client.hgetAll(key));
        trace.add("stale owner rejected, gap preserved mirror, extra field repaired");
      }

      try (var finalRead = kafka.open(binding, START, VERSION, permit(3));
           var delivery = new HttpDelivery(finalRead, permit(3), (p, t) -> {}, routes)) {
        assertEquals(committed.size(), finalRead.head().commitSeq());
        int points = 0;
        int deliveries = 0;
        for (int i = 0; i < committed.size(); i++) {
          var actual = finalRead.committed(i + 1);
          assertEquals(committed.get(i), actual);
          for (var step : actual.steps()) {
            points += step.points().size();
            deliveries += step.deliveries().size();
          }
        }
        assertEquals(2, points);
        assertEquals(4, deliveries);
        checkTargets(delivery, a, b);
        trace.add("epoch=3 batches=" + committed.size() + " points=" + points + " deliveries=" + deliveries
            + " final=" + finalRead.head());
      }
      Files.write(Path.of("target", "projection-evidence.txt"), trace);
    } finally {
      io.shutdownNow();
    }
  }

  private void missingBatch(SchedulerKafka kafka) throws Exception {
    var broken = kafka.newLog();
    try (var log = kafka.newFaultLog(broken)) {
      log.fenceAndReplay(entry -> fail());
      log.append(new Entry(Entry.FORMAT, permit(1), START, null), () -> {});
      for (int i : List.of(0, 2)) {
        var batch = committed.get(i);
        log.append(new Entry(Entry.FORMAT, permit(1), batch.reference().result(), batch), () -> {});
      }
    }
    var gap = assertThrows(Paused.class, () -> kafka.open(broken, START, VERSION, permit(2)));
    assertEquals(2, gap.detail().fromSeq());
    assertEquals(2, gap.detail().toSeq());
    assertEquals("PARTITION_REPLAY_GAP", gap.detail().reason());
    trace.add("fault=" + broken + " " + gap.detail());
  }

  private void append(PartitionProjection projection, PartitionBatch batch) {
    assertTrue(projection.canAdvance(batch.predecessor()));
    assertEquals(Outcome.COMMITTED, projection.journal().submit(batch).outcome());
    committed.add(batch);
    projection.committed(() -> {});
    await().atMost(15, SECONDS).until(() -> !projection.status().scheduled());
  }

  private static void assertCells(ProjectionRedis redis, String key, String a, String b) {
    var values = redis.client.hgetAll(key);
    assertEquals(3, values.size());
    assertEquals(bytes(a), values.get(RedisPartitionMirror.field(input(20, a, null).changes().get(0))));
    assertEquals(bytes(b), values.get(RedisPartitionMirror.field(input(21, b, null).changes().get(0))));
  }

  private void checkTargets(HttpDelivery delivery, ReceiptPeer... peers) throws Exception {
    for (var peer : peers) {
      var target = peer.target.targetId();
      var result = delivery.poll(target).toCompletableFuture().get(15, SECONDS);
      assertEquals(HttpDelivery.Operation.IDLE, result.operation());
      assertEquals(List.of("25", "30"), peer.requests.stream().map(ReceiptPeer.Request::payload).toList());
      assertEquals(2, peer.effects.size());
      for (var effect : peer.effects.values()) {
        var progress = delivery.status(id(effect.proof().effectId())).progress();
        assertEquals(State.ACKNOWLEDGED, progress.state());
        assertEquals(effect.proof().receiptId(), progress.receiptId().value());
      }
      trace.add("target=" + target.value() + " requests=" + peer.requests.size()
          + " effects=" + peer.effects.size() + " backlog=" + delivery.backlog(target));
    }
  }
}
