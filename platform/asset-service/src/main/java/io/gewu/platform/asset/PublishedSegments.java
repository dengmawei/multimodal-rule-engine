package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.require;

import io.gewu.platform.asset.persistence.ResourceMapper.Header;
import io.gewu.platform.contracts.*;
import java.util.*;

/** 仅在发布时展开全年。运行只读取版本清单和所需段，调用方保存最后成功载入的游标。 */
public final class PublishedSegments {
  private PublishedSegments() {}

  public enum Status { NOT_STARTED, AVAILABLE, EXPIRING, EXPIRED }
  public record Cursor(AssetResourceRef ref, int index, long endMillis, PackageDigest digest) {}
  public record Page(CalendarSegment segment, Cursor cursor, boolean last, long expiresAtMillis, Status status) {}

  static List<CalendarSegment> split(ProductionCalendar calendar) {
    var periods = calendar.periods();
    var result = new ArrayList<CalendarSegment>();
    int size = 900;
    for (int i = 0; i < periods.size(); i += size) {
      var part = periods.subList(i, Math.min(periods.size(), i + size));
      result.add(CalendarSegment.of(calendar.ref(), id(result.size()), new FixedCalendar(calendar.zoneId(), part)));
    }
    CalendarSegment.verifyCoverage(calendar, result);
    return List.copyOf(result);
  }

  private static Identity id(int index) {
    return new Identity("part" + index);
  }

  static Status status(Header header, long at, long warnThrough) {
    require(at <= warnThrough, "/warnThrough", "INVALID_RANGE");
    if (at >= header.endMillis()) return Status.EXPIRED;
    if (warnThrough >= header.endMillis()) return Status.EXPIRING;
    return at < header.startMillis() ? Status.NOT_STARTED : Status.AVAILABLE;
  }

  /** 游标和返回段均核对发布时冻结的摘要。重复请求返回同段，段尾不自动换版。 */
  static Page next(AssetResourceRef ref, Header header, Cursor previous, long at, long warnThrough,
                   java.util.function.IntFunction<CalendarSegment> load) {
    var digests = header.digests().split(",");
    int index = 0;
    long start = header.startMillis();
    if (previous != null) {
      int i = previous.index();
      require(ref.equals(previous.ref()) && i >= 0 && i < digests.length
          && digests[i].equals(previous.digest().value()), "/previous", "SEGMENT_CONFLICT");
      index = i + 1;
      start = previous.endMillis();
    }

    require(index < digests.length, "/previous", "CALENDAR_EXHAUSTED");
    var segment = load.apply(index);
    boolean last = index == digests.length - 1;
    require(segment != null, "/segment", "SEGMENT_MISSING");
    require(segment.ref().equals(ref) && segment.segmentId().equals(id(index))
        && segment.startMillis() == start && segment.contentDigest().value().equals(digests[index])
        && (last ? segment.endMillis() == header.endMillis() : segment.endMillis() < header.endMillis()),
        "/segment", "SEGMENT_CONFLICT");

    return new Page(segment, new Cursor(ref, index, segment.endMillis(), segment.contentDigest()),
        last, header.endMillis(), status(header, at, warnThrough));
  }
}
