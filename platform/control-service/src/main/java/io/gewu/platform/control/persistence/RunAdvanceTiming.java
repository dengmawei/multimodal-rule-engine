package io.gewu.platform.control.persistence;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** 按需记录运行锁路径的时间边界。事件只包含静态动作名、耗时和结果标记。 */
@Name("io.gewu.RunAdvance")
@Label("Run transaction timing")
@Category({"GeWu", "Control persistence"})
@Enabled(false)
@StackTrace(false)
final class RunAdvanceTiming extends Event {
  private static final EventType TYPE = EventType.getEventType(RunAdvanceTiming.class);

  String operation;
  boolean newTransaction;
  boolean lockReadCompleted;
  boolean rowFound;
  boolean returnedNormally;
  @Timespan(Timespan.NANOSECONDS) long lockingReadNanos;
  @Timespan(Timespan.NANOSECONDS) long bodyNanos;
  @Timespan(Timespan.NANOSECONDS) long completionNanos;

  private transient long lockStarted;
  private transient long lockReturned;
  private transient long bodyReturned;

  static RunAdvanceTiming start(String operation) {
    if (!TYPE.isEnabled()) return null;

    var event = new RunAdvanceTiming();
    event.operation = operation;
    event.begin();
    return event;
  }

  void beforeLock(boolean newTransaction) {
    this.newTransaction = newTransaction;
    lockStarted = System.nanoTime();
  }

  void afterLock(boolean rowFound) {
    lockReturned = System.nanoTime();
    lockingReadNanos = lockReturned - lockStarted;
    lockReadCompleted = true;
    this.rowFound = rowFound;
  }

  void afterBody() {
    bodyReturned = System.nanoTime();
    bodyNanos = bodyReturned - lockReturned;
  }

  void finish() {
    long finished = System.nanoTime();
    if (bodyReturned != 0 && newTransaction) {
      completionNanos = finished - bodyReturned;
    }
    if (!lockReadCompleted && lockStarted != 0) {
      lockingReadNanos = finished - lockStarted;
    }
    commit();
  }
}
