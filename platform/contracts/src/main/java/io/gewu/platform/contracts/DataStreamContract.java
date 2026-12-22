package io.gewu.platform.contracts;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 接入端冻结一份流和解析声明。同一版本下字段路径和点码均唯一，不依赖 JSON 属性次序。 */
public record DataStreamContract(int formatVersion, StreamRef ref, List<PointField> fields, JsonLayout layout) {
  public DataStreamContract(int formatVersion, StreamRef ref, List<PointField> fields) {
    this(formatVersion, ref, fields, null);
  }

  public DataStreamContract {
    if (formatVersion != 1 && formatVersion != 2)
      throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
    if ((formatVersion == 2) != (layout != null))
      throw new PointContractException("/layout", "LAYOUT_VERSION_MISMATCH");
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
    if (layout != null && !codes.equals(layout.valuePointers().keySet()))
      throw new PointContractException("/layout/valuePointers", "POINT_SET_MISMATCH");
  }

  /** 外部报文按点码声明取值路径。单点核对报文点码，多点按声明展开，不从上报顺序推断点码。 */
  public record JsonLayout(String devicePointer, String timestampPointer, String pointCodePointer,
                           Map<Identity, String> valuePointers) {
    public JsonLayout {
      valuePointers = Map.copyOf(valuePointers);
      if (valuePointers.isEmpty() || valuePointers.size() > 32)
        throw new PointContractException("/layout/valuePointers", "INVALID_POINT_COUNT");
      if ((valuePointers.size() == 1) != (pointCodePointer != null))
        throw new PointContractException("/layout/pointCodePointer", "POINT_CODE_LAYOUT_MISMATCH");

      var paths = new HashSet<String>();
      add(paths, devicePointer, "/layout/devicePointer");
      add(paths, timestampPointer, "/layout/timestampPointer");
      if (pointCodePointer != null) add(paths, pointCodePointer, "/layout/pointCodePointer");
      valuePointers.forEach((code, path) -> add(paths, path, "/layout/valuePointers/" + code.value()));
    }

    // 所有目标都必须是叶值，同一路径或祖先路径不能同时充当两项输入。
    private static void add(HashSet<String> paths, String path, String location) {
      if (path == null || path.length() > 512 || !path.startsWith("/")
          || path.chars().filter(c -> c == '/').count() > 32
          || path.chars().anyMatch(Character::isISOControl) || path.matches(".*~(?![01]).*"))
        throw new PointContractException(location, "INVALID_JSON_POINTER");
      if (paths.stream().anyMatch(other -> path.startsWith(other + "/") || other.startsWith(path + "/"))
          || !paths.add(path))
        throw new PointContractException(location, "OVERLAPPING_JSON_POINTER");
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

  /** 统一采样子项沿用 properties 下的直接子项。外部原文路径只在解析声明中出现。 */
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
