package io.gewu.platform.control.persistence;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PartitionCoordinator;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 独占回环 Kafka。两次直接退出 JVM，不调用客户端 close，也不向父进程传递提交结果。 */
class KafkaPartitionJournalProbe {
  private static final Identity A = new Identity("worker-a");
  private static final Identity B = new Identity("worker-b");
  private static final Partition GROUP = new Partition(new Identity("plant-a"), new Identity("run-g1"),
      new Identity("V3"), new Identity("mean"), new Identity("G1"));
  private static final Boundary START = new Boundary(GROUP, 0, 20, PackageDigest.ofBytes("initial-20".getBytes(UTF_8)));
  private static final String CLUSTER = Objects.requireNonNull(System.getenv("COMMIT_CLUSTER_ID"));
  private static final Map<String, Object> SETTINGS = Map.of("bootstrap.servers",
      "127.0.0.1:" + Integer.parseInt(System.getenv("COMMIT_KAFKA_PORT")));

  private final PartitionUpdate[] updates = WorkerPreparationCodec.read(
      Files.readAllBytes(Path.of("../worker-service/target/point-updates.json")), PartitionUpdate[].class);
  private final List<String> samples = Files.readAllLines(
      Path.of("../build-verification/src/test/resources/group-temperature/v1/readings.jsonl"));
  private final Access access = new Access() {
    public boolean canRead(Identity worker, Partition partition) {
      return GROUP.equals(partition) && Set.of(A, B).contains(worker);
    }
    public boolean canWrite(Identity worker, Permit permit) {
      return canRead(worker, permit.partition());
    }
    public Input accepted(Boundary head) {
      int index = Math.toIntExact(head.commitSeq());
      var trigger = new Trigger(new Identity("topic-instance-7"), 0, 700 + index, new Identity("de"), GROUP.partitionId());
      return new Input(20 + index, 21 + index, trigger, PackageDigest.ofBytes(samples.get(index).getBytes(UTF_8)));
    }
  };

  KafkaPartitionJournalProbe() throws Exception {}

  private record Binding(TopicPartition log, Uuid id) {
    Journal journal() {
      return new KafkaPartitionJournal(SETTINGS, log, CLUSTER, id);
    }
  }

  private PartitionCoordinator open(Binding binding) {
    return new PartitionCoordinator(START, access, binding.journal());
  }

  private enum Cut { BEFORE, AFTER, LOST_REPLY }

  private PartitionCoordinator interrupting(Binding binding, Cut cut) {
    var journal = binding.journal();
    return new PartitionCoordinator(START, access, new Journal() {
      public void recover(Consumer<Entry> reader) { journal.recover(reader); }
      public void close() { journal.close(); }
      public void append(Entry entry, Runnable check) {
        journal.append(entry, () -> {
          check.run();
          if (cut == Cut.BEFORE) Runtime.getRuntime().halt(73);
        });
        if (cut == Cut.AFTER) Runtime.getRuntime().halt(74);
        throw new IllegalStateException("REPLY_LOST");
      }
    });
  }

  public static void main(String[] args) throws Exception {
    var test = new KafkaPartitionJournalProbe();
    var binding = new Binding(new TopicPartition(args[0], 0), Uuid.fromString(args[1]));
    if (args[2].equals("QUERY")) {
      try (var control = test.open(binding)) {
        HttpDeliveryCheck.queryWhileBlocked(control, Path.of(args[3]));
      }
      return;
    }
    var coordinator = test.interrupting(binding, Cut.valueOf(args[2]));
    var candidate = WorkerPreparationCodec.read(Files.readAllBytes(Path.of(args[3])), Candidate.class);
    coordinator.submit(coordinator.owner().worker(), candidate);
    fail("未触发中断");
  }

  private void crash(Path dir, Binding binding, Cut cut, Candidate candidate) throws Exception {
    var request = Files.writeString(dir.resolve("request.json"), WorkerPreparationCodec.write(candidate));
    child(dir, binding, cut.name(), request, cut == Cut.BEFORE ? 73 : 74);
  }

