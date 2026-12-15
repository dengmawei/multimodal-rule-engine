package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.StageExchange;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StageExchangeTest {
  private static final String DIGEST = PackageDigest.ofBytes("original".getBytes(StandardCharsets.UTF_8)).value();

  @Test
  void settlementDoesNotAdvanceBeyondTheAcceptedPrefixOrSkipItsHead() {
    var lane = StageExchange.Lane.initial("run-1", "exchange-1");
    var first = lane.admit(null);
    var second = first.admit(100L);
    assertEquals(2, second.admitted());
    assertEquals(0, second.settled());
    assertEquals(100L, second.admittedWatermark());
    assertNull(second.settledWatermark());
    assertThrows(RunStartException.class, () -> second.settle(2, 100L));
    assertEquals(100L, second.settle(1, null).settle(2, 100L).settledWatermark());
    assertThrows(RunStartException.class, () -> second.admit(99L));
  }

  @Test
  void storesAllNewRevisionsAndRejectsConflictingRevisionReuse() {
    var first = new StageExchange.RevisionHead("run-1", "exchange-1", "G1", 7, DIGEST);
    assertFalse(first.admits(7, DIGEST));
    assertTrue(first.admits(8, DIGEST));
    assertEquals("STAGE_EXCHANGE_REVISION_GAP",
        assertThrows(RunStartException.class, () -> first.admits(9, DIGEST)).code());
    assertThrows(RunStartException.class, () -> first.admits(6, DIGEST));
    assertThrows(RunStartException.class, () -> first.admits(7, "different"));
  }

  @Test
  void defaultLifetimeCapacityRemainsExhaustedAfterEveryPositionIsSettled() {
    var lane = StageExchange.Lane.initial("run-1", "exchange-1");
    for (int position = 1; position <= StageExchange.MAX_RETAINED_RECORDS; position++) {
      lane = lane.admit(null).settle(position, null);
    }
    var reloaded = new StageExchange.Lane(lane.operationId(), lane.exchangeId(), lane.admitted(), lane.settled(),
        lane.admittedWatermark(), lane.settledWatermark());
    assertEquals(4096, reloaded.admitted());
    assertEquals(reloaded.admitted(), reloaded.settled());
    assertEquals("STAGE_EXCHANGE_RETENTION_QUOTA", assertThrows(RunStartException.class, () -> reloaded.admit(null)).code());
  }
}
