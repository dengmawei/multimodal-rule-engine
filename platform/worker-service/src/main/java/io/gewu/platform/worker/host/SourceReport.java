package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.util.*;
import tools.jackson.databind.JsonNode;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 逐报核对物理位置和整报内容，选点只影响派发，不能改写原采样或换用其它来源的质量声明。 */
final class SourceReport {
  private SourceReport() {}

  static List<Reading> read(DataStreamContract stream, Frame frame) {
    var reading = frame.reading();
    var report = reading.report();
    var position = report.position();
    var raw = PartitionUpdate.decode(frame.source());
    if (!stream.ref().equals(position.stream()) || !report.payloadDigest().equals(PackageDigest.ofBytes(raw))
        || !frame.branchId().equals(reading.branchId()) || frame.recordedAtMillis() != reading.takenAtMillis()
        || frame.takeoverSeq() != reading.takeoverSeq() || reading.timeSource() != RuntimeWindow.TimeSource.SAMPLE)
      throw new IllegalArgumentException("GRAPH_REPORT_CONFLICT");

    var rows = new DataStreamJsonCodec().parse(stream, position.partition(), position.position(), new String(raw, UTF_8));
    if (report.points().size() != rows.size() || !report.points().containsAll(frame.points())
        || rows.stream().anyMatch(row -> !report.points().contains(row.field().pointCode())
            || !report.deviceId().equals(row.deviceId()) || report.timestampMillis() != row.timestampMillis()))
      throw new IllegalArgumentException("GRAPH_REPORT_CONFLICT");

    // 既有采样与温度连接器只声明原始有效读数。功率专用的逐报标志不能冒充其它点的合格证明。
    if (stream.formatVersion() == 1) {
      var properties = WorkerPreparationCodec.read(raw, JsonNode.class).required("properties");
      if (properties.size() != rows.size() && (properties.has("measured") || properties.has("quality")
          || rows.size() == 4 && stream.fields().stream().map(DataStreamContract.PointField::unit).sorted().toList()
              .equals(List.of("MPa", "MPa", "kW", "℃"))))
        throw new IllegalArgumentException("UNDECLARED_REPORT_QUALITY");
    }
    return rows;
  }
}
