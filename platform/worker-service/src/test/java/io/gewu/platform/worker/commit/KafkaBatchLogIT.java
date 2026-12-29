package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.KafkaBatchLog.Binding;
import io.gewu.platform.worker.commit.PartitionJournal.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.errors.*;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;

/** 真实本机单节点事务测试。仅控制授权、计算材料及提交成功后丢应答为测试注入。 */
public class KafkaBatchLogIT {
  private final List<String> trace = new ArrayList<>();
  private static final PartitionBatch FIRST = batch(1, START, "state", input(20, "10", null));
  private static final PartitionBatch INTERRUPTED =
      batch(1, FIRST.reference().result(), "halt", input(21, "40", "25"));
  private static final PartitionBatch SECOND =
      batch(2, FIRST.reference().result(), "timeout", input(21, "40", "25"));
  private static final PartitionBatch OLD =
      batch(3, SECOND.reference().result(), "old", input(22, "20", "30"), input(23, "30", "35"));
  private static final PartitionBatch THIRD =
      batch(4, SECOND.reference().result(), "winner", input(22, "20", "30"), input(23, "30", "35"));

  private static Map<String, Object> settings(int port) {
    return Map.of("bootstrap.servers", "127.0.0.1:" + port);
  }

  /** 子进程只在第二批已被 Kafka 收件、尚未调用 commitTransaction 的回调退出。 */
  public static void main(String[] args) {
    var binding = new Binding(args[1], Uuid.fromString(args[2]), new TopicPartition(args[3], 0));
    var interrupt = new JournalSamples.Access() {
      int checks;
      @Override public void requireAccepted(PartitionBatch batch) {
        if (batch.equals(INTERRUPTED) && ++checks == 2) Runtime.getRuntime().halt(73);
      }
    };
    try (var first = KafkaBatchLog.open(settings(Integer.parseInt(args[0])), binding,
        START, VERSION, permit(1), interrupt)) {
      first.submit(FIRST);
      first.submit(INTERRUPTED);
    }
  }

  @Test void recoverOriginalAndFenceInFlightWriter() throws Exception {
    recover(KafkaBatchLog.BatchEncoding.STANDARD, "journal-evidence.txt");
  }

  @Test void reusedFramesSurviveFencingAndStandardRecovery() throws Exception {
    recover(KafkaBatchLog.BatchEncoding.REUSE_CANONICAL, "journal-reuse-evidence.txt");
  }

  private void recover(KafkaBatchLog.BatchEncoding mode, String evidence) throws Exception {
    try (var broker = new JournalBroker()) {
      broker.start();
      var settings = settings(broker.port);
      var topic = "gewu-worker-journal-" + UUID.randomUUID();
      Binding binding;
      try (var admin = Admin.create(settings)) {
        assertEquals(broker.clusterId, admin.describeCluster().clusterId().get(15, SECONDS));
        var created = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
            .configs(Map.of("cleanup.policy", "delete", "retention.ms", "-1", "retention.bytes", "-1"))));
        created.all().get(30, SECONDS);
        binding = new Binding(broker.clusterId, created.topicId(topic).get(15, SECONDS),
            new TopicPartition(topic, 0));
      }
      trace.add("Kafka 4.1.2 broker=" + broker.port + " controller=" + broker.controller + " " + binding);
      var missing = new Binding(binding.clusterId(), binding.topicId(), new TopicPartition(topic, 1));
      assertEquals("JOURNAL_REPLACED", assertThrows(IllegalStateException.class,
          () -> KafkaBatchLog.open(settings, missing, START, VERSION, permit(1), new JournalSamples.Access()))
          .getMessage());
      var replaced = new Binding(binding.clusterId(), Uuid.randomUuid(), binding.log());
      var rejected = assertThrows(IllegalStateException.class,
          () -> KafkaBatchLog.open(settings, replaced, START, VERSION, permit(1), new JournalSamples.Access()));
      assertEquals("JOURNAL_REPLACED", rejected.getMessage());
      trace.add("wrong topic id rejected=" + rejected.getMessage());

      int code = broker.crashWriter(binding);
      assertEquals(73, code);
      trace.add("after-send before-commit process exit=" + code);
      lostAcknowledgement(settings, binding);
      takeoverDuringCommit(settings, binding, mode);

      try (var last = KafkaBatchLog.open(settings, binding, START, VERSION, permit(5), new JournalSamples.Access())) {
        assertEquals(THIRD.reference().result(), last.head());
        assertEquals(Outcome.COMMITTED, last.lookup(SECOND.reference()).outcome());
        assertEquals(THIRD, last.committed(3));
      }

