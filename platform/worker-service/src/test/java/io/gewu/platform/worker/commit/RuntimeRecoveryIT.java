package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 独占 Kafka 计算与交付分区、Redis 进程和基点目录。授权与状态原文读取由受控宿主提供。 */
class RuntimeRecoveryIT {
  private final List<String> trace = new ArrayList<>();

  @Test void deleteReplicaReplayAndFence(@TempDir Path archive) throws Exception {
    var source = new RecoverySamples() {
      @Override public byte[] state(Boundary committed) {
        try {
          return Files.readAllBytes(archive.resolve("state-" + committed.commitSeq()));
        } catch (IOException failure) {
          throw new UncheckedIOException(failure);
        }
      }
    };
    Files.write(archive.resolve("state-43"), source.inputState);
    Files.write(archive.resolve("state-44"), source.timerState);
    try (var kafka = new SchedulerKafka(); var redis = new ProjectionRedis()) {
      kafka.start();
      redis.start();
      var compute = kafka.newLog();
      var delivery = kafka.newLog();
      var broken = kafka.newLog();
      trace.add("compute=" + compute + " delivery=" + delivery + " gap=" + broken);
      trace.add("redis=" + redis.port + " " + redis.client.info("server").lines()
          .filter(line -> line.startsWith("redis_version:")).findFirst().orElseThrow());

      var projection = new RedisRuntimeProjection(redis.client);
      var key = RedisRuntimeProjection.key(source.head.partition());
      RuntimeCheckpoint.Proof proof;
      RuntimeCheckpoint before;
      publish(kafka, compute, source, List.of(source.frame, source.input, source.timer));
      publish(kafka, broken, source, List.of(source.frame, source.timer));
      readSource(kafka, compute, source);
      try (var ledger = DeliveryJournal.open(kafka.settings(), delivery, source.start, 1, source)) {
        var base = source.base(ledger);
        proof = base.retain(archive);
        trace.add("base=" + proof + " " + base.delivery());
        assertEquals(source.start, ledger.releaseThrough());
        assertEquals(Decision.RESTORE_COMMITTED, ledger.scan(source.codec.reference(source.input)));
        assertEquals(Decision.RESTORE_COMMITTED, ledger.scan(source.head));

        // 先在当前会话按完整头发布副本，持久基点仍固定在 42。
        before = RuntimeCheckpoint.capture(new Authority(source.head, 9, source.live.permitId(),
            source.live.nextPositions(), source.frame.stateFormat(), null), source.timer, source.timerState, ledger);
        var first = RuntimeRecovery.restore(kafka.settings(), compute, before.proof(), before, ledger, source);
        projection.publish(first);
        assertEquals(before, projection.read(before.proof()));
        assertEquals(1, redis.client.del(key));
        assertThrows(IllegalStateException.class, () -> projection.read(before.proof()));
        trace.add("DEL=1 missing verified, old=" + before.proof());
      }

      var base = RuntimeCheckpoint.load(archive, proof);
      readSource(kafka, compute, source);
      source.live = source.authority(10, source.head);
      try (var ledger = DeliveryJournal.open(kafka.settings(), delivery, source.start, 2, source, base.delivery())) {
        var gap = assertThrows(IllegalStateException.class,
            () -> RuntimeRecovery.restore(kafka.settings(), broken, proof, base, ledger, source));
        assertEquals("PARTITION_REPLAY_GAP", gap.getMessage());
        assertFalse(redis.client.exists(key));
        trace.add("42->44 rejected=" + gap.getMessage() + " replicaAbsent=true");

        var restored = RuntimeRecovery.restore(kafka.settings(), compute, proof, base, ledger, source);
        assertEquals(Decision.RESTORE_COMMITTED, restored.original().orElseThrow().decide(source.head));
        var result = restored.checkpoint();
        assertEquals(before.at(), result.at());
        assertEquals(before.positions(), result.positions());
        assertEquals(before.pendingActions(), result.pendingActions());
        assertArrayEquals(before.stateBytes(), result.stateBytes());
        result.requireManaged(List.of(source.managed(result.pendingActions())));
        assertEquals(source.head, result.delivery().scanned());
        assertEquals(source.start, result.delivery().releaseThrough());
        projection.publish(restored);
        assertEquals(result, projection.read(result.proof()));
        trace.add("epoch=10 restored=" + result.proof() + " positions=" + result.positions()
            + " state=" + PackageDigest.ofBytes(result.stateBytes()) + " actions=" + result.pendingActions());

        // 模拟失联旧写者仍获过时授权答复。即使再次丢失副本，独立标记也必须拒写。
        assertEquals(1, redis.client.del(key));
        source.live = source.authority(9, source.head);
        var expired = RuntimeRecovery.restore(kafka.settings(), compute, proof, base, ledger, source);
        var fenced = assertThrows(IllegalStateException.class, () -> projection.publish(expired));
        assertEquals("RUNTIME_MIRROR_FENCED", fenced.getMessage());
        assertFalse(redis.client.exists(key));
        source.live = source.authority(10, source.head);
        projection.publish(restored);
        assertEquals(result, projection.read(result.proof()));
        trace.add("second DEL=1 epoch=9 rejected=" + fenced.getMessage() + " epoch=10 repaired=true");

        var a = ledger.item(source.a.effectId());
        var b = ledger.item(source.b.effectId());
        assertEquals(1, a.attempts().size());
        assertEquals(1, b.attempts().size());
        assertEquals(source.a, a.attempts().get(0).delivery());
        assertEquals(source.b, b.attempts().get(0).delivery());
        assertEquals("QUERY_ORIGINAL_ATTEMPT", assertThrows(IllegalStateException.class,
            () -> ledger.reserve(source.b.effectId(), source.payload)).getMessage());
        ledger.reconcile(source.queried);
        assertEquals(source.head, ledger.releaseThrough());
        assertThrows(IllegalStateException.class, () -> projection.publish(restored));
        trace.add("A confirmed=1 B unknown=" + source.b.attemptId() + " reserve rejected, queried release=44");
        var settled = RuntimeRecovery.restore(kafka.settings(), compute, proof, base, ledger, source);
        projection.publish(settled);
        var latest = settled.checkpoint().retain(archive);
        assertEquals(base, RuntimeCheckpoint.load(archive, proof));
        assertEquals(RuntimeCheckpoint.load(archive, latest), projection.read(latest));
        trace.add("retained=" + proof.digest() + " latest=" + latest.digest());
      }
      Files.write(Path.of("target", "runtime-recovery.txt"), trace);
    }
  }

