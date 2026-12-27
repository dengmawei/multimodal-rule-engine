package io.gewu.platform.worker.commit;

import io.gewu.platform.workbench.preview.trial.TrialReplayIT;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.worker.commit.JournalSamples.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只在联验 profile 加入 Worker 测试类。独占 Kafka，正式样本先产生非空状态、点值和两份真实 HTTP 回执。 */
class TrialJournalIT {
  @TempDir Path root;

  @Test void committedPointsAndReceiptsSurviveBothTrials() throws Exception {
    var batch = batch(1, START, "seed", input(20, "10", null), input(21, "40", "25"));
    try (var broker = new SchedulerKafka(); var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B")) {
      broker.start();
      var log = broker.newLog();
      var routes = List.of(a.route(4), b.route(4));
      String before;
      try (var journal = broker.open(log, START, VERSION, permit(1));
           var delivery = new HttpDelivery(journal, permit(1), (p,t) -> {}, routes)) {
        journal.submit(batch);
        for (var peer : List.of(a,b)) {
          delivery.poll(peer.target.targetId()).toCompletableFuture().get(10, TimeUnit.SECONDS);
          assertEquals(1, peer.effects.size());
          assertEquals(1, peer.requests.size());
          assertEquals(1, delivery.backlog(peer.target.targetId()).confirmed());
        }
        assertEquals(batch, journal.committed(1));
        before = capture(journal, delivery, a, b);
        TrialReplayIT.exercise(root);
        assertEquals(before, capture(journal, delivery, a, b));
      }
      try (var recovered = broker.open(log, START, VERSION, permit(2));
           var delivery = new HttpDelivery(recovered, permit(2), (p,t) -> {}, routes)) {
        var after = capture(recovered, delivery, a, b);
        assertEquals(before, after);
        Files.writeString(Path.of("target/trial-journal.json"), GraphDocuments.write(Map.of(
            "before", GraphDocuments.read(before), "afterTakeover", GraphDocuments.read(after))));
      }
    }
  }

  private String capture(PartitionJournal journal, HttpDelivery delivery, ReceiptPeer a, ReceiptPeer b) {
    var batch = journal.committed(1);
    var statuses = batch.steps().get(1).deliveries().stream().map(output ->
        delivery.status(output.delivery().effectId())).toList();
    return GraphDocuments.write(Map.of("head", journal.head(), "steps", batch.steps(), "statuses", statuses,
        "requests", List.of(a.requests.size(), b.requests.size()), "effects", List.of(a.effects,b.effects)));
  }
}
