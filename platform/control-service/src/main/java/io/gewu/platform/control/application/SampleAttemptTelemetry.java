package io.gewu.platform.control.application;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** 受控样本的普通遥测。窗口及队列有独立上界，采集和日志派发与权威业务事务分离。 */
public final class SampleAttemptTelemetry {
  private static final int WINDOW_LIMIT=256;
  private static final int MAX_DRAIN=32;
  private static final long WINDOW_IDLE_NANOS=Duration.ofMinutes(15).toNanos();

  public enum Kind { INGRESS_REQUEST, WORKER_ROUND_REQUEST }
  public enum Availability { DISABLED, NO_WINDOW, PROCESS_LOCAL_SAMPLE }
  public record Attempt(String operationId,String windowId,Kind kind) {}
  public record Counts(long observed,long dispatched,long dropped) {
    Counts observe(boolean droppedNow) { return new Counts(observed+1,dispatched,dropped+(droppedNow ? 1 : 0)); }
    Counts settle(boolean succeeded) {
      return succeeded ? new Counts(observed,dispatched+1,dropped) : new Counts(observed,dispatched,dropped+1);
    }
  }
  public record Observation(Availability availability,String windowId,Counts ingressRequests,Counts workerRounds) {
    static Observation disabled() { return new Observation(Availability.DISABLED,null,null,null); }
  }

  private final Semaphore slots;
  private final Semaphore windowSlots=new Semaphore(WINDOW_LIMIT);
  private final ConcurrentLinkedQueue<Entry> queue=new ConcurrentLinkedQueue<>();
  private final ConcurrentHashMap<String,Window> windows=new ConcurrentHashMap<>();

  public SampleAttemptTelemetry(int capacity) {
    if (capacity<1 || capacity>4096) throw new IllegalArgumentException("SAMPLE_ATTEMPT_QUEUE_CAPACITY");
    slots=new Semaphore(capacity);
  }

  public void record(String operationId,Kind kind) {
    var window=window(operationId);
    if (window==null) return;
    window.lastActivity=System.nanoTime();
    var counts=window.counts(kind);
    // 普通遥测从不等待队列腾出空间，也不在业务线程调用出口。
    boolean accepted=slots.tryAcquire();
    counts.updateAndGet(before->before.observe(!accepted));
    if (accepted) queue.add(new Entry(new Attempt(operationId,window.id,kind),counts));
  }

  public Observation read(String operationId) {
    var window=windows.get(operationId);
    if (window==null) return new Observation(Availability.NO_WINDOW,null,null,null);
    return new Observation(Availability.PROCESS_LOCAL_SAMPLE,window.id,window.ingress.get(),window.worker.get());
  }

  /** 由独立派发线程调用。派发异常计入丢样，普通遥测没有写回或重试业务责任。 */
  public void drain(Consumer<Attempt> sink) {
    long now=System.nanoTime();
    windows.forEach((operation,window)->{
      if (now-window.lastActivity>=WINDOW_IDLE_NANOS && windows.remove(operation,window)) windowSlots.release();
    });
    for (int index=0;index<MAX_DRAIN && !Thread.currentThread().isInterrupted();index++) {
      var entry=queue.poll();
      if (entry==null) break;
      slots.release();
      boolean succeeded=false;
      try {
        sink.accept(entry.attempt);
        succeeded=true;
      } catch (RuntimeException unavailable) {
        // 出口失败只影响本标记，后续标记仍有机会派发。
      }
      boolean dispatched=succeeded;
      entry.counts.updateAndGet(before->before.settle(dispatched));
    }
  }

  private Window window(String operationId) {
    var current=windows.get(operationId);
    if (current!=null || !windowSlots.tryAcquire()) return current;
    var random=ThreadLocalRandom.current();
    var created=new Window(new UUID(random.nextLong(),random.nextLong()).toString());
    var raced=windows.putIfAbsent(operationId,created);
    if (raced==null) return created;
    windowSlots.release();
    return raced;
  }

  private record Entry(Attempt attempt,AtomicReference<Counts> counts) {}

  private static final class Window {
    private final String id;
    private final AtomicReference<Counts> ingress=new AtomicReference<>(new Counts(0,0,0));
    private final AtomicReference<Counts> worker=new AtomicReference<>(new Counts(0,0,0));
    private volatile long lastActivity=System.nanoTime();

    private Window(String id) { this.id=id; }
    private AtomicReference<Counts> counts(Kind kind) { return kind==Kind.INGRESS_REQUEST ? ingress : worker; }
  }
}
