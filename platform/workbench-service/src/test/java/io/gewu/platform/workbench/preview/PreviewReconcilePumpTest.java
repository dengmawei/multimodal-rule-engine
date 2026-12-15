package io.gewu.platform.workbench.preview;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.workbench.preview.config.PreviewReconcilePump;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PreviewReconcilePumpTest {
  @Test void failedTickDoesNotKillFutureCleanupAndCloseStopsScheduling() throws Exception {
    var count=new AtomicInteger(); var second=new CountDownLatch(1);
    var pump=new PreviewReconcilePump(()-> {
      if(count.incrementAndGet()==1) throw new IllegalStateException("private detail must not be logged");
      second.countDown();
    },Duration.ofMillis(100));
    try { pump.start(); assertTrue(second.await(3,TimeUnit.SECONDS)); }
    finally { pump.close(); }
    int stopped=count.get(); Thread.sleep(220); assertEquals(stopped,count.get());
    assertThrows(IllegalStateException.class,pump::start);
  }
}
