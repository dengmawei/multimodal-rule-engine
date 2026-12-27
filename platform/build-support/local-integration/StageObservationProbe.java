package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PointRunObservations;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.control.domain.StageProgress.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.DeliveryJournal.Binding;
import io.gewu.platform.worker.delivery.*;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.ingress.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 独立编译的跨模块联验。复用 Worker 的受控日志和原责任，生产服务不互相引入实现类。 */
public final class StageObservationProbe extends TargetFixture {
  private final RecoverySamples recovery = new RecoverySamples();
  private final PointRunObservations runs = new PointRunObservations((token, space) ->
      new Viewer("tenant", "org", space, "viewer", "control", Long.MAX_VALUE));

  private StageObservationProbe() throws IOException {}

  private static Identity id(String value) { return new Identity(value); }

  private Source source() {
    var ref = new DataStreamContract.StreamRef(id("plant-a"), id("pumps"), id("temperature"),
        new Revision("1"), new Revision("2"));
    var stream = new DataStreamContract(1, ref, List.of(new DataStreamContract.PointField(
        "properties.temperature", id("T"), ValueType.Primitive.INT32, "℃")));
    var inputs = List.of("D1", "D2").stream().map(device ->
        new IngressBranch.Input(new IngressBranch.Lane(0, id(device)), List.of(id("T")))).toList();
    var branch = new IngressBranch(ref, id("complete"), id("U01"), RuntimeWindow.Policy.STRICT,
        RuntimeWindow.ProgressSource.VERIFIED_MARKER, 0, 15000, inputs);
    var partition = new PartitionCommit.Partition(ref.spaceId(), id("replay"), id("v1"), id("read"), id("in"));
    var permit = new PartitionCommit.Permit(partition, 1, id("owner"));
    var key = new SharedIngress.Key(stream, PackageDigest.ofBytes(new byte[]{1}), id("live"));
    var plan = SharedIngress.Subscription.timed(key, partition, Map.of(0, 7L), id("temperature"), List.of(branch));
    try (var log = new InMemoryJournal().open(plan.start(), plan.version(), permit)) {
      var ingress = new IngressRun(plan, (s, r, v, stage, subject) -> subject, (s, p) -> {}, permit,
          log, (s, p, c) -> {}, Clock.fixed(Instant.ofEpochMilli(13000), ZoneOffset.UTC));
      var proofs = inputs.stream().map(input -> new BranchTimeline.Proof(input.lane(), 1, 7, 10000L)).toList();
      ingress.control(new BranchTimeline.Control(ref, BranchTimeline.Action.PROGRESS, proofs, null, null, null), b -> {});
      var status = ingress.status(branch.branchId());
      assertEquals(10000L, status.closedThrough());
      return Source.from(branch, status.positions().stream().map(p -> new Lane(p.lane().partition(),
          p.lane().device().value(), p.next(), p.firstReceivedAtMillis(), p.progressMillis(),
          p.idle(), status.blocking().contains(p.lane()))).toList(), null);
    }
  }

  private TargetDelivery.Route route(Binding binding) {
    return new TargetDelivery.Route(new DeliveryEndpoint() {
      public ResultDelivery.Target target() { return StageObservationProbe.this.target(binding); }
      public Evidence write(DeliveryJournal.Responsibility item, RuntimeDelivery attempt, byte[] payload, Runnable auth) {
        throw new AssertionError("unexpected send");
      }
      public Evidence lookup(DeliveryJournal.Responsibility item, RuntimeDelivery attempt, Runnable auth) {
        auth.run();
        assertEquals(b, attempt);
        return new Evidence(Finding.CONFIRMED, queried.confirmation().receiptId());
      }
    }, one, many);
  }

  private Destination destination(Binding binding, TargetDelivery delivery) {
    var status = delivery.status(binding);
    return new Destination(binding.targetId().value(), binding.bindingVersion().value(),
        new Lag(status.backlog().items(), status.backlog().bytes(), null), status.inFlight().items(),
        status.unknown(), status.confirmed());
  }

  private void run() throws Exception {
    var graph = new GraphRef("plant-a", "temperature", "8");
    var scope = new PointRunObservations.Scope("tenant", "org", "plant-a", "control");
    var source = source();
    var folder = Files.createTempDirectory(Path.of("target"), "stage-checkpoint-");
    try (var log = journal(1);
         var host = runs.stages().track(scope, graph, "replay", "v1", Set.of(), null)) {
      var checkpoint = RuntimeCheckpoint.load(folder, recovery.base(log).retain(folder));
      var delivery = new TargetDelivery(log, this, many, Map.of(left, route(left), right, route(right)));
      // 计时来自保存并重读的真实基点；调度耗时、投影位置和备份回执为受控输入。
      var stats = new PartitionScheduler.ServiceStats(1, 1000, 1000, 2000, 3000, 0);
      var compute = Compute.from(recovery.cut, null, stats.readyNanos(), stats.computeNanos(), stats.commitNanos());
      var timers = Timers.from(checkpoint.pendingActions(), 10000L, 14000L);
      var backup = new Backup(new BackupObservation(new BackupObservation.Query("worker", "plant-a", "pumps"),
          BackupObservation.State.ENABLED, 13000, 12500L), null);
      for (int round = 0; round < 2; round++) {
        if (round == 1) delivery.poll(right, TargetDelivery.Operation.LOOKUP).orElseThrow();
        var current = log.item(b.effectId()).attempts().get(0).delivery();
        var proof = lookup(original);
        var context = new Context(graph, "replay", "U01", "pumps", "mean", "t5", 0, 10000,
            round == 0 ? 13000 : current.confirmation().confirmedAtMillis());
        var window = new Window(context, Branch.COMPLETE, State.FINAL, null, 10000L, Commit.COMMITTED,
            List.of(StageProgress.attempt(frame, proof, a), StageProgress.attempt(frame, proof, current)));
        var projection = Projection.from(original, round == 0 ? start : original, checkpoint.at(), log.scanned());
        host.record(new StageProgress(window, source, compute, timers, projection,
            List.of(destination(left, delivery), destination(right, delivery)), backup));
      }
      var page = runs.stages().progress("viewer", "plant-a", "replay", 0, 16);
      assertEquals(2, page.items().size());
      assertEquals(Set.of(Signal.PROJECTION_LAG, Signal.DELIVERY_UNKNOWN, Signal.DELIVERY_LAG), page.items().get(0).signals());
      assertTrue(page.items().get(1).signals().isEmpty());
      assertEquals(1, log.item(b.effectId()).attempts().size());
      assertEquals(original, log.releaseThrough());
      Files.writeString(Path.of("target/stage-progress.json"), WorkerPreparationCodec.write(page));
    }
  }

  public static void main(String[] args) throws Exception { new StageObservationProbe().run(); }
}
