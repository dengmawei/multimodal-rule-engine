package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.HttpDelivery.Operation.*;
import static io.gewu.platform.worker.commit.JournalSamples.*;
import static io.gewu.platform.worker.commit.ReceiptPeer.Fault.*;
import static io.gewu.platform.worker.delivery.HttpTarget.Capability.FENCED_LOOKUP;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.worker.commit.HttpDelivery.*;
import io.gewu.platform.worker.commit.PartitionBatch.Step;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** 显式运行独占 Kafka 与两个真实 HTTP 服务。控制许可、计算结果和故障时机由测试固定。 */
class HttpDeliveryIT {
  private static final Identity A = id("A"), B = id("B");
  private final long start = System.nanoTime();
  private final List<Object> curve = new ArrayList<>();
  private final List<Result> rounds = new ArrayList<>();

  private void sample(String point, HttpDelivery delivery, ReceiptPeer a, ReceiptPeer b) {
    curve.add(Map.of("step", point, "elapsedMs", (System.nanoTime() - start) / 1_000_000,
        "A", delivery.backlog(A), "B", delivery.backlog(B),
        "effectsA", a.effects.size(), "effectsB", b.effects.size()));
  }

  private Result poll(HttpDelivery delivery, Identity id, Operation operation, State state) throws Exception {
    var result = delivery.poll(id).toCompletableFuture().get(15, SECONDS);
    assertEquals(operation, result.operation());
    assertEquals(state, result.status().progress().state());
    rounds.add(result);
    return result;
  }

