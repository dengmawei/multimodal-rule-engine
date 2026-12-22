package io.gewu.platform.json;

import io.gewu.platform.contracts.DataStreamContract;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.Identity;
import java.util.*;

/** 接入元数据来自来源适配器，设备只负责报送设备标识、毫秒时间和属性值。 */
public final class DataStreamJsonCodec {
  private static final Set<String> MESSAGE_FIELDS = Set.of("deviceId", "timestamp", "properties");
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();

  public String writeStream(DataStreamContract stream) {
    return JsonSupport.write(RecordWire.write(Objects.requireNonNull(stream)));
  }

  public DataStreamContract readStream(String json) {
    return (DataStreamContract) RecordWire.read(JsonSupport.parse(json), DataStreamContract.class, "");
  }

  public String writeReading(Reading reading) {
    return JsonSupport.write(RecordWire.write(Objects.requireNonNull(reading)));
  }

  public Reading readReading(String json) {
    return (Reading) RecordWire.read(JsonSupport.parse(json), Reading.class, "");
  }

  /** 按冻结顺序展开所有声明项。任一项缺失或类型错误时整条拒绝，不对外发布部分结果。 */
  public List<Reading> parse(DataStreamContract stream, int partition, long position, String payload) {
    var source = new RecordPosition(stream.ref(), partition, position);
    var root = JsonSupport.parse(payload);
    var layout = stream.layout();
    if (layout == null) {
      JsonSupport.fields(root, "", MESSAGE_FIELDS, MESSAGE_FIELDS);
      if (!root.get("properties").isObject()) throw new WireException("/properties", "object required");
    } else if (!root.isObject()) {
      throw new WireException("", "object required");
    }

    var devicePath = layout == null ? "/deviceId" : layout.devicePointer();
    var timePath = layout == null ? "/timestamp" : layout.timestampPointer();
    var device = (Identity) RecordWire.read(root.at(devicePath), Identity.class, devicePath);
    var time = root.at(timePath);
    if (!time.isIntegralNumber() || !time.canConvertToLong())
      throw new WireException(timePath, "integer epoch milliseconds required");
    if (layout != null && layout.pointCodePointer() != null) {
      var path = layout.pointCodePointer();
      if (!stream.fields().get(0).pointCode().value().equals(JsonSupport.string(root.at(path), path)))
        throw new WireException(path, "POINT_CODE_MISMATCH", "unexpected point code");
    }

    var readings = new ArrayList<Reading>();
    for (var field : stream.fields()) {
      var pointer = layout == null ? JsonSupport.child("/properties", field.propertyName())
          : layout.valuePointers().get(field.pointCode());
      var raw = root.at(pointer);
      if (raw.isMissingNode()) throw new WireException(pointer, "declared property missing");
      var value = values.read(raw, field.type(), pointer, 0);
      readings.add(new Reading(source, device, time.longValue(), field, value));
    }
    return List.copyOf(readings);
  }
}
