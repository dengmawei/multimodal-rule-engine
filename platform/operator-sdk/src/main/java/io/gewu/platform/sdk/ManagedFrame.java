package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.contracts.RuntimeWindow.Domain;
import java.util.*;

/**
 * 单节点单键的不可变工作集。宿主按 Owner 取回已验证版本，回调成功只返回候选，
 * 与输入位置、进度、输出一起提交后才能替代原件。写者、物理分区和线程不参与寻址。
 */
public record ManagedFrame(
    Owner owner, Map<Cell, PublicValue> states, Map<Slot, Registration> timers, long lastGeneration) {
  public record Owner(Identity spaceId, Identity runScope, Identity stageId, Identity nodeId, BusinessKey key) {
    public Owner { List.of(spaceId, runScope, stageId, nodeId, key); }
  }

  public record Cell(StateDescriptor descriptor, PublicValue namespace) {
    public Cell {
      Objects.requireNonNull(descriptor);
      if (namespace != null && descriptor.namespaceSchema() == null)
        throw new IllegalArgumentException("MANAGED_NAMESPACE_UNAVAILABLE");
    }
  }

  public record Slot(Identity name, Domain domain) {
    public Slot { List.of(name, domain); }
  }

  public record Registration(Action action, PublicValue payload) {
    public Registration { Objects.requireNonNull(action); }
  }

  public ManagedFrame {
    Objects.requireNonNull(owner);
    states = Map.copyOf(states);
    timers = Map.copyOf(timers);
    var windows = new HashMap<StateDescriptor,Integer>();
    for (var entry : states.entrySet()) {
      var cell = entry.getKey();
      var state = cell.descriptor();
      if (!owner.nodeId().equals(state.nodeId()) || state.namespaceSchema() != null && cell.namespace() == null)
        throw new IllegalArgumentException("MANAGED_STATE_MISMATCH");
      if (cell.namespace() != null && windows.merge(state, 1, Integer::sum) > ManagedProfile.MAX_WINDOWS)
        throw new IllegalArgumentException("MANAGED_WINDOW_LIMIT");
      if (state.kind() == StateDescriptor.Kind.MAP && (!(entry.getValue() instanceof PublicValue.ListValue list)
          || list.values().size() > state.resourceLimit().maximumEntries()))
        throw new IllegalArgumentException("MANAGED_MAP_LIMIT");
    }
    if (lastGeneration < 0 || timers.size() > ManagedProfile.MAX_TIMERS)
      throw new IllegalArgumentException("MANAGED_TIMER_LIMIT");
    for (var entry : timers.entrySet()) {
      var action = entry.getValue().action();
      if (!owner.nodeId().equals(action.nodeId()) || !owner.key().equals(action.key())
          || !entry.getKey().equals(new Slot(action.slot(), action.domain()))
          || action.generation() > lastGeneration)
        throw new IllegalArgumentException("MANAGED_ACTION_MISMATCH");
    }
  }
}