  private void prove(ReceiptPeer peer, HttpDelivery delivery, List<String> expected, int writes) {
    var effects = List.copyOf(peer.effects.values());
    assertEquals(expected, effects.stream().map(ReceiptPeer.Effect::payload).toList());
    assertEquals(writes, peer.requests.stream().filter(r -> r.method().equals("PUT")).count());
    for (var effect : effects) {
      var proof = effect.proof();
      var progress = delivery.status(id(proof.effectId())).progress();
      assertEquals(State.ACKNOWLEDGED, progress.state());
      assertEquals(proof.receiptId(), progress.receiptId().value());
      assertEquals(proof.payloadDigest(), progress.delivery().payloadDigest().value());
      assertEquals(peer.target, progress.delivery().target());
      assertTrue(rounds.stream().anyMatch(r -> r.operation() == PUT
          && r.attempt().attemptId().value().equals(effect.attemptId())
          && r.attempt().effectId().value().equals(proof.effectId())));
    }
    var totals = delivery.backlog(peer.target.targetId());
    assertEquals(new Backlog(0, 0, 0, 0, writes, expected.size()), totals);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(KafkaBatchLog.DeliveryEncoding.class)
  void committedBatchReservationSurvivesOwnerChangeWithoutSecondPost(KafkaBatchLog.DeliveryEncoding encoding)
      throws Exception {
    try (var kafka = new SchedulerKafka(); var peer = new ReceiptPeer("A")) {
      kafka.start();
      var log = kafka.newLog();
      var routes = List.of(new Route(peer.batchClient(), 3, 1024));
      List<Result> initial;
      try (var journal = KafkaBatchLog.open(kafka.settings(), log, START, VERSION, permit(1),
               new JournalSamples.Access(), encoding);
           var delivery = new HttpDelivery(journal, permit(1), (p, t) -> {}, routes)) {
        journal.submit(batch(1, START, "mixed", HttpDeliveryTest.step(20, "G1"),
            HttpDeliveryTest.step(21, "G2"), HttpDeliveryTest.step(22, "G3")));
        peer.fault = ABSENT;
        initial = delivery.pollBatch(A, 3).toCompletableFuture().get(15, SECONDS);
        assertEquals(new Backlog(1, 2, 1, 0, 3, 2), delivery.backlog(A));
      }

      peer.fault = NONE;
      try (var journal = kafka.open(log, START, VERSION, permit(2));
           var delivery = new HttpDelivery(journal, permit(2), (p, t) -> {}, routes)) {
        for (var result : initial) assertEquals(result.status(), delivery.status(result.attempt().effectId()));
        assertEquals(initial.get(0).attempt(), poll(delivery, A, GET, State.ACKNOWLEDGED).attempt());
        assertEquals(new Backlog(0, 0, 0, 0, 3, 3), delivery.backlog(A));
        assertEquals(1, peer.posts.get());
      }
    }
  }

  @Test void combinedSettlementAndReservationReplayInOrder() throws Exception {
    try (var kafka = new SchedulerKafka(); var peer = new ReceiptPeer("A")) {
      kafka.start();
      var log = kafka.newLog();
      var routes = List.of(new Route(peer.batchClient(), 4, 1024));
      List<Round> rounds;
      try (var journal = KafkaBatchLog.open(kafka.settings(), log, START, VERSION, permit(1),
               new JournalSamples.Access(), KafkaBatchLog.DeliveryEncoding.BLOCK);
           var delivery = new HttpDelivery(journal, permit(1), (p, t) -> {}, routes)) {
        journal.submit(batch(1, START, "chain", HttpDeliveryTest.step(20, "G1"),
            HttpDeliveryTest.step(21, "G2"), HttpDeliveryTest.step(22, "G1"), HttpDeliveryTest.step(23, "G2")));
        rounds = delivery.pollRounds(A, 2, 2).toCompletableFuture().get(15, SECONDS);
        assertEquals(2, rounds.size());
      }

      try (var journal = kafka.open(log, START, VERSION, permit(2));
           var delivery = new HttpDelivery(journal, permit(2), (p, t) -> {}, routes)) {
        assertEquals(new Backlog(0, 0, 0, 0, 4, 4), delivery.backlog(A));
        for (var round : rounds) for (var result : round.results())
          assertEquals(result.status(), delivery.status(result.attempt().effectId()));
        assertEquals(IDLE, delivery.poll(A).toCompletableFuture().get(15, SECONDS).operation());
        assertEquals(2, peer.posts.get());
      }
    }
  }

  @Test void timeoutIsolationReplayAndProvenRetry() throws Exception {
    try (var kafka = new SchedulerKafka(); var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B")) {
      kafka.start();
      var log = kafka.newLog();
      var routes = List.of(a.route(3), new Route(b.client(FENCED_LOOKUP, 2, 4000), 2, 1024));
      var first = batch(1, START, "initial", input(20, "10", "25"), input(21, "40", "30"));
      var only = input(22, "45", "35");
      var aOnly = new Step(22, only.kind(), only.trigger(), only.source(), only.changes(), only.points(),
          only.downstream(), List.of(only.deliveries().get(0)));
      Result original;
      try (var journal = kafka.open(log, START, VERSION, permit(1));
           var delivery = new HttpDelivery(journal, permit(1), (p, t) -> {}, routes)) {
        journal.submit(first);
        sample("committed", delivery, a, b);
        b.fault = SLOW;
        var slow = delivery.poll(B).toCompletableFuture();
        assertTrue(b.stored.await(10, SECONDS));
        assertEquals(BUSY, delivery.poll(B).toCompletableFuture().get().operation());
        poll(delivery, A, PUT, State.ACKNOWLEDGED);
        assertFalse(slow.isDone(), "A must complete during B's pending request");
        sample("A-confirmed-B-still-waiting", delivery, a, b);

        var blocked = batch(1, journal.head(), "no-room", aOnly, input(23, "50", "40"));
        assertEquals(B, assertThrows(Full.class, () -> journal.submit(blocked)).target());
        assertEquals(first.reference().result(), journal.head());
        assertEquals(1, delivery.backlog(A).outstanding());
        // 只提交独立的 A 前缀，双目标输入留在位置 23 等待恢复。
        journal.submit(batch(1, journal.head(), "only-A", aOnly));
        original = slow.get(10, SECONDS);
        rounds.add(original);
        assertEquals(PUT, original.operation());
        assertEquals(State.UNKNOWN, original.status().progress().state());
        assertEquals(1, original.attempt().attemptNo());
        b.release.countDown();
        sample("B-timeout", delivery, a, b);

        b.fault = UNAVAILABLE;
        assertEquals(original.attempt(), poll(delivery, B, GET, State.UNKNOWN).attempt());
        poll(delivery, A, PUT, State.ACKNOWLEDGED);
        poll(delivery, A, PUT, State.ACKNOWLEDGED);
        assertEquals(2, b.requests.size());
        assertEquals(1, b.effects.size());
        sample("A-drained-B-503", delivery, a, b);
      }

      try (var journal = kafka.open(log, START, VERSION, permit(2));
           var delivery = new HttpDelivery(journal, permit(2), (p, t) -> {}, routes)) {
        assertEquals(2, journal.head().commitSeq());
        assertEquals(original.status(), delivery.status(original.attempt().effectId()));
        b.fault = ABSENT;
        assertEquals(original.attempt(), poll(delivery, B, GET, State.UNKNOWN).attempt());
        sample("reopened-B-404", delivery, a, b);
        b.fault = NONE;
        assertEquals(original.attempt(), poll(delivery, B, GET, State.ACKNOWLEDGED).attempt());
        sample("B-proof", delivery, a, b);
        journal.submit(batch(2, journal.head(), "resumed", input(23, "50", "40")));
        poll(delivery, A, PUT, State.ACKNOWLEDGED);

        b.fault = DROP_BEFORE;
        var missing = poll(delivery, B, PUT, State.UNKNOWN);
        b.fault = NONE;
        var negative = poll(delivery, B, GET, State.PENDING);
        assertEquals(missing.attempt(), negative.attempt());
        sample("B-fenced-negative", delivery, a, b);
        var retry = poll(delivery, B, PUT, State.ACKNOWLEDGED);
        assertEquals(missing.attempt().effectId(), retry.attempt().effectId());
        assertEquals(missing.attempt().payloadDigest(), retry.attempt().payloadDigest());
        assertEquals(2, retry.attempt().attemptNo());
        poll(delivery, B, PUT, State.ACKNOWLEDGED);
        sample("drained", delivery, a, b);
      }

      try (var journal = kafka.open(log, START, VERSION, permit(3));
           var delivery = new HttpDelivery(journal, permit(3), (p, t) -> {}, routes)) {
        assertEquals(3, journal.head().commitSeq());
        assertEquals(24, journal.head().nextPosition());
        for (var target : List.of(A, B)) assertEquals(IDLE, delivery.poll(target).toCompletableFuture().get().operation());
        prove(a, delivery, List.of("25", "30", "35", "40"), 4);
        prove(b, delivery, List.of("25", "30", "40"), 4);
        assertEquals(List.of("PUT", "GET", "GET", "GET", "PUT", "GET", "PUT", "PUT"),
            b.requests.stream().map(ReceiptPeer.Request::method).toList());
        for (var request : b.requests.subList(0, 4)) {
          assertEquals(original.attempt().attemptId().value(), request.attemptId());
        }
        sample("replayed", delivery, a, b);
        for (var peer : List.of(a, b)) {
          write("peer-" + peer.target.targetId().value(), Map.of("requests", peer.requests, "effects", peer.effects));
        }
        write("backlog", curve);
        write("rounds", Map.of("clusterId", log.clusterId(), "topic", log.log().topic(),
            "head", journal.head(), "rounds", rounds));
      }
    }
  }

  private void write(String name, Object value) throws Exception {
    var dir = Files.createDirectories(Path.of("target", "http-isolation"));
    var json = tools.jackson.databind.json.JsonMapper.builder().build();
    Files.writeString(dir.resolve(name + ".json"),
        json.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n");
  }
}