      assertEquals(List.of(FIRST, INTERRUPTED, SECOND, OLD, THIRD),
          read(settings, binding.log(), "read_uncommitted"));
      assertEquals(List.of(FIRST, SECOND, THIRD), read(settings, binding.log(), "read_committed"));
      Files.write(Path.of("target", evidence), trace);
    }
  }

  private void lostAcknowledgement(Map<String, Object> settings, Binding binding) {
    var delegate = new KafkaBatchLog(settings, binding);
    var timeout = new Log() {
      @Override public void fenceAndReplay(Consumer<Entry> reader) { delegate.fenceAndReplay(reader); }
      @Override public void append(Entry entry, Runnable check) {
        delegate.append(entry, check);
        if (entry.batch() != null) throw new TimeoutException("INJECTED_AFTER_COMMIT");
      }
      @Override public void close() { delegate.close(); }
    };

    try (var second = new PartitionJournal(START, VERSION, permit(2), new JournalSamples.Access(), timeout)) {
      assertEquals(FIRST, second.committed(1));
      assertEquals(FIRST.reference().result(), second.head());
      var excluded = second.lookup(INTERRUPTED.reference());
      assertEquals(Outcome.NOT_COMMITTED, excluded.outcome());
      trace.add("epoch=2 lookup=" + excluded);
      assertEquals(INTERRUPTED.steps(), SECOND.steps());

      var lost = assertThrows(Uncertain.class, () -> second.submit(SECOND));
      assertInstanceOf(TimeoutException.class, lost.getCause());
      assertEquals(SECOND.reference(), lost.attempt());
      var pending = second.lookup(lost.attempt());
      assertEquals(Outcome.UNKNOWN, pending.outcome());
      assertThrows(IllegalStateException.class, () -> second.submit(SECOND));
      assertThrows(IllegalStateException.class, second::head);
      trace.add("after-commit injected timeout epoch=2 stopped lookup=" + pending);
    }
  }

  private void takeoverDuringCommit(Map<String, Object> settings, Binding binding, KafkaBatchLog.BatchEncoding mode) {
    var winner = new AtomicReference<PartitionJournal>();
    var access = new JournalSamples.Access() {
      int checks;
      @Override public void requireAccepted(PartitionBatch batch) {
        // 旧生产者已收到 send 确认。让新持有者先完成接管，再放行旧生产者实际调用提交。
        if (++checks == 2) {
          winner.set(KafkaBatchLog.open(settings, binding, START, VERSION, permit(4), new JournalSamples.Access(),
              KafkaBatchLog.DeliveryEncoding.INDIVIDUAL, mode));
        }
      }
    };
    try (var third = KafkaBatchLog.open(settings, binding, START, VERSION, permit(3), access,
        KafkaBatchLog.DeliveryEncoding.INDIVIDUAL, mode)) {
      var confirmed = third.lookup(SECOND.reference());
      assertEquals(Outcome.COMMITTED, confirmed.outcome());
      trace.add("epoch=3 lookup=" + confirmed);
      assertEquals(SECOND, third.committed(2));

      var fenced = assertThrows(Uncertain.class, () -> third.submit(OLD));
      assertTrue(fenced.getCause() instanceof ProducerFencedException
          || fenced.getCause() instanceof InvalidProducerEpochException, () -> fenced.getCause().toString());
      trace.add("epoch=3 commit rejected by broker " + fenced.getCause().getClass().getSimpleName());
      assertThrows(IllegalStateException.class, () -> third.submit(OLD));

      var fourth = Objects.requireNonNull(winner.get());
      assertThrows(IllegalStateException.class, () -> fourth.submit(OLD));
      var excluded = fourth.lookup(OLD.reference());
      assertEquals(Outcome.NOT_COMMITTED, excluded.outcome());
      trace.add("epoch=4 lookup=" + excluded);
      assertEquals(Outcome.COMMITTED, fourth.submit(THIRD).outcome());
      assertEquals(Outcome.COMMITTED, fourth.submit(THIRD).outcome());
      assertEquals(24, fourth.head().nextPosition());
    } finally {
      if (winner.get() != null) winner.get().close();
    }
  }

  private List<PartitionBatch> read(Map<String, Object> settings, TopicPartition log, String isolation) {
    var config = new HashMap<>(settings);
    config.put("isolation.level", isolation);
    config.put("enable.auto.commit", false);
    var result = new ArrayList<PartitionBatch>();
    try (var consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      consumer.assign(List.of(log));
      consumer.seek(log, 0);
      long end = consumer.endOffsets(List.of(log)).get(log);
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      while (consumer.position(log) < end) {
        assertTrue(System.nanoTime() < deadline);
        for (var record : consumer.poll(Duration.ofMillis(200))) {
          var entry = WorkerPreparationCodec.read(record.value(), Entry.class);
          var batch = entry.batch();
          String prefix = isolation + " offset=" + record.offset() + " epoch=" + entry.writer().ownerEpoch()
              + " seq=" + entry.head().commitSeq() + " next=" + entry.head().nextPosition();
          if (batch == null) {
            trace.add(prefix + " grant");
          } else {
            trace.add(prefix + " attempt=" + batch.attemptId().value() + " inputs=" + batch.steps().size()
                + " changes=" + batch.steps().stream().mapToInt(s -> s.changes().size()).sum()
                + " points=" + batch.steps().stream().mapToInt(s -> s.points().size()).sum()
                + " downstream=" + batch.steps().stream().mapToInt(s -> s.downstream().size()).sum()
                + " deliveries=" + batch.steps().stream().mapToInt(s -> s.deliveries().size()).sum()
                + " digest=" + entry.head().frameDigest().value());
            result.add(batch);
          }
        }
      }
      trace.add(isolation + " end=" + end);
    }
    return result;
  }
}
