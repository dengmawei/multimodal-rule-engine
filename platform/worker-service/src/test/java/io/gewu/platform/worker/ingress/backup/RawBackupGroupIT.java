package io.gewu.platform.worker.ingress.backup;

import static io.gewu.platform.plan.BackupObservation.State.*;
import static io.gewu.platform.worker.ingress.backup.BranchIngressIT.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.json.WireException;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.commit.PartitionJournal;
import io.gewu.platform.worker.commit.SchedulerKafka;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** 显式独占联验。来源、计算入口日志和备份组共用本轮 broker，原表另由测试宿主提供。 */
class RawBackupGroupIT {
  private static final String RAW = "{\"deviceId\":\"D1\",\"timestamp\":5,\"properties\":{\"inlet\":0.50,\"outlet\":1.20}}";
  private static final List<String> VALUES = List.of(RAW, RAW.replace(":5,", ":6,"),
      RAW.replace("D1", "D9"), "{}", "A", "tail");
  private final RawArchiveFixture db = new RawArchiveFixture();
  private final TopicPartition input = new TopicPartition("pump-" + UUID.randomUUID(), 0);

  @Test void compareGroupAndIngressAcrossArchivePauseAndLostReply() throws Exception {
    compare(ConflictSeed.SINGLE_REQUEST);
  }

  enum ConflictSeed { SINGLE_REQUEST, SEPARATE_REQUESTS }

