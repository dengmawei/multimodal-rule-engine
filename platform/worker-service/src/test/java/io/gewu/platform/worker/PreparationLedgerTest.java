package io.gewu.platform.worker;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.application.PreparationLedger;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PreparationLedgerTest {
  private final IdentityProof identity = new IdentityProof("worker-a","session-a",PackageDigest.ofBytes(new byte[]{1}).value());
  private final String fingerprint = PackageDigest.ofBytes(new byte[]{2}).value();

  @Test void acceptedCommandRepeatsWithoutOpeningTwiceAndClosePreventsLatePreparation() throws Exception {
    var opened = new AtomicInteger();
    var closed = new AtomicInteger();
    try (var ledger = new PreparationLedger(identity,16)) {
      assertEquals(16, ledger.availableSlots());
      var first = ledger.prepare("command-a","session-a","run-a",fingerprint,() -> {
        opened.incrementAndGet();
        return closed::incrementAndGet;
      });
      assertEquals(Receipt.OPERATORS_PREPARED,first.state());
      assertEquals(first,ledger.prepare("command-a","session-a","run-a",fingerprint,() -> fail("must not reopen")));
      assertEquals(1,opened.get());
      assertEquals(15, ledger.availableSlots());
      assertEquals(Receipt.CLOSED,ledger.close("command-a","session-a","run-a",fingerprint).state());
      assertEquals(1,closed.get());
      // 关闭回执仍需去重，不能把它占用的槽位算作可用。
      assertEquals(15, ledger.availableSlots());
      assertEquals(Receipt.CLOSED,ledger.prepare("command-a","session-a","run-a",fingerprint,() -> fail("closed command")).state());
      assertThrows(IllegalStateException.class,()->ledger.prepare("command-a","session-new","run-a",fingerprint,() -> fail("stale target")));
      assertThrows(IllegalStateException.class,()->ledger.prepare("command-a","session-a","run-other",fingerprint,() -> fail("changed run")));
    }
  }

  @Test void partialPreparationRetainsCleanupAndCanOnlyCloseOriginalCommand() throws Exception {
    var attempts = new AtomicInteger();
    try (var ledger = new PreparationLedger(identity,16)) {
      assertThrows(PreparationLedger.Unreleased.class,() -> ledger.prepare("cmd","session-a","run-a",fingerprint,() -> {
        throw new PreparationLedger.Unreleased(() -> {
          if (attempts.incrementAndGet()==1) throw new java.io.IOException("still held");
        },new java.io.IOException("failed prepare"));
      }));
      assertEquals(Receipt.CLOSING,ledger.find("cmd","session-a").state());
      assertThrows(java.io.IOException.class,() -> ledger.close("cmd","session-a","run-a",fingerprint));
      assertEquals(Receipt.CLOSING,ledger.prepare("cmd","session-a","run-a",fingerprint,() -> fail("cleanup pending")).state());
      assertEquals(Receipt.CLOSED,ledger.close("cmd","session-a","run-a",fingerprint).state());
      assertEquals(2,attempts.get());
      assertEquals(Receipt.CLOSED,ledger.close("late","session-a","run-a",fingerprint).state());
      assertEquals(Receipt.CLOSED,ledger.prepare("late","session-a","run-a",fingerprint,() -> fail("late prepare")).state());
    }
  }
}
