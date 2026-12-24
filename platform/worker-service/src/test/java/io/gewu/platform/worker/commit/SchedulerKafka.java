package io.gewu.platform.worker.commit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.KafkaBatchLog.Binding;
import java.io.IOException;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;

/** 复用分区事务联验的独占回环 broker。仅控制授权为测试替身。 */
public final class SchedulerKafka implements AutoCloseable {
  private final JournalBroker broker = new JournalBroker();
  private final Map<String, Object> settings = Map.of("bootstrap.servers", "127.0.0.1:" + broker.port);

  public SchedulerKafka() throws IOException {}

  public void start() throws Exception { broker.start(); }

  Map<String, Object> settings() { return settings; }

  public Binding newLog() throws Exception {
    var topic = "gewu-scheduler-" + UUID.randomUUID();
    try (var admin = Admin.create(settings)) {
      assertEquals(broker.clusterId, admin.describeCluster().clusterId().get(15, SECONDS));
      var result = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
          .configs(Map.of("cleanup.policy", "delete", "retention.ms", "-1", "retention.bytes", "-1"))));
      result.all().get(30, SECONDS);
      return new Binding(broker.clusterId, result.topicId(topic).get(15, SECONDS), new TopicPartition(topic, 0));
    }
  }

  public PartitionJournal open(Binding binding, Boundary start, Identity version, Permit owner) {
    return KafkaBatchLog.open(settings, binding, start, version, owner, new JournalSamples.Access());
  }

  /** 只给隔离故障副本注入缺批，不能改写正常日志。 */
  KafkaBatchLog newFaultLog(Binding binding) { return new KafkaBatchLog(settings, binding); }

  @Override public void close() throws InterruptedException { broker.close(); }
}