  /** 丢弃样本内存原帧。交付重开按独立计算日志的 read_committed 前缀重新查原文。 */
  private void readSource(SchedulerKafka kafka, KafkaBatchLog.Binding binding, RecoverySamples source) {
    source.frames.clear();
    try (var log = new KafkaBatchLog(kafka.settings(), binding)) {
      log.readCommitted(bytes -> {
        var frame = source.codec.read(new String(bytes, UTF_8), RuntimeCommit.class);
        source.frames.put(source.codec.reference(frame), frame);
      });
    }
    assertEquals(3, source.frames.size());
    assertEquals(source.frame, source.committed(source.original));
    assertEquals(source.timer, source.committed(source.head));
    trace.add("read_committed=3 original42=" + source.original.frameDigest());
  }

  private void publish(SchedulerKafka kafka, KafkaBatchLog.Binding binding, RecoverySamples source,
                       List<RuntimeCommit> frames) throws Exception {
    var settings = new HashMap<>(kafka.settings());
    settings.put("transactional.id", "sample-" + binding.topicId());
    var log = binding.log();
    try (var producer = new KafkaProducer<>(settings, new ByteArraySerializer(), new ByteArraySerializer())) {
      producer.initTransactions();
      producer.beginTransaction();
      producer.send(new ProducerRecord<>(log.topic(), log.partition(), null, "aborted".getBytes(UTF_8))).get();
      producer.abortTransaction();

      producer.beginTransaction();
      for (var frame : frames) {
        var bytes = source.codec.write(frame).getBytes(UTF_8);
        var record = producer.send(new ProducerRecord<>(log.topic(), log.partition(), null, bytes)).get();
        trace.add("topic=" + binding.topicId() + " offset=" + record.offset() + " seq=" + frame.commitSeq()
            + " digest=" + PackageDigest.ofBytes(bytes));
      }
      producer.commitTransaction();
    }
  }
}
