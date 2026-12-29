package io.gewu.platform.worker.commit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.KafkaBatchLog.Binding;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;

/** 复用分区事务联验的独占回环 broker。仅控制授权为测试替身。 */
public final class SchedulerKafka implements AutoCloseable {
  private final JournalBroker broker = new JournalBroker();
  private final Map<String, Object> settings = Map.of("bootstrap.servers", "127.0.0.1:" + broker.port);

  public SchedulerKafka() throws IOException {}

  public void start() throws Exception { broker.start(); }

  void start(int transactionSegmentBytes) throws Exception { broker.start(transactionSegmentBytes); }

  public Map<String, Object> settings() { return settings; }

  /** 子进程仅获得本夹具的回环端口和冻结日志绑定，broker 生命周期留在父进程。 */
  int crashWriter(Binding binding, Class<?> writer, List<String> args) throws Exception {
    return broker.crashWriter(binding, writer, args);
  }

  /** 停止追加后按原物理绑定只读已提交记录，不授代、不重开、不写 GRANT。 */
  public List<String> alarmRecords(Binding binding) {
    assertEquals(broker.clusterId, binding.clusterId());
    var records = new ArrayList<String>();
    try (var reader = new KafkaBatchLog(settings, binding)) {
      reader.readCommitted(bytes -> {
        var text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        records.add(text);
      });
    }
    return List.copyOf(records);
  }

  public Binding newLog() throws Exception {
    var topic = "gewu-scheduler-" + UUID.randomUUID();
    try (var admin = Admin.create(settings)) {
      assertEquals(broker.clusterId, admin.describeCluster().clusterId().get(15, SECONDS));
      var result = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
          .configs(Map.of("cleanup.policy", "delete", "retention.ms", "-1", "retention.bytes", "-1"))));
      result.all().get(30, SECONDS);
      var topicId = result.topicId(topic).get(15, SECONDS);
      // 建题确认可能先于 broker 可见。仅在独占夹具等待同一主题和分区就绪，生产恢复仍严格核对原绑定。
      await().atMost(30, SECONDS).until(() -> {
        try {
          var actual = admin.describeTopics(List.of(topic)).topicNameValues().get(topic).get(15, SECONDS);
          assertEquals(topicId, actual.topicId());
          assertEquals(1, actual.partitions().size());
          var partition = actual.partitions().get(0);
          return partition.partition() == 0 && partition.leader() != null && !partition.isr().isEmpty();
        } catch (ExecutionException failure) {
          if (failure.getCause() instanceof UnknownTopicOrPartitionException) return false;
          throw failure;
        }
      });
      return new Binding(broker.clusterId, topicId, new TopicPartition(topic, 0));
    }
  }

  public PartitionJournal open(Binding binding, Boundary start, Identity version, Permit owner) {
    return KafkaBatchLog.open(settings, binding, start, version, owner, new JournalSamples.Access());
  }

  /** 只给隔离故障副本注入缺批，不能改写正常日志。 */
  KafkaBatchLog newFaultLog(Binding binding) { return new KafkaBatchLog(settings, binding); }

  @Override public void close() throws InterruptedException { broker.close(); }
}
