package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.ManagedFrame.Cell;
import java.util.*;
import java.util.function.Supplier;

/** 描述符句柄可在 open 中获取。每次操作重新绑定活动键，窗口视图和分页仅属于创建它的回调。 */
final class ManagedStates implements StateAccess {
  private final List<StateDescriptor> declarations;
  private final Supplier<ManagedCallbacks.Round> current;

  ManagedStates(ResolvedNode node, Supplier<ManagedCallbacks.Round> current) {
    this.declarations = node.stateDescriptors();
    this.current = current;
  }

  private void require(StateDescriptor state, StateDescriptor.Kind kind) {
    if (!declarations.contains(state) || state.kind() != kind)
      throw new IllegalArgumentException("MANAGED_STATE_UNDECLARED");
  }

  @Override public ValueState value(StateDescriptor state) {
    require(state, StateDescriptor.Kind.VALUE);
    return new Value(new Cell(state, null), null);
  }

  @Override public MapState map(StateDescriptor state) {
    require(state, StateDescriptor.Kind.MAP);
    return new BoundedMap(state);
  }

  @Override public ListState list(StateDescriptor state) {
    throw new UnsupportedOperationException("MANAGED_LIST_UNSUPPORTED");
  }

  private final class Value implements ValueState {
    private final Cell cell;
    private final ManagedCallbacks.Round bound;

    Value(Cell cell, ManagedCallbacks.Round bound) {
      this.cell = cell;
      this.bound = bound;
    }

    private ManagedCallbacks.Round active() {
      if (bound != null) bound.check();
      else if (cell.descriptor().namespaceSchema() != null)
        throw new IllegalStateException("MANAGED_WINDOW_REQUIRED");
      return current.get();
    }

    @Override public FieldValue read() {
      var value = active().states.get(cell);
      return value == null ? FieldValue.missing() : FieldValue.of(value);
    }

    @Override public void update(PublicValue value) {
      var round = active();
      var state = cell.descriptor();
      if (bound != null && !round.states.containsKey(cell)
          && round.states.keySet().stream().filter(c -> c.descriptor().equals(state)).count()
              >= ManagedProfile.MAX_WINDOWS)
        throw new IllegalStateException("MANAGED_WINDOW_LIMIT");
      round.save(cell, value, state.valueSchema());
    }

    @Override public void clear() { active().states.remove(cell); }

    @Override public ValueState inNamespace(PublicValue namespace) {
      if (bound != null) bound.check();
      if (bound != null || cell.descriptor().namespaceSchema() == null)
        throw new IllegalStateException("MANAGED_NAMESPACE_UNAVAILABLE");
      var round = current.get();
      round.requireWindow(namespace);
      return new Value(new Cell(cell.descriptor(), namespace), round);
    }
  }

  /** 沿用 public-value-json 的有序 key/value 数组。替换不增加条数，失败不修改候选。 */
  private final class BoundedMap implements MapState {
    private final Cell cell;
    private final ValueType schema;

    BoundedMap(StateDescriptor descriptor) {
      cell = new Cell(descriptor, null);
      schema = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
          "key", new ValueType.FieldSpec(descriptor.mapKeySchema(), true),
          "value", new ValueType.FieldSpec(descriptor.valueSchema(), true))));
    }

    private String key(PublicValue value) {
      if (value instanceof TextValue text) return text.value();
      throw new IllegalArgumentException("MANAGED_MAP_KEY_TYPE");
    }

    private SortedMap<String,PublicValue> load() {
      var values = new TreeMap<String,PublicValue>();
      var stored = (ListValue) current.get().states.get(cell);
      if (stored != null) for (var entry : stored.values()) {
        var fields = ((ObjectValue) entry).values();
        if (values.put(key(fields.get("key")), fields.get("value")) != null)
          throw new IllegalStateException("MANAGED_DUPLICATE_KEY");
      }
      return values;
    }

    private void save(SortedMap<String,PublicValue> values) {
      if (values.size() > cell.descriptor().resourceLimit().maximumEntries())
        throw new IllegalStateException("MANAGED_MAP_LIMIT");
      if (values.isEmpty()) {
        clear();
        return;
      }
      var items = new ArrayList<PublicValue>();
      values.forEach((key, value) -> items.add(new ObjectValue(Map.of("key", new TextValue(key), "value", value))));
      current.get().save(cell, new ListValue(items), schema);
    }

    @Override public FieldValue get(PublicValue key) {
      var value = load().get(key(key));
      return value == null ? FieldValue.missing() : FieldValue.of(value);
    }

    @Override public void put(PublicValue key, PublicValue value) {
      var values = load();
      values.put(key(key), Objects.requireNonNull(value));
      save(values);
    }

    @Override public void remove(PublicValue key) {
      var values = load();
      values.remove(key(key));
      save(values);
    }

    @Override public void clear() { current.get().states.remove(cell); }

    @Override public List<Entry> read(long offset, int limit) {
      var round = current.get();
      if (offset < 0 || limit < 1) throw new IllegalArgumentException("MANAGED_MAP_RANGE");
      var page = load().entrySet().stream().skip(offset).limit(limit)
          .map(e -> new Entry(new TextValue(e.getKey()), e.getValue())).toList();
      return new AbstractList<>() {
        @Override public Entry get(int index) { round.check(); return page.get(index); }
        @Override public int size() { round.check(); return page.size(); }
      };
    }

    @Override public MapState inNamespace(PublicValue namespace) {
      throw new UnsupportedOperationException("MANAGED_MAP_NAMESPACE_UNSUPPORTED");
    }
  }
}
