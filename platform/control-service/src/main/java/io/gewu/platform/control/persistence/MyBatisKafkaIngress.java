package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** 在运行父锁内更新 Kafka 位点和时间入箱。任何一侧失败由同一事务回滚。 */
final class MyBatisKafkaIngress {
  private final KafkaIngressMapper mapper;
  private final MyBatisTimeInput inbox;

  MyBatisKafkaIngress(KafkaIngressMapper mapper, MyBatisTimeInput inbox) {
    this.mapper = mapper;
    this.inbox = inbox;
  }

  List<KafkaIngress.Cursor> register(Row run, Actor actor, KafkaIngress.Registration registration) {
    var previous = read(run, actor);
    var byId = registration.starts().stream()
        .collect(Collectors.toMap(start -> start.partition().sourceId(), start -> start));
    if (!previous.isEmpty()) {
      if (previous.size() != byId.size() || previous.stream().anyMatch(cursor -> {
        var start = byId.get(cursor.partition().sourceId());
        return start == null || !start.partition().equals(cursor.partition()) || start.offset() != cursor.startOffset();
      })) throw conflict("KAFKA_SOURCE_BINDING_CHANGED");

      inbox.register(run, actor, registration.timeInput());
      if (registration.continuous() != null) inbox.fixKafkaKeyLimit(run, registration.maxSourceKeys(), false);
      return previous;
    }

    var binding = inbox.register(run, actor, registration.timeInput());
    // 非默认键额度与 Lane 和原生位点一次固定。重启或修改 Nacos 配置不能扩大原运行的入箱责任。
    if (registration.continuous() != null) inbox.fixKafkaKeyLimit(run, registration.maxSourceKeys(), true);
    for (var lane : binding.lanes()) {
      var start = byId.get(lane.sourcePartition());
      if (start == null || lane.admitted() != 0) throw conflict("KAFKA_SOURCE_BINDING_CHANGED");
      var cursor = KafkaIngress.Cursor.initial(run.operationId(), start.partition(), lane.laneId(), start.offset());
      changed(mapper.insert(KafkaIngressMapper.Checkpoint.from(cursor)));
    }
    return read(run, actor);
  }

  List<KafkaIngress.Cursor> read(Row run, Actor actor) {
    var cursors = mapper.list(run.operationId());
    if (!cursors.isEmpty()) inbox.sourceBinding(run, actor);
    return cursors.stream().map(KafkaIngressMapper.Checkpoint::cursor).toList();
  }

  KafkaIngress.Accepted accept(Row run, Actor actor, KafkaIngress.Partition partition, long expectedNextOffset,
      long offset, Integer leaderEpoch, KafkaIngress.Body body, Runnable requireIntake) {
    return acceptRecords(run, actor, partition, expectedNextOffset,
        List.of(new KafkaIngress.PolledRecord(offset, leaderEpoch, body)), requireIntake).get(0);
  }

  KafkaIngress.AcceptedBatch acceptBatch(Row run, Actor actor, KafkaIngress.Partition partition,
      long expectedNextOffset, List<KafkaIngress.PolledRecord> records, Runnable requireIntake) {
    var accepted = acceptRecords(run, actor, partition, expectedNextOffset, records, requireIntake);
    int fresh = Math.toIntExact(accepted.stream().filter(item -> item.receipt() != null).count());
    return new KafkaIngress.AcceptedBatch(accepted.get(accepted.size() - 1).checkpoint(), fresh);
  }

  private List<KafkaIngress.Accepted> acceptRecords(Row run, Actor actor, KafkaIngress.Partition partition,
      long expectedNextOffset, List<KafkaIngress.PolledRecord> records, Runnable requireIntake) {
    if (records.isEmpty() || records.size() > KafkaIngress.MAX_POLL_RECORDS) {
      throw new RunStartException("KAFKA_SOURCE_BATCH_SIZE_INVALID", 400);
    }
    var original = mapper.find(run.operationId(), partition.sourceId());
    if (original == null) throw conflict("KAFKA_SOURCE_PARTITION_NOT_BOUND");
    var binding = inbox.sourceBinding(run, actor);
    var dependencies = new Revision(binding.dependencyRevision());
    var cursor = original.cursor();
    var accepted = new ArrayList<KafkaIngress.Accepted>(records.size());
    var admission = inbox.new Admission(run, binding, cursor.laneId(), true);
    boolean intakeChecked = false;
    long previousOffset = -1;
    long expected = expectedNextOffset;

    // 运行父锁覆盖整个分区批次。校验或写入失败时，原始消息和检查点一并回滚。
    for (var record : records) {
      try {
        if (record.offset() <= previousOffset) throw conflict("KAFKA_SOURCE_BATCH_OFFSET_ORDER_INVALID");
        previousOffset = record.offset();
        var prepared = cursor.prepare(partition, expected, record.offset(), record.leaderEpoch(), record.body(), dependencies);
        if (prepared.input() == null) {
          accepted.add(new KafkaIngress.Accepted(cursor, null));
          continue;
        }
        if (!intakeChecked) {
          requireIntake.run();
          admission.prefetchKafkaIdentities(partition, cursor.nextOffset(), records);
          intakeChecked = true;
        }
        var admitted = admission.accept(prepared.input());
        if (!admitted.created() || admitted.receipt().laneSequence() != prepared.checkpoint().admitted()) {
          throw conflict("KAFKA_SOURCE_CHECKPOINT_MISMATCH");
        }
        cursor = prepared.checkpoint();
        expected = cursor.nextOffset();
        accepted.add(new KafkaIngress.Accepted(cursor, admitted.receipt()));
      } catch (RunStartException rejected) {
        if (records.size() == 1 || rejected.status() < 400 || rejected.status() >= 500) throw rejected;
        throw new KafkaIngress.BatchRejected(accepted.size(), rejected);
      }
    }
    if (intakeChecked) {
      admission.persistPosition();
      changed(mapper.advance(original, KafkaIngressMapper.Checkpoint.from(cursor)));
    }
    return accepted;
  }

  private static void changed(int count) {
    if (count != 1) throw conflict("KAFKA_SOURCE_CHECKPOINT_UPDATE_LOST");
  }

  private static RunStartException conflict(String code) {
    return new RunStartException(code, 409);
  }
}
