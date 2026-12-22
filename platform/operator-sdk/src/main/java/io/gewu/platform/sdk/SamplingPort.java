package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/** 从通用端口契约投影稳定引用。显示名、连线顺序和算子类型均不参与字段身份。 */
public record SamplingPort(Identity nodeId, Identity portId, PortContract.Direction direction,
    Structure structure, Map<Identity, PortContract.FieldRequirement> fields) {
  public enum Structure { INPUT, ROW, COLLECTION }

  public record FieldRef(Identity nodeId, Identity portId, Identity fieldId) {
    public FieldRef {
      Objects.requireNonNull(nodeId);
      Objects.requireNonNull(portId);
      Objects.requireNonNull(fieldId);
    }
  }

  public SamplingPort {
    Objects.requireNonNull(nodeId);
    Objects.requireNonNull(portId);
    Objects.requireNonNull(direction);
    Objects.requireNonNull(structure);
    fields = Map.copyOf(fields);
    if (fields.isEmpty() || fields.entrySet().stream()
        .anyMatch(entry -> !entry.getKey().value().equals(entry.getValue().path())))
      throw new IllegalArgumentException("SAMPLING_FIELD_ID");

    // 集合以带字段声明的行数组承载，端口还可以声明组标识等公共字段。
    if (structure == Structure.COLLECTION && fields.values().stream().noneMatch(field ->
        field.type() instanceof ValueType.ArrayType array
            && array.elementType() instanceof ValueType.ObjectType row && !row.fields().isEmpty()))
      throw new IllegalArgumentException("SAMPLING_COLLECTION_ROWS_REQUIRED");
  }

  public static SamplingPort from(Identity nodeId, PortContract port) {
    var kinds = port.requirement().acceptedKinds();
    if (kinds.size() != 1) throw new IllegalArgumentException("SAMPLING_STRUCTURE_REQUIRED");
    var structure = Structure.valueOf(kinds.iterator().next());
    var fields = new LinkedHashMap<Identity, PortContract.FieldRequirement>();
    for (var field : port.requirement().fields()) {
      if (fields.put(new Identity(field.path()), field) != null)
        throw new IllegalArgumentException("SAMPLING_DUPLICATE_FIELD");
    }
    return new SamplingPort(nodeId, new Identity(port.portId()), port.direction(), structure, fields);
  }

  public PortContract.FieldRequirement require(FieldRef ref) {
    if (!nodeId.equals(ref.nodeId()) || !portId.equals(ref.portId()) || !fields.containsKey(ref.fieldId()))
      throw new IllegalArgumentException("SAMPLING_UNKNOWN_FIELD");
    return fields.get(ref.fieldId());
  }
}
