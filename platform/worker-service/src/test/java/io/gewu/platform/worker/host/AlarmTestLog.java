package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.worker.commit.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅管理本测试新建的独占主题。控制意向只留内存，不签发 START、设备证明或现场租约。 */
final class AlarmTestLog implements RuntimeJournal.Access, AutoCloseable {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  enum Mode { AUDIT, COPY, ORIGINAL, FIXED }
  private final Mode mode;
  private final KafkaBatchLog.Binding log;
  private final RuntimeArchive archive;
  private final Authority initial;
  private final Map<String, Object> settings;
  boolean interruptRegistration;
  boolean interruptSettlement;
  Lookup recovered;
  // 仅供原批样本重放登记输入。保留首次排除的原结论，不能用后续日志缺行代替。
  final List<RuntimeCommit> registered = new ArrayList<>();
  Lookup excluded;
  private Authority current;
  private Boundary pending;
  final Boundary origin;
  RuntimeJournal journal;

  AlarmTestLog(SchedulerKafka kafka, RuntimeArchive archive, Partition part, CodecRef format,
               PackageDigest scope, boolean receiver) throws Exception {
    this(kafka, archive, part, format, scope, receiver ? Mode.COPY : Mode.AUDIT);
  }

  AlarmTestLog(SchedulerKafka kafka, RuntimeArchive archive, Partition part, CodecRef format,
               PackageDigest scope, Mode mode) throws Exception {
    this(kafka, archive, part, format, scope, mode, kafka.newLog());
  }

  KafkaBatchLog.Binding binding() { return log; }

  AlarmTestLog(SchedulerKafka kafka, RuntimeArchive archive, Partition part, CodecRef format,
               PackageDigest scope, Mode mode, KafkaBatchLog.Binding log) {
    this.log = log;
    this.mode = mode;
    this.archive = archive;
    settings = kafka.settings();
    origin = new Boundary(part, 0, 0, EventStateCodec.digest(List.of("isolated-alarm-log",
        scope, part, log.clusterId(), log.topicId().toString(), log.log().topic(), log.log().partition())));
    current = new Authority(origin, 1, new Identity("test-" + UUID.randomUUID()),
        Map.of(EventPartition.INPUT, 0L), format, null);
    initial = current;
    journal = new RuntimeJournal(settings, log, archive, this, initial, current, null);
  }

  void reopen() {
    journal.close();
    recovered = null;
    journal = new RuntimeJournal(settings, log, archive, this, initial, current, pending);
    if (mode == Mode.ORIGINAL && recovered != null && recovered.outcome() == Outcome.NOT_COMMITTED) {
      assertNull(excluded);
      assertNull(pending);
      assertEquals(origin, journal.current().head());
      excluded = recovered;
      // 已排除原笔才切换隔离计算代。原业务事件不变，下一笔的帧摘要必须不同。
      journal.close();
      current = new Authority(origin, current.ownerEpoch() + 1, new Identity("test-" + UUID.randomUUID()),
          current.nextPositions(), current.stateFormat(), null);
      journal = new RuntimeJournal(settings, log, archive, this, initial, current, null);
    }
  }

  @Override public void check(Authority owner) {
    if (!owner.equals(current)) throw new SecurityException("FENCED_WRITER");
  }

  @Override public void reserve(Authority owner, RuntimeCommit frame) {
    check(owner);
    assertNull(pending);
    frame.requireAppend(owner);
    assertEquals(1, frame.inputs().size());
    assertEquals(EventPartition.INPUT, frame.inputs().get(0).channelId());
    assertEquals(frame.commitSeq(), frame.inputs().get(0).nextPosition());
    var targets = frame.calculations().stream().flatMap(c -> c.results().stream())
        .flatMap(r -> r.targets().stream()).toList();
    // 审计图维持零外发。隔离新修订只在原告警阶段按 mapping 交接条数逐项登记。
    if (mode == Mode.ORIGINAL || mode == Mode.FIXED) {
      assertEquals("sustained-alarm", origin.partition().stageId().value());
      assertEquals(frame.handoffs().size(), targets.size());
      // 原双模式保留一笔排除和四笔提交。独立 15 报脚本有 11 个全员截止，不能重开或重登。
      if (mode == Mode.ORIGINAL) assertTrue(registered.size() < 5);
      else assertTrue(registered.size() < 11);
      registered.add(frame);
    } else assertEquals(mode == Mode.COPY ? 1 : 0, targets.size());
    pending = CODEC.reference(frame);
    if (interruptRegistration) throw new IllegalStateException("TEST_REGISTER_REPLY_LOST");
  }

  @Override public void settle(Authority owner, Lookup proof) {
    check(owner);
    assertEquals(pending, proof.requested());
    if (interruptSettlement) throw new IllegalStateException("TEST_COMMIT_REPLY_LOST");
    recovered = proof;
    if (proof.outcome() == Outcome.NOT_COMMITTED && interruptRegistration) {
      pending = null;
      interruptRegistration = false;
      return;
    }
    assertEquals(Outcome.COMMITTED, proof.outcome());
    current = new Authority(pending, owner.ownerEpoch(), owner.permitId(),
        Map.of(EventPartition.INPUT, pending.commitSeq()), owner.stateFormat(), null);
    pending = null;
  }

  @Override public void close() { journal.close(); }
}
