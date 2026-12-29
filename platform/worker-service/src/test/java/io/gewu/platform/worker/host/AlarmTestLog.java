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
  private final boolean receiver;
  private Authority current;
  private Boundary pending;
  final Boundary origin;
  final RuntimeJournal journal;

  AlarmTestLog(SchedulerKafka kafka, RuntimeArchive archive, Partition part, CodecRef format,
               PackageDigest scope, boolean receiver) throws Exception {
    var log = kafka.newLog();
    this.receiver = receiver;
    origin = new Boundary(part, 0, 0, EventStateCodec.digest(List.of("isolated-alarm-log",
        scope, part, log.clusterId(), log.topicId().toString(), log.log().topic(), log.log().partition())));
    current = new Authority(origin, 1, new Identity("test-" + UUID.randomUUID()),
        Map.of(EventPartition.INPUT, 0L), format, null);
    journal = new RuntimeJournal(kafka.settings(), log, archive, this, current, current, null);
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
    // 五个原图分区均不具备外发责任。只有单独的测试接收日志允许一条已核实的正文。
    assertEquals(receiver ? 1 : 0, targets.size());
    pending = CODEC.reference(frame);
  }

  @Override public void settle(Authority owner, Lookup proof) {
    check(owner);
    assertEquals(pending, proof.requested());
    assertEquals(Outcome.COMMITTED, proof.outcome());
    current = new Authority(pending, owner.ownerEpoch(), owner.permitId(),
        Map.of(EventPartition.INPUT, pending.commitSeq()), owner.stateFormat(), null);
    pending = null;
  }

  @Override public void close() { journal.close(); }
}
