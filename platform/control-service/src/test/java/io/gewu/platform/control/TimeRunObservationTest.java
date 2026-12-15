package io.gewu.platform.control;

import io.gewu.platform.control.domain.TimeRunObservation;
import io.gewu.platform.control.domain.TimeRunObservation.Wait;
import io.gewu.platform.control.domain.InputProgress.ContinuousPolicy;
import io.gewu.platform.control.domain.InputProgress.Cursor;
import io.gewu.platform.control.domain.InputProgress.Mode;
import io.gewu.platform.control.domain.InputProgress.RetentionLane;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimeRunObservationTest {
  @Test
  void distinguishesSourceProgressRecoveryAndReadyButUncapturedEffects() {
    assertEquals(Wait.SOURCE_WATERMARK, waiting(true, 0, true, 0L, 0, 4));
    assertEquals(Wait.RECOVERY_CONFIRMATION, waiting(true, 1, true, 1L, 0, 4));
    assertEquals(Wait.CAPTURE, waiting(true, 0, false, 2L, 1, 4));
    assertEquals(Wait.CAPTURE_QUOTA, waiting(true, 0, false, 2L, 1, 1));
    assertEquals(Wait.DETAIL_UNAVAILABLE, waiting(false, 0, false, null, 1, 4));
  }

  @Test
  void distinguishesSettledResultsWithOldWorkerReleaseUnproven() {
    assertEquals(Wait.RELEASE_UNPROVEN, TimeRunObservation.waitFor("FINISHED_HELD", "CLOSED", true, false,
        0, false, false, 4L, 4, 20));
  }

  @Test
  void continuousBacklogUsesLifetimeCountsAndCurrentCapacityIndependently() {
    assertEquals(Wait.CAPTURE, TimeRunObservation.waitFor("PREPARED", "RUNNING", true, false,
        0, false, false, 130L, 129L, false));
    assertEquals(Wait.CAPTURE_QUOTA, TimeRunObservation.waitFor("PREPARED", "RUNNING", true, false,
        0, false, false, 130L, 129L, true));
  }

  @Test
  void sourceRetentionUsesTheProtectedPrefixAndReportsTheAdmissionLimitSeparately() {
    var policy = new ContinuousPolicy(16, 17);
    var cursor = new Cursor("op", "lane", "p0", 1, 17, 17, null, Mode.ACTIVE, 17, 17, null, Mode.ACTIVE);
    var initial = RetentionLane.initial("op", "lane");
    var full = TimeRunObservation.sourceRetention(policy, List.of(cursor), List.of(initial));
    assertEquals(17, full.retained());
    assertEquals(17, full.capacity());
    assertTrue(full.backpressured());
    assertEquals("TIME_INPUT_RETENTION_QUOTA", full.reason());

    var released = new RetentionLane("op", "lane", 16, initial.releasedPrefix(), initial.admittedPrefix());
    var reopened = TimeRunObservation.sourceRetention(policy, List.of(cursor), List.of(released));
    assertEquals(1, reopened.retained());
    assertFalse(reopened.backpressured());
    assertNull(reopened.reason());
    assertNull(TimeRunObservation.sourceRetention(policy, List.of(cursor), List.of()));
  }

  private static Wait waiting(boolean missingWatermark, long unconfirmed, boolean openWindow,
      Long committed, int captured, int capacity) {
    return TimeRunObservation.waitFor("PREPARED", "RUNNING", true, missingWatermark,
        unconfirmed, false, openWindow, committed, captured, capacity);
  }
}
