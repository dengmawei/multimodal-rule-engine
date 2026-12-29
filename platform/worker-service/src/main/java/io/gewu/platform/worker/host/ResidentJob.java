package io.gewu.platform.worker.host;

import io.gewu.platform.plan.SamplingChannel.*;
import io.gewu.platform.plan.SamplingValidity.Report;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** 一个命令的一代。只有计算线程可关账，停领与查询从不在命令锁内等待子线程。 */
final class ResidentJob {
  interface Factory { SamplingPump open() throws Exception; }

  private final ResidentPool.Group group;
  private final String trace;
  private final List<CompletableFuture<Void>> deliveries = new ArrayList<>();
  private final AtomicReference<Throwable> failure = new AtomicReference<>();
  private volatile boolean stop;
  private volatile boolean exited;
  private volatile boolean completing;
  private volatile Resident view;
  private SamplingPump.Checkpoint checkpoint;
  private volatile SamplingPump pump;
  private volatile boolean retrying;
  private Seal seal;

  void seal(Seal current) { seal = current; }

  private Report validity;

  synchronized ResidentReceipt receipt() {
    var row = read();
    return new ResidentReceipt(row, row.phase() == Phase.STOPPED || row.phase() == Phase.COMPLETED ? seal : null, validity);
  }

  ResidentJob(Start start, ResidentPool.Group group) {
    this.group = group;
    trace = trace(start);
    view = new Resident(start.digest(), start.segment().number(), Phase.STARTING, null,
        System.currentTimeMillis(), null, 0, List.of(), List.of(), null);
  }

  void launch(Factory factory) {
    try {
      group.submit(() -> run(factory));
    } catch (RuntimeException unavailable) {
      fail(unavailable);
      group.close();
      view = phase(view, Phase.FAILED);
      exited = true;
      throw unavailable;
    }
  }

  static String trace(Start start) {
    return "request=" + start.digest().value() + " generation=" + start.segment().number()
        + " sourcePartition=" + start.storage().sourcePartition();
  }

  String trace() { return trace; }

  synchronized void stop() { stop = true; }

  /** 与早到停领互斥，只有已发布的就绪快照可以作为供数依据。 */
  synchronized boolean ready(Resident row) {
    if (stop) return false;
    view = row;
    return true;
  }
  boolean stopping() { return stop; }
  void publish(Resident state) { publish(state, null); }

  synchronized void publish(Resident state, Report report) {
    view = state;
    validity = report;
  }

  Resident read() {
    if (exited) return view;
    var row = view;
    return stop && !completing ? phase(row, Phase.STOPPING) : row;
  }

  SamplingPump.Checkpoint stopped() {
    if (!exited || view.phase() != Phase.STOPPED || checkpoint == null)
      throw new IllegalStateException("CHANNEL_NOT_STOPPED");
    return checkpoint;
  }

  private Resident phase(Resident row, Phase next) {
    return new Resident(row.request(), row.generation(), next, row.readyAt(), System.currentTimeMillis(),
        row.nextOffset(), row.emptyPolls(), row.stages(), row.targets(), row.point());
  }

  private void fail(Throwable problem) {
    stop();
    if (failure.compareAndSet(null, problem)) {
      var frame = Arrays.stream(problem.getStackTrace()).filter(f -> f.getClassName().startsWith("io.gewu.platform."))
          .findFirst().map(StackTraceElement::toString).orElse("transport");
      org.slf4j.LoggerFactory.getLogger(getClass()).warn("RESIDENT_FAILED {} {} {}", trace,
          problem.getClass().getSimpleName(), frame);
    }
  }

  /** 等整组实际取得执行机会后才允许领取。任何一条失败都先停领，保留未决原件。 */
  void startTargets(List<Runnable> tasks, Runnable ready) throws InterruptedException {
    var entered = new CountDownLatch(tasks.size());
    var gate = new CountDownLatch(1);
    try {
      for (var task : tasks) {
        var done = new CompletableFuture<Void>();
        group.submit(() -> {
          try {
            entered.countDown();
            gate.await();
            if (!stop) task.run();
          } catch (Throwable error) {
            fail(error);
          } finally {
            done.complete(null);
          }
        });
        deliveries.add(done);
      }
      entered.await();
      ready.run();
    } catch (InterruptedException | RuntimeException error) {
      stop = true;
      throw error;
    } finally {
      gate.countDown();
    }
  }

  private void run(Factory factory) {
    boolean complete = false;
    try {
      pump = factory.open();
      complete = pump.serve(this);
      completing = complete;
    } catch (Throwable error) {
      fail(error);
    } finally {
      stop = true;
      deliveries.forEach(CompletableFuture::join);
      if (pump != null) {
        try {
          if (failure.get() == null) checkpoint = pump.freeze(complete);
          else pump.lastKnown();
        } catch (Throwable error) {
          fail(error);
        }
      }
      try { cleanup(); }
      catch (Throwable error) { fail(error); }

      view = phase(view, failure.get() == null ? complete ? Phase.COMPLETED : Phase.STOPPED : Phase.FAILED);
      exited = true;
    }
  }

  private void cleanup() throws Exception {
    if (pump != null) pump.close();
    pump = null;
    group.close();
  }

  /** 父槽回收只发停领信号。关日志失败保留预算和未关闭对象，后续回收重试。 */
  void release() throws Exception {
    stop();
    if (!exited || retrying) throw new IllegalStateException("WORKER_RUNTIME_DRAINING");
    if (pump != null) {
      // 父槽仍持账本锁，只安排重试，不在此线程关闭可能等待回调的日志。
      retrying = true;
      try {
        group.retryCleanup(() -> {
          try { cleanup(); }
          catch (Exception failed) { fail(failed); }
          finally { retrying = false; }
        });
      } catch (RuntimeException rejected) {
        retrying = false;
        throw rejected;
      }
      throw new IllegalStateException("WORKER_RUNTIME_DRAINING");
    }
  }
}
