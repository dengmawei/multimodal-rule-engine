package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;

/** 小型有界 MAP，每个分区键的工作副本由宿主持有。按字符串键排序写回，整轮提交权留给宿主。 */
final class ManagedMapState implements StateAccess.MapState {
  private final StateDescriptor descriptor;
  private final Supplier<Map<String,String>> current;
  private final ValueType.ArrayType schema;
  private final PublicValueJsonCodec codec = new PublicValueJsonCodec();

  ManagedMapState(StateDescriptor descriptor, Supplier<Map<String,String>> current) {
    if (descriptor.kind() != StateDescriptor.Kind.MAP || descriptor.mapKeySchema() != ValueType.Primitive.STRING
        || descriptor.namespaceSchema() != null || !descriptor.codecId().value().equals("public-value-json")
        || !descriptor.stateFormatVersion().equals(new Revision("1"))
        || descriptor.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE)
      throw new UnsupportedOperationException("WORKER_MAP_FORMAT_UNSUPPORTED");
    this.descriptor = descriptor;
    this.current = current;
    schema = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
        "key", new ValueType.FieldSpec(descriptor.mapKeySchema(), true),
        "value", new ValueType.FieldSpec(descriptor.valueSchema(), true))));
  }

  private static String key(PublicValue key) {
    if (!(key instanceof TextValue text)) throw new IllegalArgumentException("WORKER_MAP_KEY_TYPE");
    return text.value();
  }

  private void checkBytes(String encoded) {
    if (encoded.getBytes(StandardCharsets.UTF_8).length > descriptor.resourceLimit().maximumBytes())
      throw new IllegalStateException("WORKER_MAP_BYTES_EXCEEDED");
  }

  private SortedMap<String,PublicValue> load() {
    var values = new TreeMap<String,PublicValue>();
    String encoded = current.get().get(descriptor.stateName());
    if (encoded == null) return values;
    checkBytes(encoded);
    var entries = (ListValue) codec.decode(encoded, schema);
    if (entries.values().size() > descriptor.resourceLimit().maximumEntries())
      throw new IllegalStateException("WORKER_MAP_ENTRIES_EXCEEDED");
    for (var item : entries.values()) {
      var fields = ((ObjectValue) item).values();
      if (values.put(key(fields.get("key")), fields.get("value")) != null)
        throw new IllegalStateException("WORKER_MAP_DUPLICATE_KEY");
    }
    return values;
  }

  private void save(SortedMap<String,PublicValue> values) {
    if (values.size() > descriptor.resourceLimit().maximumEntries())
      throw new IllegalStateException("WORKER_MAP_ENTRIES_EXCEEDED");
    var entries = new ArrayList<PublicValue>();
    values.forEach((k,v) -> entries.add(new ObjectValue(Map.of("key", new TextValue(k), "value", v))));
    var encoded = codec.encodeCanonical(new ListValue(entries), schema);
    checkBytes(encoded);
    current.get().put(descriptor.stateName(), encoded);
  }

  public FieldValue get(PublicValue key) {
    var value = load().get(key(key));
    return value == null ? FieldValue.missing() : FieldValue.of(value);
  }

  public void put(PublicValue key, PublicValue value) {
    var values = load();
    values.put(key(key), Objects.requireNonNull(value));
    save(values);
  }

  public void remove(PublicValue key) {
    var values = load();
    values.remove(key(key));
    if (values.isEmpty()) clear();
    else save(values);
  }

  public void clear() { current.get().remove(descriptor.stateName()); }

  public List<StateAccess.Entry> read(long offset, int limit) {
    if (offset < 0 || limit < 1) throw new IllegalArgumentException("WORKER_MAP_RANGE");
    return load().entrySet().stream().skip(offset).limit(limit)
        .map(e -> new StateAccess.Entry(new TextValue(e.getKey()), e.getValue())).toList();
  }

  public StateAccess.MapState inNamespace(PublicValue namespace) {
    throw new UnsupportedOperationException("WORKER_STATE_NAMESPACE_UNAVAILABLE");
  }
}
