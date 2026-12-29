package io.gewu.platform.worker.host;

import io.gewu.platform.plan.SamplingValidity.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.worker.commit.PartitionBatch.Attempt;
import io.gewu.platform.worker.commit.PartitionJournal.Decision;
import io.gewu.platform.worker.host.MemberValidity.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MemberValidityTest {
  private final Profile profile = new Profile("physical", "snapshot", "relation", "group", "join",
      Set.of("a", "b"), 15000);

  private State add(State state, long n, String member, long time) {
    return MemberValidity.apply(profile, state, n, time + 1, false,
        new Contribution(member, time, n * 2, "source", "version-" + n, true));
  }

  @Test void twoPreInputTicksAndOneExpiryAcrossReopen() {
    var first = MemberValidity.apply(profile, State.empty(), 1, 10, true, null);
    var second = MemberValidity.apply(profile, first, 2, 20, true, null);
    assertTrue(second.throughMs() > first.throughMs());
    assertTrue(second.active().isEmpty());
    var full = add(add(second, 3, "a", 120000), 4, "b", 120000);
    var expired = MemberValidity.apply(profile, full, 5, 135222, true, null);
    assertEquals(new Expiry(5, 135000, 135222, "UNKNOWN"), expired.lastExpiry());
    var recovered = WorkerPreparationCodec.read(WorkerPreparationCodec.write(expired).getBytes(UTF_8), State.class);
    assertEquals(1, MemberValidity.apply(profile, recovered, 6, 136000, true, null).expiries());
    assertThrows(IllegalStateException.class, () -> MemberValidity.apply(profile, recovered, 6, 3, true, null));
    assertThrows(IllegalStateException.class, () -> add(recovered, 6, "outside", 136000));
  }

  @Test void delayedReportsCannotReopenAClosedIntervalEvenAfterReplay() {
    var original = add(add(State.empty(), 1, "a", 1000), 2, "b", 1000);
    var closed = MemberValidity.apply(profile, original, 3, 31001, true, null);
    assertEquals(31000L, closed.throughMs());
    assertEquals(new Expiry(3, 16000, 31001, "UNKNOWN"), closed.lastExpiry());
    for (long sample : List.of(15000L, 16000L, 16001L)) {
      var next = closed;
      long seq = 4;
      for (var member : List.of("a", "b")) {
        var report = new Contribution(member, sample, seq, "original", "frame-" + seq, true);
        next = MemberValidity.apply(profile, next, seq++, 31001, false, report);
      }
      var restored = WorkerPreparationCodec.read(WorkerPreparationCodec.write(next).getBytes(UTF_8), State.class);
      assertEquals(31000L, restored.throughMs());
      assertEquals(sample > 16000 ? 2 : 0, restored.active().size());
      var clock = MemberValidity.apply(profile, restored, seq, 31002, true, null);
      assertEquals(sample > 16000 ? 2L : 1L, clock.expiries());
      assertEquals(sample > 16000 ? 31001L : 16000L, clock.lastExpiry().dueMs());
    }
  }

  @Test void onlyOriginalAttemptCanConfirm() {
    var partition = new Partition(new Identity("space"), new Identity("run"), new Identity("v1"),
        new Identity("channel-validity"), new Identity("p0"));
    var permit = new Permit(partition, 1, new Identity("grant"));
    var before = new Boundary(partition, 0, 0, PackageDigest.ofBytes(new byte[0]));
    var after = new Boundary(partition, 1, 0, PackageDigest.ofBytes(new byte[1]));
    var original = new Attempt(permit, before, new Identity("clock"), after);
    var other = new Attempt(permit, before, new Identity("other"), after);
    ResidentValidity.requireCommitted(original, new Decision(original, Outcome.COMMITTED));
    for (var bad : List.of(new Decision(other, Outcome.COMMITTED), new Decision(original, Outcome.UNKNOWN),
        new Decision(original, Outcome.NOT_COMMITTED)))
      assertThrows(IllegalStateException.class, () -> ResidentValidity.requireCommitted(original, bad));
  }

  @Test void sameInstantAndStaleTimerCannotClearReplacement() {
    var prior = add(add(State.empty(), 1, "a", 1000), 2, "b", 1000);
    var refreshed = add(add(prior, 3, "a", 16000), 4, "b", 16000);
    var clock = MemberValidity.apply(profile, refreshed, 5, 16001, true, null);
    assertEquals(0, clock.expiries());
    assertEquals(31000L, clock.due(profile.age()).longValue());
    assertEquals("version-3", clock.active().get(0).commitDigest());
    var gap = add(prior, 3, "b", 16001);
    assertEquals(1, gap.expiries());
    assertEquals(1, gap.active().size());
    assertEquals(2, profile.members().size());
    assertEquals(gap, MemberValidity.apply(profile, gap, 4, 16005, false, null));
    assertEquals(1, MemberValidity.apply(profile, gap, 5, 32000, true, null).expiries());
  }
}
