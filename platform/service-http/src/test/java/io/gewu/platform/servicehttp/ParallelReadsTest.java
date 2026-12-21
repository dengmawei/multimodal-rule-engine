package io.gewu.platform.servicehttp;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ParallelReadsTest {
  private static void meet(CountDownLatch latch) {
    latch.countDown();
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  @Test void checksOverlapWithoutReusingAuthorityAndOriginalDenialWins() {
    try (var reads = new ParallelReads()) {
      var latch = new CountDownLatch(2);
      assertEquals("proof", reads.verified(() -> meet(latch), () -> {
        meet(latch);
        return "proof";
      }));
      var denied = new SecurityException();
      assertSame(denied, assertThrows(SecurityException.class, () -> reads.verified(
          () -> { throw denied; }, () -> { throw new IllegalStateException(); })));
      assertThrows(IllegalStateException.class, () -> reads.verified(
          () -> {}, () -> { throw new IllegalStateException(); }));
    }
  }

  @Test void checksAllReferencesOnceAndKeepsTheirOrderIncludingCallerFallback() {
    var reads = new ParallelReads();
    var ids = IntStream.range(0, 12).boxed().toList();
    var latch = new CountDownLatch(5);
    var finished = new AtomicInteger();
    try (reads) {
      assertEquals(ids, reads.map(ids, id -> {
        meet(latch);
        return id;
      }));
      var denied = new SecurityException();
      assertSame(denied, assertThrows(SecurityException.class, () -> reads.map(ids, id -> {
        finished.incrementAndGet();
        if (id == 1) throw denied;
        if (id == 2) throw new IllegalStateException();
        return id;
      })));
      assertEquals(ids.size(), finished.get());
    }
    assertThrows(RejectedExecutionException.class, () -> reads.map(List.of(1), id -> id));
  }
}
