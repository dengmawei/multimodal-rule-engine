package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.SamplingEvent.Report;
import io.gewu.platform.contracts.SourceCatalog.RawRecord;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.stream.Collectors;

/** 采样组只携带解析引用，原文由来源保管。重放时按相同声明重新解析并比对整份引用。 */
public final class SamplingEventJsonCodec {
  private final SourceCatalogJsonCodec sources = new SourceCatalogJsonCodec();

  public Report report(DataStreamContract stream, RawRecord raw) {
    var readings = sources.parse(stream, raw);
    var first = readings.get(0);
    var points = readings.stream().map(r -> r.field().pointCode()).collect(Collectors.toSet());

    return new Report(first.source(), first.deviceId(), first.timestampMillis(), points,
        PackageDigest.ofBytes(raw.payload().getBytes(StandardCharsets.UTF_8)));
  }

  /** 组身份只取规范顺序的原位置。流修订、原文、到达次序均不另造身份。 */
  public static Identity sampleGroupId(SamplingEvent event) {
    var offsets = event.reports().stream().map(Report::offset).toList();
    var digest = PlanningFingerprint.of("sample-group-v1", offsets);
    return new Identity("group-" + digest.value().substring("sha256:".length()));
  }

  public String writeEvent(SamplingEvent event) {
    return JsonSupport.write(RecordWire.writeStable(Objects.requireNonNull(event)));
  }

  public SamplingEvent readEvent(String json) {
    return (SamplingEvent) RecordWire.read(JsonSupport.parse(json), SamplingEvent.class, "");
  }

  public String writeReceipt(SamplingReceipt receipt) {
    return JsonSupport.write(RecordWire.writeStable(Objects.requireNonNull(receipt)));
  }

  public SamplingReceipt readReceipt(String json) {
    return (SamplingReceipt) RecordWire.read(JsonSupport.parse(json), SamplingReceipt.class, "");
  }
}