  void compare(ConflictSeed seed) throws Exception {
    db.requireEmpty();
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var settings = kafka.settings();
      try (var admin = Admin.create(settings);
           var producer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer())) {
        admin.createTopics(List.of(new NewTopic(input.topic(), 1, (short) 1)
            .configs(Map.of("message.timestamp.type", "LogAppendTime")))).all().get(30, SECONDS);
        send(producer, input, 0);
        var plan = plan(KafkaPointReader.sourceIdentity(admin, input.topic()), "primary");
        var source = Source.of(plan.key().stream().ref());
        var group = new Group(source, input, settings, admin);
        var log = kafka.newLog();
        try (var journal = kafka.open(log, plan.start(), plan.version(), owner(plan, 1));
             var reader = new SharedKafkaReader(settings, input.topic(), plan.key(), 4096,
                 SharedKafkaReader.FirstReceipt.platformAppendTime())) {
          var run = open(plan, 1, journal);
          paused(group, producer, reader, run, journal);
        }

        // 新许可隔离旧写者，入口只能从自己的事务日志恢复，不能从备份组或原表推导位置。
        try (var recovered = kafka.open(log, plan.start(), plan.version(), owner(plan, 2))) {
          var run = open(plan, 2, recovered);
          verifyIngress(recovered);
          check("reopened", group, run, 1, 3, rows(1));
          loseReply(group, run);
          resume(group, run);
          conflict(group, producer, run, seed);
        }
      }
    }
  }

  private void paused(Group group, KafkaProducer<String, String> producer, SharedKafkaReader reader,
                      IngressRun run, PartitionJournal journal) throws Exception {
    var archive = db.open(group.source());
    var offline = new AtomicBoolean();
    var rejected = new AtomicBoolean();
    try (var worker = group.start(values -> {
      if (!offline.get()) {
        archive.save(values);
        return;
      }
      // 故障限于备份存储接口。即使自动重试，独占库仍可由独立查询核账。
      assertFirst(group, values, 1);
      rejected.set(true);
      throw new IllegalStateException("RAW_ARCHIVE_UNAVAILABLE");
    })) {
      worker.awaitCommitted(1);
      var confirmed = worker.observe().committedAt();
      check("initial", group, run, 1, 0, rows(1));
      offline.set(true);
      for (int i = 1; i <= 3; i++) send(producer, input, i);
      await().atMost(60, SECONDS).until(() -> worker.observe().state() == RETRYING && rejected.get());

      for (int i = 0; i < 3; i++) {
        var handoff = poll(reader, run.request(0)).get(0);
        assertEquals(i, handoff.read().offset());
        assertTrue(handoff.commit(batch -> {}));
      }
      assertThrows(WireException.class, () -> poll(reader, run.request(0)));
      assertEquals(4, reader.fetched());
      verifyIngress(journal);
      assertEquals(confirmed, worker.observe().committedAt());
      check("unavailable", group, run, 1, 3, rows(1));
    }
  }

  private static void verifyIngress(PartitionJournal journal) {
    for (int i = 0; i < 3; i++) {
      var step = journal.committed(i + 1).steps().get(0);
      assertEquals(i, step.trigger().offset());
      assertEquals(i == 2 ? 0 : 2, step.downstream().size());
      for (var message : step.downstream()) {
        var frame = Frame.decode(message.payload());
        assertTrue(Arrays.equals(VALUES.get(i).getBytes(UTF_8), PartitionUpdate.decode(frame.source())),
            "INGRESS_PAYLOAD_MISMATCH");
      }
    }
  }

  private void loseReply(Group group, IngressRun run) throws Exception {
    var dropped = new AtomicBoolean();
    try (var worker = group.start(values -> {
      assertFirst(group, values, 1);
      // 只落首条，读到应答首字节就关闭。自动重试继续拒绝，直到明确关闭本轮消费者。
      if (!dropped.get()) {
        try {
          var payload = values.get(new Offset(group.source(), 0, 1));
          db.interruptReply(group.source(), "0\t1\t" + payload);
          dropped.set(true);
        } catch (Exception failure) {
          throw new AssertionError("RECEIPT_FAULT_NOT_REACHED", failure);
        }
      }
      throw new IllegalStateException("RAW_WRITE_UNCONFIRMED");
    })) {
      await().atMost(60, SECONDS).until(() -> worker.observe().state() == RETRYING && dropped.get());
      assertNull(worker.observe().committedAt());
      check("reply-interrupted", group, run, 1, 3, rows(2));
    }
  }

  private void resume(Group group, IngressRun run) throws Exception {
    var archive = db.open(group.source());
    var replayed = new CopyOnWriteArrayList<Offset>();
    try (var worker = group.start(values -> {
      replayed.addAll(values.keySet());
      archive.save(values);
    })) {
      worker.awaitCommitted(4);
      assertEquals(List.of(new Offset(group.source(), 0, 1), new Offset(group.source(), 0, 2),
          new Offset(group.source(), 0, 3)), replayed);
      check("caught-up", group, run, 4, 3, rows(4));
    }
  }

  private void conflict(Group group, KafkaProducer<String, String> producer, IngressRun run,
                        ConflictSeed seed) throws Exception {
    send(producer, input, 4);
    send(producer, input, 5);
    // 只改变夹具请求边界。即使同文副本在写入时消失，两个入口仍须逐行看到七行。
    String[] records = {"0\t4\tQQ==", "0\t4\tQQ==", "0\t4\tQg=="};
    switch (seed) {
      case SINGLE_REQUEST -> db.seed(group.source(), records);
      case SEPARATE_REQUESTS -> {
        for (var record : records) db.seed(group.source(), record);
      }
    }
    var expected = rows(4);
    expected.addAll(List.of("0\t4\t0\t41", "0\t4\t0\t41", "0\t4\t0\t42"));
    check("seeded-conflict", group, run, 4, 3, expected);

    // 确认新会话实际重读原位置及其字节，再交给生产归档判定冲突。
    var archive = db.open(group.source());
    var received = new AtomicLong(-1);
    try (var worker = group.start(values -> {
      received.set(assertFirst(group, values, 4).position());
      archive.save(values);
    })) {
      worker.awaitConflict();
      assertEquals(4, received.get());
      var observation = worker.observe();
      System.out.printf("archive-conflict receivedOffset=%d state=%s alive=%b confirmed=%b%n",
          received.get(), observation.state(), worker.thread.isAlive(), observation.committedAt() != null);
    }
    check("conflict-stopped", group, run, 4, 3, expected);
  }

  static void send(KafkaProducer<String, String> producer, TopicPartition input, int index) throws Exception {
    var result = producer.send(new ProducerRecord<>(input.topic(), 0, null, VALUES.get(index))).get(20, SECONDS);
    assertEquals(input.topic(), result.topic());
    assertEquals(0, result.partition());
    assertEquals(index, result.offset());
  }

  static Offset assertFirst(Group group, Map<Offset, String> batch, int index) {
    var first = batch.entrySet().iterator().next();
    assertTrue(new Offset(group.source(), 0, index).equals(first.getKey()), "RAW_FIRST_OFFSET_MISMATCH");
    var encoded = Base64.getEncoder().encodeToString(VALUES.get(index).getBytes(UTF_8));
    assertTrue(encoded.equals(first.getValue()), "RAW_FIRST_PAYLOAD_MISMATCH");
    return first.getKey();
  }

  static List<String> rows(int end) {
    var rows = new ArrayList<String>();
    for (int i = 0; i < end; i++)
      rows.add("0\t" + i + "\t0\t" + HexFormat.of().withUpperCase().formatHex(VALUES.get(i).getBytes(UTF_8)));
    return rows;
  }

  private void check(String stage, Group group, IngressRun run, long next, long computation,
                     List<String> expected) throws Exception {
    var actual = group.next();
    var ingress = run.next();
    assertEquals(next, actual);
    assertEquals(Map.of(0, computation), ingress);
    // 同一轮读取逐行比对后仅输出计数，失败时也不展开原文。
    var stored = db.assertRows(group.source(), expected);
    System.out.printf("archive-check %s backupNext=%d ingressNext=%d physicalRows=%d%n",
        stage, actual, ingress.get(0), stored);
  }

  record Group(Source source, TopicPartition input, Map<String, Object> settings, Admin admin) {
    long next() throws Exception {
      var offsets = admin.listConsumerGroupOffsets(KafkaRawBackup.groupId(source))
          .partitionsToOffsetAndMetadata().get(10, SECONDS);
      assertEquals(Set.of(input), offsets.keySet());
      return offsets.get(input).offset();
    }

    Session start(RawArchive archive) {
      return new Session(this, new KafkaRawBackup(source, input.topic(), settings, archive));
    }
  }

  /** 每次换代都先等待前一备份线程退出。未捕获异常和断言必须传回测试线程。 */
  static final class Session implements AutoCloseable {
    final Group group;
    final KafkaRawBackup backup;
    final Thread thread;
    final AtomicReference<Throwable> failure = new AtomicReference<>();

    Session(Group group, KafkaRawBackup backup) {
      this.group = group;
      this.backup = backup;
      thread = new Thread(backup, "isolated-raw-group");
      thread.setUncaughtExceptionHandler((t, error) -> failure.set(error));
      thread.start();
    }

    BackupObservation observe() {
      if (failure.get() != null) throw new AssertionError(failure.get());
      return backup.observe(new BackupObservation.Query("worker", group.source().spaceId().value(),
          group.source().sourceInstanceId().value()));
    }

    void awaitCommitted(long next) {
      await().atMost(60, SECONDS).until(() -> observe().committedAt() != null && group.next() == next);
      assertEquals(ENABLED, observe().state());
    }

    void awaitConflict() {
      // 必须在 close 发出中断前自行停领。
      await().atMost(60, SECONDS).until(() -> observe().state() == CONFLICT && !thread.isAlive());
      assertNull(observe().committedAt());
    }

    @Override public void close() throws InterruptedException {
      thread.interrupt();
      thread.join(30000);
      assertFalse(thread.isAlive());
      assertNull(failure.get());
    }
  }
}
