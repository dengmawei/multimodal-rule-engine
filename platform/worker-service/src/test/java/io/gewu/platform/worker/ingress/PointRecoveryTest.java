package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import io.gewu.platform.worker.ingress.PointRecovery.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointRecoveryTest {
  private final Identity space = new Identity("plant-a");
  private final Identity group = new Identity("G1");
  private final Partition key = new Partition(space, new Identity("run-g1"), new Identity("V3"),
      new Identity("mean"), group);
  private final Permit permit = new Permit(key, 1, new Identity("permit"));
  private final ReadScope scope = new ReadScope(space, Set.of(group));
  private final Path fixtures = Path.of("../build-verification/src/test/resources");
  private final List<String> samples = Files.readAllLines(fixtures.resolve("group-temperature/v1/readings.jsonl"));
  private final List<ResultDelivery.Target> targets = List.of(new ResultDelivery.Target(new Identity("A"), new Revision("7")));
  private final Map<Long, Candidate> frames = new HashMap<>();
  private final List<Boundary> chain = new ArrayList<>();
  private final PointRouter router;
  private final PointRecovery recovery;
  private final Image initial;
  private boolean fenced;
  private final PartitionHistory history = new PartitionHistory() {
    public Boundary head() { return chain.get(3); }
    public Confirmation confirm(Boundary at) {
      if (fenced) throw new IllegalStateException("PARTITION_FENCED");
      if (!chain.get((int) at.commitSeq()).equals(at)) throw new IllegalStateException();
      return new Confirmation(at, head());
    }
    public Candidate committed(long seq) { return frames.get(seq); }
    public Authority resume(Boundary at) {
      assertEquals(head(), at);
      return new Authority(at, permit);
    }
  };

  private static class Memory implements Store {
    byte[] bytes;
    List<Long> writes = new ArrayList<>();
    public byte[] read(Partition p) { return bytes; }
    public void replace(Partition p, byte[] expected, byte[] next) {
      assertArrayEquals(bytes, expected);
      bytes = next;
      writes.add(image().checkpoint().at().commitSeq());
    }
    Image image() { return WorkerPreparationCodec.read(bytes, Image.class); }
  }

  private final Memory store = new Memory();

  PointRecoveryTest() throws Exception {
    var snapshot = Files.readString(fixtures.resolve("point-contracts/v1/snapshot-1.json"));
    var ref = new SnapshotRef(space, group, new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    var plan = List.of(new PointRouter.Selection(snapshot, ref, 15_000));
    router = new PointRouter(plan, scope);
    recovery = new PointRecovery(router, key, store);
    chain.add(new Boundary(key, 0, 20, router.planDigest()));
    initial = recovery.initial(chain.get(0));
    var original = new PointRouter(plan, scope);
    for (int i = 0; i < 4; i++) {
      var step = original.accept(scope, 0, 700 + i, samples.get(i));
      var batch = new PointHandoff.BatchId(key.runScope(), original.planDigest(), step.source());
      var candidate = PointCommit.freeze(key, 20 + i, samples.get(i).getBytes(UTF_8), batch, step, targets)
          .prepare(permit, chain.get(i));
      frames.put(i + 1L, candidate);
      chain.add(candidate.frame().reference());
    }
  }

  @Test void partialReplayStopsAtHoleAndRetainsLastAtomicState() {
    var second = frames.remove(2L);
    var paused = assertThrows(PartitionHistory.Paused.class, () -> recovery.restore(history, initial));
    assertEquals(new PartitionHistory.Pause(key, 2, 2, "PARTITION_REPLAY_GAP"), paused.detail());
    assertEquals(chain.get(1), store.image().checkpoint().at());
    assertEquals(List.of(0L, 1L), store.writes);

    frames.put(2L, second);
    var ready = recovery.restore(history, initial);
    assertEquals(List.of(2L, 3L), ready.replayed());
    assertEquals(List.of(0L, 1L, 2L, 3L), store.writes);
    assertEquals(frames.get(4L), ready.prepare(scope, 0, 703, samples.get(3), targets));
    assertThrows(IllegalStateException.class, () -> ready.prepare(scope, 0, 702, samples.get(2), targets));
    assertTrue(recovery.restore(history, initial).replayed().isEmpty());
    assertEquals(4, store.writes.size());
  }

  @Test void missingOrUnauthenticatedBaseCannotClearTheMirror() {
    var ok = recovery.restore(history, initial).image();
    var previous = store.bytes;
    assertThrows(PartitionHistory.Paused.class, () -> recovery.restore(history, null));
    assertThrows(PartitionHistory.Paused.class, () -> recovery.restore(history, new Image(ok.checkpoint(), initial.snapshot())));
    assertSame(previous, store.bytes);
  }

  @Test void recomputedDigestCannotMakeAnAlteredRedisReadingAuthoritative() {
    var ok = recovery.restore(history, initial).image();
    var altered = WorkerPreparationCodec.read(WorkerPreparationCodec.write(ok.snapshot())
        .replace("40.0", "41.0").getBytes(UTF_8), Snapshot.class);
    assertNotEquals(ok.snapshot(), altered);
    var forged = new Image(new Checkpoint(chain.get(3),
        PackageDigest.ofBytes(WorkerPreparationCodec.write(altered).getBytes(UTF_8))), altered);
    store.bytes = WorkerPreparationCodec.write(forged).getBytes(UTF_8);
    assertEquals(ok, recovery.restore(history, initial).image());
    assertEquals(ok, store.image());
  }

  @Test void unrecognizedFormatPlanOrSequenceCannotBootstrapAGroup() {
    var saved = initial.snapshot();
    var wrongPlan = PackageDigest.ofBytes("other".getBytes(UTF_8));
    for (var snapshot : List.of(
        new Snapshot("unsupported", saved.plan(), saved.state(), Map.of()),
        new Snapshot(saved.format(), wrongPlan, saved.state(), Map.of()),
        new Snapshot(saved.format(), saved.plan(), new PointGroup.State(1, List.of()), Map.of()))) {
      var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(snapshot).getBytes(UTF_8));
      var bad = new Image(new Checkpoint(chain.get(0), digest), snapshot);
      assertThrows(PartitionHistory.Paused.class, () -> recovery.restore(history, bad));
    }
    assertNull(store.bytes);
  }

  @Test void unknownRedisWriteResultMustBeReadBackBeforeContinuing() {
    var unstable = new Memory() {
      @Override public void replace(Partition key, byte[] expected, byte[] next) {
        super.replace(key, expected, next);
        if (image().checkpoint().at().commitSeq() == 2) throw new IllegalStateException("REPLY_LOST");
      }
    };
    var first = new PointRecovery(router, key, unstable);
    assertThrows(IllegalStateException.class, () -> first.restore(history, initial));
    assertEquals(chain.get(2), unstable.image().checkpoint().at());
    var next = new PointRecovery(router, key, unstable).restore(history, initial);
    assertEquals(List.of(3L), next.replayed());
    assertEquals(List.of(0L, 1L, 2L, 3L), unstable.writes);
  }

  @Test void malformedCommittedDeltaStopsBeforeReplacingLastGoodState() {
    var original = frames.get(2L).update();
    var bad = new PartitionUpdate(original.input(), original.source(),
        PartitionUpdate.encode("{}".getBytes(UTF_8)), original.outputs()).prepare(permit, chain.get(1));
    frames.put(2L, bad);
    chain.set(2, bad.frame().reference());
    var failure = assertThrows(PartitionHistory.Paused.class, () -> recovery.restore(history, initial));
    assertEquals(new PartitionHistory.Pause(key, 2, 2, "POINT_DELTA_MISMATCH"), failure.detail());
    assertEquals(chain.get(1), store.image().checkpoint().at());
  }

  @Test void takeoverDuringMirrorReadCannotRollBackTheNewOwnersState() {
    var mirror = new Memory() {
      @Override public byte[] read(Partition p) {
        fenced = true;
        return bytes;
      }
    };
    // 新持有者已推进至第 4 帧。旧恢复会话只认识第 3 帧，不能用原检查点覆盖新镜像。
    var ahead = new Image(new Checkpoint(chain.get(4), initial.checkpoint().snapshotDigest()), initial.snapshot());
    var observed = WorkerPreparationCodec.write(ahead).getBytes(UTF_8);
    mirror.bytes = observed;
    var stale = new PointRecovery(router, key, mirror);
    assertThrows(IllegalStateException.class, () -> stale.restore(history, initial));
    assertSame(observed, mirror.bytes);
    assertTrue(mirror.writes.isEmpty());
  }
}
