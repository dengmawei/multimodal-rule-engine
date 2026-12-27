package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.*;
import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.RuntimeCommit.Outcome;
import io.gewu.platform.worker.commit.KafkaBatchLog.Binding;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;

/** 真实单节点 Kafka。子进程在 B 确认已送达 broker 但事务尚未提交时退出。 */
public class DeliveryJournalIT {
  private static Map<String, Object> settings(int port) {
    return Map.of("bootstrap.servers", "127.0.0.1:" + port);
  }

  public static void main(String[] args) throws Exception {
    var binding = new Binding(args[1], Uuid.fromString(args[2]), new TopicPartition(args[3], 0));
    var sample = new DeliverySamples(Path.of(args[4])) {
      boolean interrupt;
      int checks;
      @Override public void requireWriter(long epoch) {
        if (interrupt && ++checks == 2) Runtime.getRuntime().halt(74);
      }
    };

    try (var journal = open(settings(Integer.parseInt(args[0])), binding, sample.start, 2, sample)) {
      assertEquals(sample.original, journal.unresolved());
      assertEquals(RESTORE_COMMITTED, journal.scan(sample.original));
      assertEquals(List.of(sample.original), sample.queries);
      journal.reserve(sample.a.effectId(), sample.payload);
      journal.reconcile(sample.a);
      assertEquals(sample.b, journal.reserve(sample.b.effectId(), sample.payload));
      sample.interrupt = true;
      journal.reconcile(sample.queried);
    }
  }

  @Test void crashBeforeConfirmationCommitRecoversOnlyOriginalAttempt() throws Exception {
    var trace = new ArrayList<String>();
    var sample = new DeliverySamples(DeliverySamples.VECTORS);
    try (var broker = new JournalBroker()) {
      broker.start();
      var settings = settings(broker.port);
      var topic = "gewu-delivery-" + UUID.randomUUID();
      Binding binding;
      try (var admin = Admin.create(settings)) {
        var created = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
            .configs(Map.of("cleanup.policy", "delete", "retention.ms", "-1", "retention.bytes", "-1"))));
        created.all().get(30, SECONDS);
        binding = new Binding(broker.clusterId, created.topicId(topic).get(15, SECONDS), new TopicPartition(topic, 0));
      }
      trace.add("Kafka 4.1.2 " + binding);
      sample.answer = Outcome.UNKNOWN;
      try (var first = open(settings, binding, sample.start, 1, sample)) {
        assertEquals(QUERY_ORIGINAL, first.scan(sample.original));
        assertEquals(sample.start, first.releaseThrough());
        trace.add("before crash: unresolved=" + first.unresolved());
      }
      int code = broker.crashWriter(binding, DeliveryJournalIT.class, List.of(DeliverySamples.VECTORS.toString()));
      assertEquals(74, code);
      trace.add("exit=" + code + " after broker send before commit of B confirmation");

      sample.answer = Outcome.COMMITTED;
      try (var recovered = open(settings, binding, sample.start, 3, sample)) {
        var a = recovered.item(sample.a.effectId());
        var b = recovered.item(sample.b.effectId());
        assertEquals(List.of(new Attempt(sample.a, null)), a.attempts());
        assertEquals(List.of(new Attempt(sample.b, null)), b.attempts());
        assertEquals(sample.original, recovered.progress(a.responsibility().binding()).releaseThrough());
        var pending = recovered.progress(b.responsibility().binding());
        assertEquals(new Progress(sample.original, null, sample.start, new Position(sample.original, 1), 0, 1, 0),
            pending);
        assertEquals(sample.start, recovered.releaseThrough());
        assertThrows(IllegalStateException.class, () -> recovered.reserve(sample.b.effectId(), sample.payload));
        trace.add("replayed A=" + a.attempts() + " B=" + b.attempts());
        trace.add("B before inquiry=" + pending);
        recovered.reconcile(sample.queried);
        assertEquals(sample.original, recovered.releaseThrough());
        trace.add("B after inquiry=" + recovered.item(sample.b.effectId()).attempts());
      }

      try (var last = open(settings, binding, sample.start, 4, sample)) {
        assertEquals(sample.original, last.releaseThrough());
        assertEquals(List.of(new Attempt(sample.queried, null)), last.item(sample.b.effectId()).attempts());
        trace.add("second takeover released=" + last.releaseThrough());
      }

      var raw = read(settings, binding.log(), "read_uncommitted", trace);
      var committed = read(settings, binding.log(), "read_committed", trace);
      assertEquals(11, raw.size());
      assertEquals(Kind.CONFIRM, raw.get(7).kind());
      assertEquals(sample.codec.write(sample.queried), raw.get(7).message());
      raw.remove(7);
      assertEquals(raw, committed);
      assertEquals(2, committed.stream().filter(event -> event.kind() == Kind.RESERVE).count());
      Files.write(Path.of("target/delivery-replay.txt"), trace);
    }
  }

  private List<Event> read(Map<String, Object> settings, TopicPartition log, String isolation, List<String> trace) {
    var config = new HashMap<>(settings);
    config.put("isolation.level", isolation);
    config.put("enable.auto.commit", false);
    var events = new ArrayList<Event>();
    try (var consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      consumer.assign(List.of(log));
      consumer.seek(log, 0);
      long end = consumer.endOffsets(List.of(log)).get(log);
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      while (consumer.position(log) < end) {
        assertTrue(System.nanoTime() < deadline);
        for (var record : consumer.poll(Duration.ofMillis(200))) {
          var event = KafkaBatchLog.canonical(record.value(), Event.class);
          events.add(event);
          trace.add(isolation + " offset=" + record.offset() + " epoch=" + event.epoch()
              + " seq=" + event.sequence() + " " + event.kind());
        }
      }
    }
    return events;
  }
}
