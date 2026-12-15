package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.FieldValue;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.json.WireException;
import io.gewu.platform.plan.ExecutionFrame.StateChange;
import io.gewu.platform.plan.ExecutionFrame.StateKey;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.StateDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 一个 Unit 的托管 VALUE 工作集。状态名和命名空间编码共同识别一个值。 */
final class ManagedValueState {
  private static final PublicValueJsonCodec VALUES = new PublicValueJsonCodec();
  private static final int MAX_VALUES = 256;
  private static final int MAX_UNIT_BYTES = 65_536;
  private static final int MAX_NAMESPACE_BYTES = 512;
  private static final int MAX_VALUE_BYTES = 16_384;
  private final Map<StateKey, StateChange> values;
  private final Map<StateKey, StateChange> changes = new LinkedHashMap<>();

  ManagedValueState(ResolvedNode node, Map<StateKey, StateChange> committed) {
    values = new HashMap<>();
    for (var entry : committed.entrySet()) {
      var value = entry.getValue();
      var descriptor = declaration(node, value.key());
      var address = restoredKey(descriptor, value.key());
      if ((!entry.getKey().equals(value.key()) && !entry.getKey().equals(address))
          || value.value() == null || !descriptor.codecId().equals(value.codecId())
          || !descriptor.stateFormatVersion().equals(value.format())) {
        throw new IllegalStateException("WORKER_STATE_FORMAT_MISMATCH");
      }
      requireValueSize(descriptor, value.value());
      try {
        VALUES.decodeStored(value.value(), descriptor.valueSchema());
      } catch (WireException invalid) {
        throw new IllegalStateException("WORKER_STATE_VALUE_NOT_CANONICAL", invalid);
      }
      if (values.putIfAbsent(address, value) != null) {
        throw new IllegalStateException("WORKER_STATE_NAMESPACE_DUPLICATE");
      }
    }
    checkBudget(null, null);
  }

  static StateKey restoredKey(ResolvedNode node, StateKey stored) {
    return restoredKey(declaration(node, stored), stored);
  }

  private static StateDescriptor declaration(ResolvedNode node, StateKey key) {
    var descriptor = node.stateDescriptors().stream()
        .filter(state -> state.stateName().equals(key.stateName().value()) && state.nodeId().equals(key.nodeId()))
        .findFirst().orElseThrow(() -> new IllegalStateException("WORKER_STATE_UNDECLARED"));
    require(descriptor);
    return descriptor;
  }

  private static StateKey restoredKey(StateDescriptor descriptor, StateKey stored) {
    key(descriptor, stored.namespace());
    if (stored.namespace() == null) return stored;
    if (bytes(stored.namespace()) > MAX_NAMESPACE_BYTES) throw new IllegalArgumentException("WORKER_STATE_NAMESPACE_LIMIT");

    // 统一工作集地址。帧中的原地址、值和摘要用于验证前驱，不随工作集重建而改写。
    try {
      var value = VALUES.decodeStored(stored.namespace(), descriptor.namespaceSchema());
      return key(descriptor, namespace(descriptor, value));
    } catch (WireException invalid) {
      throw new IllegalStateException("WORKER_STATE_NAMESPACE_NOT_CANONICAL", invalid);
    }
  }

  static void require(StateDescriptor descriptor) {
    if (descriptor.kind() != StateDescriptor.Kind.VALUE || !SampleState.CODEC_ID.equals(descriptor.codecId())
        || !"1".equals(descriptor.stateFormatVersion().value())
        || descriptor.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE) {
      throw new UnsupportedOperationException("WORKER_TIME_STATE_DESCRIPTOR_UNSUPPORTED");
    }
  }

  static String namespace(StateDescriptor descriptor, PublicValue namespace) {
    if (descriptor.namespaceSchema() == null) {
      throw new IllegalArgumentException("WORKER_STATE_NAMESPACE_UNDECLARED");
    }
    String encoded = VALUES.encodeCanonical(Objects.requireNonNull(namespace), descriptor.namespaceSchema());
    if (bytes(encoded) > MAX_NAMESPACE_BYTES) throw new IllegalArgumentException("WORKER_STATE_NAMESPACE_LIMIT");
    return encoded;
  }

  FieldValue read(StateDescriptor descriptor, String namespace) {
    var current = values.get(key(descriptor, namespace));
    return current == null ? FieldValue.missing() : FieldValue.of(VALUES.decode(current.value(), descriptor.valueSchema()));
  }

  void update(StateDescriptor descriptor, String namespace, PublicValue value) {
    var address = key(descriptor, namespace);
    var next = new StateChange(address, descriptor.codecId(), descriptor.stateFormatVersion(), encode(descriptor, value));
    checkBudget(address, next);
    record(next);
    values.put(address, next);
  }

  void clear(StateDescriptor descriptor, String namespace) {
    var address = key(descriptor, namespace);
    if (values.containsKey(address)) {
      record(new StateChange(address, descriptor.codecId(), descriptor.stateFormatVersion(), null));
      values.remove(address);
    }
  }

  private void record(StateChange change) {
    if (!changes.containsKey(change.key()) && changes.size() >= MAX_VALUES) {
      throw new IllegalArgumentException("WORKER_STATE_CHANGE_LIMIT");
    }
    changes.put(change.key(), change);
  }

  private void checkBudget(StateKey address, StateChange next) {
    int count = values.size() + (next != null && !values.containsKey(address) ? 1 : 0);
    int total = values.entrySet().stream().filter(entry -> !entry.getKey().equals(address))
        .mapToInt(entry -> size(entry.getValue())).sum();
    if (next != null) total += size(next);
    if (count > MAX_VALUES || total > MAX_UNIT_BYTES) {
      throw new IllegalArgumentException("WORKER_STATE_UNIT_BUDGET");
    }
  }

  private static int size(StateChange value) {
    return bytes(value.key().stateName().value()) + bytes(value.key().namespace()) + bytes(value.value());
  }

  private static int bytes(String value) {
    return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
  }

  private static String encode(StateDescriptor descriptor, PublicValue value) {
    String encoded = VALUES.encodeCanonical(value, descriptor.valueSchema());
    requireValueSize(descriptor, encoded);
    return encoded;
  }

  private static void requireValueSize(StateDescriptor descriptor, String encoded) {
    if (bytes(encoded) > Math.min(MAX_VALUE_BYTES, descriptor.resourceLimit().maximumBytes())) {
      throw new IllegalArgumentException("WORKER_TIME_STATE_VALUE_LIMIT");
    }
  }

  private static StateKey key(StateDescriptor descriptor, String namespace) {
    if ((namespace == null) != (descriptor.namespaceSchema() == null)) {
      throw new IllegalArgumentException("WORKER_STATE_NAMESPACE_REQUIRED_OR_UNEXPECTED");
    }
    return new StateKey(descriptor.nodeId(), new Identity(descriptor.stateName()), namespace);
  }

  List<StateChange> changes() { return List.copyOf(changes.values()); }
}
