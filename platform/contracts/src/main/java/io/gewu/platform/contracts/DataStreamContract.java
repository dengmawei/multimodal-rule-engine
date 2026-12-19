package io.gewu.platform.contracts;

import java.util.HashSet;
import java.util.List;

/** 接入端冻结一份流和解析声明。同一版本下字段路径和点码均唯一，不依赖 JSON 属性次序。 */
public record DataStreamContract(int formatVersion, StreamRef ref, List<PointField> fields) {
  public DataStreamContract {
    if (formatVersion != 1) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
    Checks.required(ref, "ref");
    fields = List.copyOf(fields);
    if (fields.isEmpty()) throw new PointContractException("/fields", "FIELDS_REQUIRED");

    var paths = new HashSet<String>();
    var codes = new HashSet<Identity>();
    for (int i = 0; i < fields.size(); i++) {
      if (!paths.add(fields.get(i).fieldPath()))
        throw new PointContractException("/fields/" + i + "/fieldPath", "DUPLICATE_FIELD");
      if (!codes.add(fields.get(i).pointCode()))
        throw new PointContractException("/fields/" + i + "/pointCode", "DUPLICATE_POINT_CODE");
    }
  }

  public record StreamRef(
      Identity spaceId,
      Identity sourceInstanceId,
      Identity streamId,
      Revision streamRevision,
      Revision parserRevision) {
    public StreamRef {
      Checks.required(spaceId, "spaceId");
      Checks.required(sourceInstanceId, "sourceInstanceId");
      Checks.required(streamId, "streamId");
      Checks.required(streamRevision, "streamRevision");
      Checks.required(parserRevision, "parserRevision");
    }
  }

  /** v1 的设备报文只展开 properties 下的直接子项，不把点号解释成任意查询表达式。 */
  public record PointField(String fieldPath, Identity pointCode, ValueType type, String unit) {
    public PointField {
      if (fieldPath == null || !fieldPath.matches("properties\\.[A-Za-z0-9_][A-Za-z0-9_-]{0,127}"))
        throw new PointContractException("/fieldPath", "INVALID_FIELD_PATH");
      Checks.required(pointCode, "pointCode");
      if (!(type instanceof ValueType.Primitive primitive)
          || primitive == ValueType.Primitive.TIMESTAMP || primitive == ValueType.Primitive.BYTES)
        throw new PointContractException("/type", "UNSUPPORTED_POINT_TYPE");
      Checks.text(unit, "unit");
    }

    public String propertyName() {
      return fieldPath.substring("properties.".length());
    }
  }

  public record RecordPosition(StreamRef stream, int partition, long position) {
    public RecordPosition {
      Checks.required(stream, "stream");
      if (partition < 0) throw new PointContractException("/partition", "INVALID_PARTITION");
      if (position < 0) throw new PointContractException("/position", "INVALID_POSITION");
    }
  }

  /** 采样子项使用原字段路径。时间、温度、资产关系和重试次数均不参与身份计算。 */
  public record SampleId(RecordPosition source, String subItem) {
    public SampleId {
      Checks.required(source, "source");
      Checks.text(subItem, "subItem");
    }
  }

  public record Reading(
      RecordPosition source,
      Identity deviceId,
      long timestampMillis,
      PointField field,
      PublicValue value) {
    public Reading {
      Checks.required(source, "source");
      Checks.required(deviceId, "deviceId");
      Checks.required(field, "field");
      boolean valid = switch ((ValueType.Primitive) field.type()) {
        case FLOAT64 -> value instanceof PublicValue.Float64Value;
        case INT32 -> value instanceof PublicValue.Int32Value;
        case INT64 -> value instanceof PublicValue.Int64Value;
        case STRING -> value instanceof PublicValue.TextValue;
        case BOOLEAN -> value instanceof PublicValue.BooleanValue;
        default -> false;
      };
      if (!valid) throw new PointContractException("/value", "TYPE_MISMATCH");
    }

    public SampleId sampleId() {
      return new SampleId(source, field.fieldPath());
    }
  }

  /** 消费方先核对完整来源和字段声明，再根据业务快照决定是否选用，避免错误声明被过滤掉。 */
  public void requireReading(Reading reading) {
    if (!ref.equals(reading.source().stream()))
      throw new PointContractException("/source/stream", "STREAM_MISMATCH");
    var actual = reading.field();
    var expected = fields.stream().filter(f -> f.fieldPath().equals(actual.fieldPath()))
        .findFirst().orElseThrow(() -> new PointContractException("/field/fieldPath", "UNKNOWN_FIELD"));
    if (!expected.pointCode().equals(actual.pointCode()))
      throw new PointContractException("/field/pointCode", "FIELD_MISMATCH");
    if (!expected.type().equals(actual.type()))
      throw new PointContractException("/field/type", "TYPE_MISMATCH");
    if (!expected.unit().equals(actual.unit()))
      throw new PointContractException("/field/unit", "UNIT_MISMATCH");
  }
}