  private void child(Path dir, Binding binding, String operation, Path request, int expected) throws Exception {
    var cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var args = Files.writeString(dir.resolve("java.args"), "-cp \"" + cp.replace('\\', '/') + "\"");
    var log = dir.resolve(operation + ".log");
    var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "@" + args, getClass().getName(), binding.log.topic(), binding.id.toString(), operation, request.toString())
        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
    try {
      assertTrue(child.waitFor(70, SECONDS));
      assertEquals(expected, child.exitValue(), () -> {
        try { return Files.readString(log); } catch (Exception error) { return error.toString(); }
      });
    } finally {
      if (child.isAlive()) child.destroyForcibly().waitFor();
    }
  }

  @Test void crashTakeoverAndLostReply(@TempDir Path dir) throws Exception {
    var topic = "gewu-partition-" + UUID.randomUUID();
    Binding binding;
    try (var admin = Admin.create(SETTINGS)) {
      assertEquals(CLUSTER, admin.describeCluster().clusterId().get(15, SECONDS));
      var created = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
          .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
      created.all().get(30, SECONDS);
      binding = new Binding(new TopicPartition(topic, 0), created.topicId(topic).get(15, SECONDS));
    }

    var evidence = new LinkedHashMap<String, Object>();
    evidence.put("cluster", CLUSTER);
    evidence.put("topicId", binding.id.toString());
    PartitionSubmission old;
    Candidate late;
    Boundary inherited;
    try (var control = open(binding)) {
      var grant = control.assign(0, START, A);
      old = new PartitionSubmission(grant.permit(), START);
      for (int i = 0; i < 2; i++) {
        var candidate = old.begin(updates[i]);
        var reply = control.submit(A, candidate);
        var authority = new Authority(control.head(), grant.permit());
        assertEquals(Action.RESTORE_COMMITTED, old.resolve(reply, authority, null));
        old.resume(authority, control.head());
      }
      inherited = control.head();
      assertEquals(22, inherited.nextPosition());
      assertTrue(control.committed(1).frame().outbox().isEmpty());
      late = old.begin(updates[2]);
    }

    crash(dir, binding, Cut.BEFORE, late);
    PartitionSubmission replacement;
    Candidate third;
    Grant next;
    try (var stale = open(binding); var control = open(binding)) {
      assertEquals(inherited, control.head());
      var uncertain = control.lookup(A, late.frame());
      assertEquals(Action.PAUSE_AND_QUERY, old.resolve(uncertain, null, null));
      assertThrows(IllegalStateException.class, () -> old.begin(updates[3]));
      next = control.assign(1, inherited, B);
      assertEquals(2, next.permit().ownerEpoch());
      // 旧控制进程仍缓存原许可，即使 Worker 迟到请求被路由至此，也不能向 broker 落地。
      Throwable cause = assertThrows(RuntimeException.class, () -> stale.submit(A, late));
      while (cause.getCause() != null) cause = cause.getCause();
      assertTrue(cause instanceof org.apache.kafka.common.errors.ProducerFencedException
          || cause instanceof org.apache.kafka.common.errors.InvalidProducerEpochException, cause.toString());
      evidence.put("staleProducer", cause.getClass().getSimpleName());
      assertThrows(IllegalStateException.class, () -> stale.submit(A, late));
      var excluded = control.lookup(A, late.frame());
      assertEquals(Outcome.NOT_COMMITTED, excluded.outcome());
      evidence.put("beforeCommit", Map.of("exit", 73, "head", inherited, "original", late.frame().reference(),
          "beforeTransfer", uncertain.outcome(), "afterTransfer", excluded.outcome()));

      replacement = new PartitionSubmission(next.permit(), inherited);
      third = replacement.begin(updates[2]);
      assertEquals(late.frame().outbox(), third.frame().outbox());
      assertNotEquals(late.frame().reference(), third.frame().reference());
      var refused = new ArrayList<String>();
      for (var attempt : List.of(late, late, third, control.committed(2))) {
        var failure = assertThrows(IllegalStateException.class, () -> control.submit(A, attempt));
        assertEquals("PARTITION_FENCED", failure.getMessage());
        refused.add(failure.getMessage());
      }
      assertThrows(IllegalStateException.class, () -> control.assign(1, inherited, A));
      assertThrows(IllegalStateException.class, () -> old.resolve(excluded,
          new Authority(inherited, next.permit()), updates[2].input()));
      assertEquals(next, control.owner());
      assertEquals(inherited, control.head());
      evidence.put("takeover", Map.of("old", A, "oldEpoch", 1, "new", B, "newEpoch", next.permit().ownerEpoch(),
          "inherited", inherited, "rejections", refused));
    }

    crash(dir, binding, Cut.AFTER, third);
    Candidate fourth;
    try (var control = interrupting(binding, Cut.LOST_REPLY)) {
      var reply = control.lookup(B, third.frame());
      assertEquals(Action.RESTORE_COMMITTED, replacement.resolve(reply, null, null));
      assertEquals(third.frame().reference(), control.head());
      assertEquals(reply, control.submit(B, third));
      assertEquals(Outcome.NOT_COMMITTED, control.lookup(A, late.frame()).outcome());
      evidence.put("afterCommit", Map.of("exit", 74, "lookup", reply));
      replacement.resume(new Authority(control.head(), control.owner().permit()), control.head());
      fourth = replacement.begin(updates[3]);
      assertEquals("REPLY_LOST", assertThrows(IllegalStateException.class, () -> control.submit(B, fourth)).getMessage());
      var unknown = control.lookup(B, fourth.frame());
      assertEquals(Action.PAUSE_AND_QUERY, replacement.resolve(unknown, null, null));
      assertThrows(IllegalStateException.class, () -> replacement.begin(updates[3]));
      assertThrows(IllegalStateException.class, () -> control.submit(B, fourth));
      assertThrows(IllegalStateException.class, () -> control.assign(2, third.frame().reference(), A));
    }

    try (var control = open(binding)) {
      var reply = control.lookup(B, fourth.frame());
      assertEquals(Action.RESTORE_COMMITTED, replacement.resolve(reply, null, null));
      assertEquals(fourth.frame().reference(), control.head());
      assertEquals(24, control.head().nextPosition());
      assertEquals(next, control.owner());
      evidence.put("lostReply", Map.of("initial", Outcome.UNKNOWN, "recovered", reply));
      var frames = new ArrayList<Object>();
      for (int i = 0; i < 4; i++) {
        var candidate = control.committed(i + 1);
        assertEquals(updates[i], candidate.update());
        var frame = candidate.frame();
        frames.add(Map.of("seq", frame.commitSeq(), "next", frame.input().nextPosition(),
            "source", frame.input().trigger().offset(), "epoch", frame.writer().ownerEpoch(),
            "delta", new String(PartitionUpdate.decode(updates[i].delta()), UTF_8),
            "pending", frame.outbox().stream().map(d -> d.effectId().value()).toList()));
      }
      evidence.put("frames", frames);
    }

    var all = offsets(binding.log, "read_uncommitted");
    var committed = offsets(binding.log, "read_committed");
    assertEquals(List.of(1L, 2L, 3L, 3L, 4L), new ArrayList<>(all.values()));
    assertEquals(List.of(1L, 2L, 3L, 4L), new ArrayList<>(committed.values()));
    all.keySet().removeAll(committed.keySet());
    assertEquals(List.of(3L), new ArrayList<>(all.values()));
    evidence.put("abortedOffsets", all.keySet());
    evidence.put("committedOffsets", committed.keySet());
    var config = System.getenv("COMMIT_RECEIPT_CONFIG");
    if (config != null) {
      evidence.put("httpDelivery", HttpDeliveryCheck.run(() -> open(binding), Path.of(config),
          () -> child(dir, binding, "QUERY", Path.of(config), 0)));
    }
    Files.writeString(Path.of("target/partition-progress.json"),
        JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(evidence) + "\n");
  }

  /** 独立消费者读到末端，未提交隔离级别只用于验证中断前确实已发到 broker。 */
  private Map<Long, Long> offsets(TopicPartition log, String isolation) {
    var settings = new HashMap<>(SETTINGS);
    settings.put("isolation.level", isolation);
    settings.put("enable.auto.commit", false);
    var result = new LinkedHashMap<Long, Long>();
    try (var consumer = new KafkaConsumer<>(settings, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      consumer.assign(List.of(log));
      consumer.seek(log, 0);
      long end = consumer.endOffsets(List.of(log)).get(log);
      long deadline = System.nanoTime() + SECONDS.toNanos(20);
      while (consumer.position(log) < end) {
        assertTrue(System.nanoTime() < deadline);
        for (var record : consumer.poll(Duration.ofMillis(250))) {
          var entry = WorkerPreparationCodec.read(record.value(), Entry.class);
          if (entry.candidate() != null) result.put(record.offset(), entry.candidate().frame().commitSeq());
        }
      }
    }
    return result;
  }
}
