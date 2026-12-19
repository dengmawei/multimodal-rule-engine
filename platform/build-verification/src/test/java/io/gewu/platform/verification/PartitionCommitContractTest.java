package io.gewu.platform.verification;

import static io.gewu.platform.verification.RecoverySamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.verification.GroupTemperatureReference.Step;
import java.util.List;
import org.junit.jupiter.api.Test;

class PartitionCommitContractTest {
  private final List<Step> normal = steps("normal");
  private final PartitionCommit first = frame(START, OWNER, normal.get(0));
  private final PartitionCommit second = frame(first.reference(), OWNER, normal.get(1));
  private final PartitionCommit third = frame(second.reference(), OWNER, normal.get(2));
  private final PartitionCommit fourth = frame(third.reference(), OWNER, normal.get(3));
  private final Boundary head = fourth.reference();

  @Test
  void workerCandidateAndControlProofReferToExactlyOneFrame() {
    var commit = exchange(third, PartitionCommit.class);
    var authority = exchange(new Authority(second.reference(), OWNER), Authority.class);
    commit.requireAppend(authority);
    assertEquals(3, commit.commitSeq());
    assertEquals(23, commit.reference().nextPosition());
    assertEquals(702, commit.input().trigger().offset());
    assertEquals(List.of(delivery(102, A, 0, "A=30")), commit.outbox());
    assertTrue(first.outbox().isEmpty());

    var unknown = exchange(new Lookup(commit.reference(), Outcome.UNKNOWN), Lookup.class);
    assertEquals(Action.PAUSE_AND_QUERY, third.resolve(unknown, authority, second.reference(), third.input()));
    var committed = exchange(new Lookup(commit.reference(), Outcome.COMMITTED), Lookup.class);
    assertEquals(Action.RESTORE_COMMITTED, third.resolve(committed, new Authority(head, null), null, null));
    assertThrows(IllegalArgumentException.class, () -> fourth.resolve(committed, authority, null, null));
  }

  @Test
  void onlyConclusiveAbsenceAndOriginalMaterialPermitRedo() {
    var before = second.reference();
    var authority = new Authority(before, OWNER);
    var excluded = exchange(new Lookup(third.reference(), Outcome.NOT_COMMITTED), Lookup.class);
    var input = third.input();

    assertEquals(Action.REDO_ORIGINAL, third.resolve(excluded, authority, before, input));
    var wrong = new Input(input.position(), input.nextPosition(), input.trigger(), digest("latest"));
    assertThrows(IllegalStateException.class, () -> third.resolve(excluded, authority, before, wrong));
    assertThrows(IllegalStateException.class, () -> third.resolve(excluded, authority, first.reference(), input));
    assertThrows(IllegalStateException.class, () ->
        third.resolve(excluded, new Authority(before, null), before, input));
    assertThrows(IllegalStateException.class, () ->
        third.resolve(excluded, new Authority(before, owner(GROUP, 8)), before, input));
    assertThrows(IllegalStateException.class, () ->
        third.resolve(excluded, new Authority(head, OWNER), before, input));
  }

  @Test
  void takeoverFencesDelayedAppendEvenWhenPreviousHeadIsUnchanged() {
    var current = owner(GROUP, 8);
    var authority = new Authority(second.reference(), current);
    var late = assertThrows(IllegalStateException.class, () -> third.requireAppend(authority));
    assertEquals("PARTITION_FENCED", late.getMessage());
    var wrongPermit = new Permit(GROUP, OWNER.ownerEpoch(), new Identity("other-permit"));
    assertThrows(IllegalStateException.class, () ->
        third.requireAppend(new Authority(second.reference(), wrongPermit)));

    var replacement = frame(second.reference(), current, normal.get(2));
    replacement.requireAppend(authority);
    assertNotEquals(third.reference(), replacement.reference());
    assertEquals(third.outbox(), replacement.outbox());
    assertThrows(IllegalArgumentException.class, () ->
        new Confirmation(third.reference(), replacement.reference()));
    assertThrows(IllegalStateException.class, () ->
        replacement.requireAppend(new Authority(replacement.reference(), current)));
  }

