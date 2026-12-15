package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

/** 一个轮询器处理已登记的有限责任。外部查询占独立工作槽，超时与完成通道始终可取件。 */
public final class StrictAsyncDispatcher implements AutoCloseable {
  private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(StrictAsyncDispatcher.class);
  private final RunStartStore store;
  private final RunStartCoordinator coordinator;
  private final String actor;
  private final Semaphore capacity;
  private final ExecutorService calls;
  private final ScheduledExecutorService scheduler;

  public StrictAsyncDispatcher(RunStartStore store,RunStartCoordinator coordinator,String actor,int parallelism) {
    if (parallelism<1 || parallelism>16) throw new IllegalArgumentException("STRICT_ASYNC_PARALLELISM_RANGE");
    this.store=store;
    this.coordinator=coordinator;
    this.actor=new io.gewu.platform.contracts.Identity(actor).value();
    capacity=new Semaphore(parallelism);
    calls=Executors.newFixedThreadPool(parallelism,r->daemon(r,"strict-async-provider"));
    scheduler=Executors.newSingleThreadScheduledExecutor(r->daemon(r,"strict-async-progress"));
    scheduler.scheduleWithFixedDelay(this::poll,100,100,TimeUnit.MILLISECONDS);
  }

  private static Thread daemon(Runnable run,String name) {
    var t=new Thread(run,name);
    t.setDaemon(true);
    return t;
  }

  private void poll() {
    try {
      for (int n=0;n<8;n++) {
        var lease=store.claimStrict(actor);
        if (lease==null) return;
        boolean acquired=capacity.tryAcquire();
        try {
          var step=store.nextStrict(lease,acquired);
          if (step.attempt()!=null) {
            // 先持久保留 attempt，后离开调度线程。信号量只限定在途网络请求，完成投递不占此额度。
            calls.execute(()->{
              try { execute(lease,step); }
              finally { capacity.release(); }
            });
            acquired=false;
          } else execute(lease,step);
        } catch (RuntimeException failure) {
          store.deferStrict(lease);
        } finally {
          if (acquired) capacity.release();
        }
      }
    } catch (RuntimeException unavailable) {
      LOG.warn("STRICT_ASYNC_PROGRESS_RETRY");
    }
  }

  private void execute(StrictAsync.Lease lease,StrictAsync.Step step) {
    try {
      store.recordStrict(lease,step,coordinator.strictCandidate(step));
    } catch (RuntimeException unavailable) {
      // RPC 返回未知时原尝试和期限仍在数据库中。重新取件必须重新核验归属。
      store.deferStrict(lease);
    }
  }

  @Override public void close() {
    scheduler.shutdownNow();
    calls.shutdownNow();
  }
}
