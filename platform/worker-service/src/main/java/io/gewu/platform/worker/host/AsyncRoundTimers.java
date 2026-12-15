package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.ExecutionFrame.*;
import io.gewu.platform.plan.ExecutionRound.Timer;
import io.gewu.platform.sdk.TimerAccess;
import java.util.*;

/** 当前 DATA 轮的隔离工作集。来源序号确定注册代次，开始帧只携带最终的登记差异。 */
final class AsyncRoundTimers implements TimerAccess {
  private final Identity node;
  private final long generation;
  private final Map<String,Timer> original = new TreeMap<>();
  private final Map<String,Timer> current;
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();

  AsyncRoundTimers(Identity node,long generation,List<Timer> previous) {
    this.node=node;
    this.generation=generation;
    for (var timer : previous) {
      if (!node.equals(timer.nodeId())) throw new IllegalArgumentException("ASYNC_TIMER_NODE_MISMATCH");
      original.put(timer.timerName().value(),timer);
    }
    current=new TreeMap<>(original);
  }
  @Override public void register(Identity name,PublicValue.TimestampValue due,PublicValue payload) {
    if (current.size() >= 16 && !current.containsKey(name.value())) throw new IllegalStateException("ASYNC_TIMER_SLOT_LIMIT");
    current.put(name.value(),new Timer(node,name,generation,1,due,payload == null ? null : values.encodeTagged(payload)));
  }
  @Override public void cancel(Identity name) { current.remove(name.value()); }

  List<TimerChange> changes() {
    var changes = new ArrayList<TimerChange>();
    original.forEach((name,t) -> { if (!current.containsKey(name)) changes.add(new TimerChange(TimerAction.CANCEL,t)); });
    current.forEach((name,t) -> { if (!t.equals(original.get(name))) changes.add(new TimerChange(TimerAction.REGISTER,t)); });
    return List.copyOf(changes);
  }
}
