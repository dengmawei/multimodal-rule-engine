package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.ingress.PartitionExecutionTest.*;
import static io.gewu.platform.worker.ingress.StageInboxTest.*;
import static io.gewu.platform.worker.ingress.StageInbox.Progress.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.ingress.StageInbox.Upstream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 显式使用本机隔离 Kafka。四份独立事务日志均从已提交前缀重开，授权与原尝试保管为夹具。 */
class StageInboxIT {
  @Test void recoverMergedOrderBeforeTargetAndResumeWithoutRepeatingInputs() throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var bindings = new HashMap<Partition, KafkaBatchLog.Binding>();
      for (var id : List.of(FIRST, SECOND, INBOX, TARGET)) bindings.put(id, kafka.newLog());
      var pending = new AtomicReference<PartitionBatch>();
      var evidence = new ArrayList<String>();
      for (int epoch : List.of(1, 2)) {
        var encoding = epoch == 1 ? KafkaBatchLog.BatchEncoding.REUSE_CANONICAL : KafkaBatchLog.BatchEncoding.STANDARD;
        var a = permit(FIRST, epoch);
        var b = permit(SECOND, epoch);
        var owner = permit(INBOX, epoch);
        var target = permit(TARGET, epoch);
        try (var one = open(kafka, bindings, start(FIRST), STATE, a, encoding, access(a, ROUTES::requireRoutes));
             var two = open(kafka, bindings, start(SECOND), STATE, b, encoding, access(b, ROUTES::requireRoutes));
             var log = open(kafka, bindings, START, StageInbox.VERSION, owner, encoding, access(owner, row -> {}))) {
          if (epoch == 1) {
            assertEquals(Outcome.COMMITTED, one.submit(source(FIRST)).outcome());
            assertEquals(Outcome.COMMITTED, two.submit(source(SECOND)).outcome());
          } else {
            assertEquals(Outcome.COMMITTED, log.lookup(pending.get().reference()).outcome());
            assertEquals(source(FIRST), one.committed(1));
            assertEquals(source(SECOND), two.committed(1));
          }

          var inputs = epoch == 1 ? List.of(new Upstream(a, one), new Upstream(b, two))
              : List.of(new Upstream(b, two), new Upstream(a, one));
          var inbox = new StageInbox(ROUTES, TARGET, owner, log, inputs, () -> {}, Optional.ofNullable(pending.get()));
          if (epoch == 1) {
            for (var upstream : List.of(SECOND, FIRST, FIRST, SECOND))
              assertEquals(RECORDED, inbox.advance(upstream, pending::set));
          } else {
            assertEquals(List.of("B1", "A1", "A2", "B2"), read(inbox));
            assertEquals(EMPTY, inbox.advance(SECOND, batch -> fail()));
            assertEquals(RECORDED, inbox.advance(FIRST, pending::set));
            assertEquals(EMPTY, inbox.advance(FIRST, batch -> fail()));
            assertEquals(List.of("B1", "A1", "A2", "B2", "A3"), read(inbox));
          }

          try (var journal = open(kafka, bindings, BASE, STATE, target, encoding, access(target, inbox::requireAccepted));
               var pool = new PartitionScheduler<Map<Identity, Integer>>(LIMITS, ROUTES, RESERVES)) {
            var cursor = new IngressTarget(inbox, target, journal);
            var before = cursor.reconcile();
            assertEquals(epoch == 1 ? 0 : 2, before.nextPosition());
            Map<Identity, Integer> state = Map.of();
            for (long seq = 1; seq <= before.commitSeq(); seq++) {
              for (var step : journal.committed(seq).steps()) {
                var candidate = count(state, inbox.input(TARGET, step.position()).orElseThrow());
                assertEquals(candidate.step(), step);
                state = candidate.state();
              }
            }
            pool.register(target, before, STATE, state, QUOTA, PartitionExecutionTest::count, batch -> {}, journal);
            int expected = epoch == 1 ? 2 : 5;
            for (long i = before.nextPosition(); i < expected; i++)
              assertEquals(PartitionScheduler.Admission.ACCEPTED, cursor.offer(pool).orElseThrow());
            drained(pool, target);
            assertEquals(expected, cursor.reconcile().nextPosition());
            assertEquals(expected, pool.status(target).committed().get(id("group")));
            if (epoch == 2) assertTrue(cursor.offer(pool).isEmpty());
            evidence.add("epoch=" + epoch + " encoding=" + encoding + " input=" + read(inbox)
                + " inboxNext=" + log.head().nextPosition() + " targetBefore=" + before.nextPosition()
                + " targetAfter=" + cursor.reconcile().nextPosition()
                + " count=" + pool.status(target).committed().get(id("group")));
          }
        }
      }
      Files.write(Path.of("target/stage-inbox-kafka.txt"), evidence);
    }
  }

  private PartitionJournal open(SchedulerKafka kafka, Map<Partition, KafkaBatchLog.Binding> bindings,
                                Boundary base, Identity version, Permit owner, KafkaBatchLog.BatchEncoding mode,
                                PartitionJournal.Access access) {
    return KafkaBatchLog.open(kafka.settings(), bindings.get(owner.partition()), base, version, owner, access,
        KafkaBatchLog.DeliveryEncoding.INDIVIDUAL, mode);
  }
}
