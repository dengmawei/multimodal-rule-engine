package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 仅导出本轮独占夹具中已经提交的规范原件。测试持有记录与日志分别取证，不转存地址或凭据。 */
final class AlarmJournalExport {
  record Journal(String cluster, String topic, String topicId, int partition) {
    static Journal of(KafkaBatchLog.Binding address) {
      return new Journal(address.clusterId(), address.log().topic(), address.topicId().toString(), address.log().partition());
    }
  }
  record Request(long sequence, Boundary frame, Identity attemptId) {}
  record Action(String kind, PackageDigest startDigest, long epoch, Journal journal, Request request,
                Identity envelope, RuntimeDelivery delivery, DeliveryJournal.Anchor previous,
                DeliveryJournal.Anchor anchor) {}
  record Issued(WorkerPreparation.Command command, AlarmChannel.Start start,
                AssetBindingSnapshot.SnapshotRef ref, String snapshot) {}
  record Sample(String mode, ExecutionPlanCodec.Frozen plan, Issued issued, AlarmFence.Scope scope,
                Journal compute, Journal delivery, List<String> frames, List<String> records,
                List<String> payloads, List<Action> actions, Boundary head, DeliveryJournal.Anchor tail) {}

  static Sample capture(String mode, AlarmOutboxIT.Bound stages, ExecutionPlan plan, Issued issued,
                        AlarmFence.Seal first, AlarmAuthoritySample.Proof trigger,
                        AlarmFence.Seal second, AlarmAuthoritySample.Proof recovery, long confirmingEpoch) {
    var source = stages.logs.get(2);
    var head = source.journal.current().head();
    var receipts = stages.outbox.receipts;
    var tail = receipts.anchor();
    var frames = stages.kafka.alarmRecords(source.binding());
    var records = stages.kafka.alarmRecords(stages.log);
    assertEquals(head.commitSeq(), frames.size());
    assertEquals(tail.sequence(), records.size());
    assertEquals(head, tail.scanned());
    assertEquals(head, tail.releaseThrough());
    assertEquals(plan.planFingerprint(), stages.scope.graph());
    var codec = new RuntimeJsonCodec();
    for (int i = 0; i < frames.size(); i++) {
      var ref = source.journal.reference(i + 1L);
      assertEquals(Outcome.COMMITTED, source.journal.lookup(ref).outcome());
      assertEquals(frames.get(i), codec.write(source.journal.committed(ref)));
      assertArrayEquals(frames.get(i).getBytes(UTF_8), stages.archive.read(ref.frameDigest()));
    }

    var actions = new ArrayList<Action>();
    var payloads = new ArrayList<String>();
    var physical = Journal.of(stages.log);
    var items = receipts.items(stages.outbox.binding, 0, 3);
    assertEquals(2, items.size());
    var digest = issued == null ? null : issued.start().digest();
    DeliveryJournal.Anchor previous = null;
    for (int i = 0; i < items.size(); i++) {
      var held = List.of(first, second).get(i);
      var committed = List.of(trigger, recovery).get(i);
      var attempt = held.attempt();
      assertEquals(stages.scope, held.scope());
      assertEquals(attempt.effectId(), items.get(i).responsibility().effectId());
      assertEquals(committed.delivery(), attempt.reconcile(committed.delivery()));
      assertEquals(List.of(new DeliveryJournal.Attempt(committed.delivery(), null)), items.get(i).attempts());
      var bytes = stages.archive.read(attempt.target().payloadDigest());
      attempt.target().requirePayload(bytes);
      payloads.add(new String(bytes, UTF_8));

      // 序号取自交付日志实际责任顺序。旧样本缺原签发，只留动作及原代次对照，禁止补签。
      var original = new Request(i + 1L, attempt.committed(), attempt.attemptId());
      actions.add(new Action("RESERVE", digest, held.epoch(), physical, original, held.envelope(),
          attempt, previous, held.anchor()));
      actions.add(new Action("CONFIRM", digest, confirmingEpoch, physical, original, held.envelope(),
          committed.delivery(), held.anchor(), committed.prefix()));
      previous = committed.prefix();
    }
    assertEquals(tail, receipts.anchor());
    assertEquals(head, source.journal.current().head());
    return new Sample(mode, ExecutionPlanCodec.freeze(plan), issued, stages.scope,
        Journal.of(source.binding()), physical, frames, records, payloads, actions, head, tail);
  }
}
