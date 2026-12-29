package io.gewu.platform.worker.commit;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.worker.commit.DeliveryJournal.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeRecoveryTest {
  private final RecoverySamples source = new RecoverySamples();
  private final List<Event> events = new ArrayList<>();
  private final Log log = new Log() {
    @Override public void fenceAndReplay(Consumer<Event> reader) { events.forEach(reader); }
    @Override public void append(Event event, Runnable recheck) {
      recheck.run();
      events.add(event);
    }
    @Override public void close() {}
  };
  private final DeliveryJournal delivery = new DeliveryJournal(source.start, 1, source, log);
  private final RuntimeCheckpoint base = source.base(delivery);

  RuntimeRecoveryTest() throws IOException {}

  private RuntimeRecovery replay(RuntimeCommit... frames) {
    return RuntimeRecovery.recover(base, delivery, source, reader -> List.of(frames).forEach(reader));
  }

  @Test void retainsPriorBaseAndBothActionDomains(@TempDir Path archive) throws IOException {
    var first = base.retain(archive);
    var restored = replay(source.input, source.timer).checkpoint();
    var second = restored.retain(archive);
    assertEquals(second, restored.retain(archive));
    assertEquals(base, RuntimeCheckpoint.load(archive, first));
    assertEquals(restored, RuntimeCheckpoint.load(archive, second));
    assertArrayEquals(source.timerState, restored.stateBytes());
    assertEquals(source.live.nextPositions(), restored.nextPositions());
    assertEquals(source.timer.pendingActions(), restored.pendingActions());

    restored.requireManaged(List.of(source.managed(source.timer.pendingActions())));
    assertThrows(IllegalStateException.class,
        () -> restored.requireManaged(List.of(source.managed(source.frame.pendingActions()))));
    assertFalse(restored.pendingActions().get(0).due(1, 19999L, 30000));
    assertTrue(restored.pendingActions().get(0).due(1, 20000L, 0));
    assertFalse(restored.pendingActions().get(1).due(1, null, 30000));
    assertTrue(restored.pendingActions().get(1).due(2, null, 30000));

    try (var files = Files.list(archive)) {
      var selected = files.filter(file -> file.toString().contains(second.digest().value().substring(7)))
          .findFirst().orElseThrow();
      Files.write(selected, base.bytes());
      assertThrows(IllegalStateException.class, () -> RuntimeCheckpoint.load(archive, second));
      Files.delete(selected);
      assertThrows(NoSuchFileException.class, () -> RuntimeCheckpoint.load(archive, second));
    }
    assertEquals(base, RuntimeCheckpoint.load(archive, first));
  }

  @Test void originalLookupBindsEpochAndDigestAndNeverRetries() {
    source.answer = Outcome.UNKNOWN;
    assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(IllegalStateException.class, this::replay).getMessage());
    assertEquals(source.head, source.queries.get(source.queries.size() - 1));
    source.answer = Outcome.NOT_COMMITTED;
    assertThrows(IllegalStateException.class, this::replay);

    var next = new Boundary(source.head.partition(), 8, 45, source.start.frameDigest());
    source.live = source.authority(9, next);
    var restored = replay(source.input, source.timer);
    assertEquals(Decision.RECHECK_FOR_RETRY, restored.original().orElseThrow().decide(next));
    assertEquals(source.head, restored.checkpoint().at());
    source.answer = Outcome.COMMITTED;
    assertThrows(IllegalStateException.class, this::replay);
    source.live = source.authority(9, new Boundary(source.head.partition(), 8, 44, next.frameDigest()));
    assertThrows(IllegalStateException.class, this::replay);
    source.live = source.authority(8, source.head);
    assertThrows(IllegalStateException.class, this::replay);
  }

  @Test void gapTruncationOrUncommittedBytesCannotAdvance() {
    assertEquals("PARTITION_REPLAY_GAP",
        assertThrows(IllegalStateException.class, () -> replay(source.timer)).getMessage());
    assertEquals("RECOVERY_HEAD_MISMATCH",
        assertThrows(IllegalStateException.class, () -> replay(source.input)).getMessage());
    assertThrows(IllegalStateException.class, () -> replay(source.input, source.input));
    source.timerState[0]++;
    assertEquals("RECOVERY_STATE_MISMATCH",
        assertThrows(IllegalStateException.class, () -> replay(source.input, source.timer)).getMessage());
    assertThrows(IllegalStateException.class,
        () -> RuntimeCheckpoint.capture(source.cut, source.frame, source.timerState, delivery));
  }

  @Test void rejectsUnknownVersionDifferentCodecAndChannelGap() {
    assertThrows(IllegalArgumentException.class, () -> new RuntimeCheckpoint("unknown", base.at(),
        base.positions(), base.stateFormat(), base.state(), base.pendingActions(), base.delivery()));
    var format = base.stateFormat();
    var other = new CodecRef(source.start.frameDigest(), format.declaration(), format.valueSchemaDigest());
    var authority = source.live;
    source.live = new Authority(source.head, 9, authority.permitId(), authority.nextPositions(), other, null);
    assertEquals("RECOVERY_BASE_MISMATCH", assertThrows(IllegalStateException.class, this::replay).getMessage());
    source.live = authority;

    var wrong = new RuntimeCommit(2, base.at(), 8, source.input.permitId(), 43,
        List.of(new Input(source.data, 8, 11, source.start.frameDigest())), format,
        source.input.stateDigest(), List.of(), List.of(), List.of());
    assertEquals("INPUT_GAP_OR_REPLAY", assertThrows(IllegalStateException.class, () -> replay(wrong)).getMessage());
  }

  @Test void changedAuthorityOrDeliveryDuringReplayInvalidatesCut() {
    assertThrows(IllegalStateException.class, () -> RuntimeRecovery.recover(base, delivery, source, reader -> {
      reader.accept(source.input);
      reader.accept(source.timer);
      source.live = source.authority(10, source.head);
    }));
    assertThrows(IllegalStateException.class, () -> RuntimeRecovery.recover(base, delivery, source, reader -> {
      reader.accept(source.input);
      reader.accept(source.timer);
      delivery.reconcile(source.queried);
    }));
  }

  @Test void rejectsAnotherPermitOrDifferentDeadlineInSameGeneration() {
    var original = source.frame.pendingActions().get(0);
    var changed = new Action(original.nodeId(), original.key(), original.slot(), original.domain(),
        original.dueMillis() + 1, original.generation());
    var replacement = new RuntimeCommit(2, base.at(), 8, source.input.permitId(), 43, List.of(),
        base.stateFormat(), source.input.stateDigest(), List.of(changed), List.of(), List.of());
    assertEquals("RECOVERY_ACTION_CONFLICT",
        assertThrows(IllegalStateException.class, () -> replay(replacement)).getMessage());

    var wrong = new RuntimeCommit(2, base.at(), 8, new Identity("different"), 43, List.of(),
        base.stateFormat(), source.input.stateDigest(), List.of(), List.of(), List.of());
    assertEquals("RECOVERY_PERMIT_CONFLICT",
        assertThrows(IllegalStateException.class, () -> replay(source.frame, wrong)).getMessage());
  }

  @Test void aConsistentReplayStillNeedsTheCurrentPermitWithinTheSameEpoch() {
    // 回放内部是同一许可的连续真帧，但控制侧给出的同代许可不匹配，不能发布恢复结果。
    source.live = source.authority(8, null);
    var pending = delivery.anchor();
    assertEquals("RECOVERY_PERMIT_CONFLICT", assertThrows(IllegalStateException.class,
        () -> replay(source.input, source.timer)).getMessage());
    assertEquals(pending, delivery.anchor());

    source.live = new Authority(source.head, 8, source.frame.permitId(), source.live.nextPositions(),
        source.frame.stateFormat(), null);
    assertEquals(source.head, replay(source.input, source.timer).checkpoint().at());
    source.live = source.authority(9, null);
    assertEquals(source.head, replay(source.input, source.timer).checkpoint().at());
  }

  @Test void checkpointCannotHideAConflictingPermitWhenThereIsNoReplayTail() {
    var wrong = source.authority(8, null);
    assertEquals("CHECKPOINT_SOURCE_MISMATCH", assertThrows(IllegalStateException.class,
        () -> RuntimeCheckpoint.capture(wrong, source.timer, source.timerState, delivery)).getMessage());

    source.live = source.authority(9, null);
    var inherited = RuntimeCheckpoint.capture(source.live, source.timer, source.timerState, delivery);
    assertEquals(inherited, RuntimeRecovery.recover(inherited, delivery, source, reader -> {}).checkpoint());
  }

  @Test void missingOrSubstitutedLastAttemptIsRejectedBeforeGrant() {
    int size = events.size();
    var last = events.remove(size - 1);
    assertEquals("DELIVERY_ANCHOR_MISSING", assertThrows(IllegalStateException.class,
        () -> new DeliveryJournal(source.start, 2, source, log, base.delivery())).getMessage());
    assertEquals(size - 1, events.size());

    // 相同事件数和扫描位置，末条换成后续批的待查登记，没有 B 的原尝试。
    var unknown = new Lookup(2, source.codec.reference(source.input), Outcome.UNKNOWN);
    events.add(new Event(last.format(), last.start(), last.sequence(), last.epoch(),
        Kind.SCAN, source.codec.write(unknown), null));
    assertEquals("DELIVERY_ANCHOR_MISMATCH", assertThrows(IllegalStateException.class,
        () -> new DeliveryJournal(source.start, 2, source, log, base.delivery())).getMessage());
    assertEquals(size, events.size());
  }
}
