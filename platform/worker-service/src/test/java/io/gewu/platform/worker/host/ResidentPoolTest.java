package io.gewu.platform.worker.host;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.SamplingChannel.*;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class ResidentPoolTest {
  private Start start(long generation) {
    var start = mock(Start.class, RETURNS_DEEP_STUBS);
    when(start.digest()).thenReturn(PackageDigest.ofBytes(new byte[]{(byte) generation}));
    when(start.segment().number()).thenReturn(generation);
    return start;
  }

  @Test void startAndReopenRejectionsRemainReadableWhenCapacityReturns() throws Exception {
    try (var pool = new ResidentPool(3)) {
      for (long original : List.of(1L, 2L)) {
        var command = pool.new Admission();
        var request = start(original);
        try (var other = pool.reserve(1)) {
          assertEquals("WORKER_RUNTIME_CAPACITY", assertThrows(IllegalStateException.class,
              () -> command.accept(request, 2)).getMessage());
        }
        assertEquals("WORKER_RUNTIME_CAPACITY", assertThrows(IllegalStateException.class,
            () -> command.check(request)).getMessage());
        assertEquals("WORKER_RUNTIME_CAPACITY", assertThrows(IllegalStateException.class,
            () -> command.accept(request, 2)).getMessage());
        assertEquals("CHANNEL_GENERATION_CONFLICT", assertThrows(IllegalStateException.class,
            () -> command.check(start(original + 1))).getMessage());
        pool.reserve(2).close();
      }
    }
  }

  @Test void earlyStopCannotPublishReadyOrReleaseWhileStarting() throws Exception {
    try (var pool = new ResidentPool(2)) {
      var entered = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      var request = start(1);
      var job = new ResidentJob(request, pool.reserve(1));
      job.launch(() -> {
        entered.countDown();
        resume.await();
        throw new IllegalStateException("RESTORE_FAILED");
      });
      try {
        assertTrue(entered.await(2, SECONDS));
        assertThrows(IllegalStateException.class, job::release);
        assertEquals(Phase.STOPPING, job.read().phase());
        assertFalse(job.ready(new Resident(request.digest(), 1, Phase.READY, 1L, 2, 0L, 0,
            List.of(), List.of(), null)));
        assertNull(job.read().readyAt());
        assertThrows(IllegalStateException.class, () -> pool.reserve(1));
      } finally {
        resume.countDown();
      }
      pool.close();
      assertEquals(Phase.FAILED, job.read().phase());
      assertNull(job.read().readyAt());
      assertThrows(IllegalStateException.class, job::stopped);
      job.release();
    }
  }

  @Test void failedLogCloseHoldsTheSlotUntilAsynchronousRetry() throws Exception {
    try (var pool = new ResidentPool(2)) {
      var pump = mock(SamplingPump.class);
      var closed = new CountDownLatch(1);
      doThrow(new IllegalStateException("CLOSE_FAILED")).doAnswer(call -> {
        closed.countDown();
        return null;
      }).when(pump).close();
      var job = new ResidentJob(start(1), pool.reserve(1));
      job.launch(() -> pump);
      long until = System.nanoTime() + SECONDS.toNanos(3);
      while (job.read().phase() != Phase.FAILED && System.nanoTime() < until) Thread.sleep(5);
      assertEquals(Phase.FAILED, job.read().phase());
      assertThrows(IllegalStateException.class, () -> pool.reserve(1));
      assertThrows(IllegalStateException.class, job::release);
      assertTrue(closed.await(2, SECONDS));
      until = System.nanoTime() + SECONDS.toNanos(3);
      while (true) {
        try { job.release(); break; }
        catch (IllegalStateException pending) {
          if (System.nanoTime() >= until) throw pending;
          Thread.sleep(5);
        }
      }
      pool.reserve(1).close();
      verify(pump, times(2)).close();
    }
  }

  @Test void disabledAndInsufficientGroupsNeverLeavePartialReservations() throws Exception {
    try (var disabled = new ResidentPool(0); var pool = new ResidentPool(3)) {
      assertThrows(IllegalStateException.class, () -> disabled.reserve(1));
      assertThrows(IllegalStateException.class, () -> pool.reserve(3));
      var slow = new CountDownLatch(1);
      try (var group = pool.reserve(2)) {
        var started = new CountDownLatch(1);
        var pending = group.submit(() -> {
          started.countDown();
          try { slow.await(); }
          catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        });
        try {
          assertTrue(started.await(2, SECONDS));
          group.submit(() -> {}).get(2, SECONDS);
          group.submit(() -> {}).get(2, SECONDS);
          assertFalse(pending.isDone());
          assertThrows(IllegalStateException.class, () -> pool.reserve(1));
          assertThrows(IllegalStateException.class, () -> group.submit(() -> {}));
        } finally {
          slow.countDown();
          pending.get(2, SECONDS);
        }
      }
      pool.reserve(2).close();
    }
  }
}
