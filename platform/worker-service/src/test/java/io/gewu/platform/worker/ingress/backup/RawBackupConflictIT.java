package io.gewu.platform.worker.ingress.backup;

import static io.gewu.platform.worker.ingress.backup.RawBackupGroupIT.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.worker.commit.SchedulerKafka;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** 另用新库和新组验证同位异文拒绝。这里没有同文副本，不覆盖七行用例。 */
class RawBackupConflictIT {
  @Test void stopBeforeTailWhenOffsetHasTwoDifferentPayloads() throws Exception {
    var db = new RawArchiveFixture();
    db.requireEmpty();
    var input = new TopicPartition("pump-" + UUID.randomUUID(), 0);
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var settings = kafka.settings();
      try (var admin = Admin.create(settings);
           var producer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer())) {
        admin.createTopics(List.of(new NewTopic(input.topic(), 1, (short) 1)
            .configs(Map.of("message.timestamp.type", "LogAppendTime")))).all().get(30, SECONDS);
        for (int i = 0; i < 4; i++) send(producer, input, i);
        var plan = BranchIngressIT.plan(KafkaPointReader.sourceIdentity(admin, input.topic()), "primary");
        var source = Source.of(plan.key().stream().ref());
        var group = new Group(source, input, settings, admin);

        // 已确认前缀必须由真实备份组写入。退出首个消费者后才发送冲突和尾条。
        try (var worker = group.start(db.open(source))) {
          worker.awaitCommitted(4);
        }
        var expected = rows(4);
        db.assertRows(source, expected);
        send(producer, input, 4);
        send(producer, input, 5);
        db.seed(source, "0\t4\tQQ==", "0\t4\tQg==");
        expected.addAll(List.of("0\t4\t0\t41", "0\t4\t0\t42"));
        check("seeded-pair", group, db, expected);

        var archive = db.open(source);
        var received = new AtomicBoolean();
        try (var worker = group.start(values -> {
          assertFirst(group, values, 4);
          received.set(true);
          archive.save(values);
        })) {
          worker.awaitConflict();
          assertTrue(received.get());
        }
        // 同组仍需从 4 开始。整表只含前四行和冲突对，位点 5 不得写入。
        check("pair-stopped", group, db, expected);
      }
    }
  }

  private static void check(String stage, Group group, RawArchiveFixture db, List<String> expected)
      throws Exception {
    var next = group.next();
    assertEquals(4, next);
    int count = db.assertRows(group.source(), expected);
    System.out.printf("archive-check %s backupNext=%d physicalRows=%d%n", stage, next, count);
  }
}
