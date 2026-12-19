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
    JsonSupport.fields(root, "", MESSAGE_FIELDS, MESSAGE_FIELDS);
    var device = (Identity) RecordWire.read(root.get("deviceId"), Identity.class, "/deviceId");
    var time = root.get("timestamp");
    if (!time.isIntegralNumber() || !time.canConvertToLong())
      throw new WireException("/timestamp", "integer epoch milliseconds required");
    var properties = root.get("properties");
    if (!properties.isObject()) throw new WireException("/properties", "object required");

    var readings = new ArrayList<Reading>();
    for (var field : stream.fields()) {
      var pointer = JsonSupport.child("/properties", field.propertyName());
      var raw = properties.get(field.propertyName());
      if (raw == null) throw new WireException(pointer, "declared property missing");
      var value = values.read(raw, field.type(), pointer, 0);
      readings.add(new Reading(source, device, time.longValue(), field, value));
    }
    return List.copyOf(readings);
  }
}
