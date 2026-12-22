package io.gewu.platform.json;

import io.gewu.platform.contracts.DataStreamContract;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.SourceCatalog.*;
import java.util.List;
import java.util.Objects;

/** 目录及重放信封使用公共传输约束。来源元数据由可信适配器写入，设备报文不能自选空间。 */
public final class SourceCatalogJsonCodec {
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();

  public Page readPage(String json) {
    return (Page) RecordWire.read(JsonSupport.parse(json), Page.class, "");
  }

  public String writePage(Page page) {
    return JsonSupport.write(RecordWire.write(Objects.requireNonNull(page)));
  }

  public RawRecord readRecord(String json) {
    return (RawRecord) RecordWire.read(JsonSupport.parse(json), RawRecord.class, "");
  }

  public String writeRecord(RawRecord record) {
    return JsonSupport.write(RecordWire.write(Objects.requireNonNull(record)));
  }

  public List<Reading> parse(DataStreamContract stream, RawRecord record) {
    var offset = record.offset();
    if (!Source.of(stream.ref()).equals(offset.source()))
      throw new WireException("/offset/source", "SOURCE_MISMATCH", "unexpected source instance");

    return streams.parse(stream, offset.partition(), offset.position(), record.payload());
  }
}