  @Test
  void pendingGroupDoesNotAdvanceOrBlockOtherStagesOrPartitions() {
    var pending = new Lookup(third.reference(), Outcome.UNKNOWN);
    var atGroup = new Authority(second.reference(), OWNER);
    assertEquals(Action.PAUSE_AND_QUERY, third.resolve(pending, atGroup, null, null));

    for (var other : List.of(partition("V3", "ingest", "p0"), partition("V3", "mean", "p1"),
        partition("V4", "mean", "p0"))) {
      var atOther = new Authority(start(other, 900), owner(other, 7));
      var independent = frame(atOther.head(), atOther.current(), normal.get(0));
      independent.requireAppend(atOther);
      assertEquals(901, independent.reference().nextPosition());
      assertEquals(22, atGroup.head().nextPosition());
      assertThrows(IllegalStateException.class, () -> third.requireAppend(atOther));
      assertThrows(IllegalArgumentException.class, () -> frame(atGroup.head(), atOther.current(), normal.get(2)));
    }
  }

  @Test
  void rejectsForksPositionGapsAndDuplicateResponsibilities() {
    var previous = second.reference();
    var fork = new Boundary(GROUP, previous.commitSeq(), previous.nextPosition(), digest("other-branch"));
    assertThrows(IllegalStateException.class, () -> third.requireAppend(new Authority(fork, OWNER)));
    assertThrows(IllegalArgumentException.class, () -> new PartitionCommit(PartitionCommit.FORMAT, OWNER,
        previous, 4, third.input(), third.deltaDigest(), third.outbox()));
    assertThrows(IllegalArgumentException.class, () -> new PartitionCommit(PartitionCommit.FORMAT, OWNER,
        previous, 3, fourth.input(), third.deltaDigest(), List.of()));
    assertThrows(IllegalArgumentException.class, () -> new PartitionCommit(PartitionCommit.FORMAT, OWNER,
        previous, 3, third.input(), third.deltaDigest(), fourth.outbox()));
    assertThrows(IllegalArgumentException.class, () -> new PartitionCommit(PartitionCommit.FORMAT, OWNER,
        previous, 3, third.input(), third.deltaDigest(),
        List.of(third.outbox().get(0), delivery(102, A, 0, "A=99"))));
  }

  @Test
  void redisFollowsOnlyTheProvenPrefixWithoutRecomputingOutputs() {
    var snapshot = delta(normal.get(0));
    var base = exchange(new Checkpoint(first.reference(), digest(snapshot)), Checkpoint.class);
    var proof = new Confirmation(first.reference(), head);
    var projection = base.load(proof, snapshot.getBytes(UTF_8));
    assertEquals(1, projection.appliedSeq());
    assertFalse(projection.caughtUp());
    assertThrows(IllegalArgumentException.class, () -> base.load(proof, null));
    assertThrows(IllegalArgumentException.class, () -> base.load(proof, delta(normal.get(3)).getBytes(UTF_8)));
    assertThrows(IllegalArgumentException.class, () -> base.load(new Confirmation(second.reference(), head),
        snapshot.getBytes(UTF_8)));

    // 第二帧已补，第三帧缺失。跳到第四帧或读取最新值冒充第三帧都不能推进。
    var afterTwo = projection.next(new Confirmation(second.reference(), head), second,
        delta(normal.get(1)).getBytes(UTF_8));
    var confirmThree = exchange(new Confirmation(third.reference(), head), Confirmation.class);
    var confirmFour = new Confirmation(head, head);
    byte[] latest = delta(normal.get(3)).getBytes(UTF_8);
    assertThrows(IllegalArgumentException.class, () -> afterTwo.next(confirmFour, fourth, latest));
    var missing = assertThrows(IllegalArgumentException.class, () -> afterTwo.next(confirmThree, third, null));
    assertEquals("PARTITION_DELTA_MISMATCH", missing.getMessage());
    assertThrows(IllegalArgumentException.class, () -> afterTwo.next(confirmThree, third, latest));
    assertEquals(second.reference(), afterTwo.applied());
    assertFalse(afterTwo.caughtUp());

    var afterThree = afterTwo.next(confirmThree, third, delta(normal.get(2)).getBytes(UTF_8));
    assertThrows(IllegalArgumentException.class, () ->
        afterThree.next(confirmThree, third, delta(normal.get(2)).getBytes(UTF_8)));
    var restored = afterThree.next(confirmFour, fourth, latest);
    assertTrue(restored.caughtUp());
    assertEquals(4, restored.appliedSeq());
    assertEquals(24, restored.applied().nextPosition());
  }
}
