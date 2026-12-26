package io.gewu.platform.contracts;

import java.util.*;

/**
 * 单段复用旧日历原件及其摘要。段号只在原发布版本内有效，摘要约束时区、周期身份及毫秒边界。
 * 生产日切、例外和继承来源不能从旧原件反推，须另有已发布资源和绑定。
 */
public record CalendarSegment(
    AssetResourceRef ref, Identity segmentId, long startMillis, long endMillis,
    PackageDigest contentDigest, FixedCalendar calendar) {

  public CalendarSegment {
    ref.requireKind(AssetResourceRef.Kind.PRODUCTION_CALENDAR);
    Checks.required(segmentId, "segmentId");
    var periods = calendar.periods();
    if (periods.get(0).startMillis() != startMillis)
      throw new PointContractException("/startMillis", "SEGMENT_START_MISMATCH");
    if (periods.get(periods.size() - 1).endMillis() != endMillis)
      throw new PointContractException("/endMillis", "SEGMENT_END_MISMATCH");
    for (int i = 1; i < periods.size(); i++) {
      ProductionCalendar.adjacent(periods.get(i - 1).endMillis(), periods.get(i).startMillis(),
          "/calendar/periods/" + i + "/startMillis");
    }
    if (!calendar.contentDigest().equals(contentDigest))
      throw new PointContractException("/contentDigest", "SEGMENT_DIGEST_MISMATCH");
  }

  public static CalendarSegment of(AssetResourceRef ref, Identity segmentId, FixedCalendar calendar) {
    var periods = calendar.periods();
    return new CalendarSegment(ref, segmentId, periods.get(0).startMillis(),
        periods.get(periods.size() - 1).endMillis(), calendar.contentDigest(), calendar);
  }

  /** 只回读旧版明确给出的绝对区间。历史空档保留未知，不自动补成未排班。 */
  public static Optional<FixedCalendar.Period> legacyAt(FixedCalendar original, long millis) {
    return original.periods().stream()
        .filter(period -> period.startMillis() <= millis && millis < period.endMillis()).findFirst();
  }

  /**
   * 按交接顺序核对完整覆盖。重复段只有原件一致才跳过。逐班对照原版可识别
   * 在午夜拆断夜班后仍然首尾相接的伪连续段，缺少末段时指向下一个应到位置。
   */
  public static List<FixedCalendar.Period> verifyCoverage(
      ProductionCalendar published, List<CalendarSegment> segments) {
    var expected = published.periods();
    var seen = new HashMap<Identity, CalendarSegment>();
    var joined = new ArrayList<FixedCalendar.Period>();
    long cursor = published.startMillis();
    for (int i = 0; i < segments.size(); i++) {
      var segment = segments.get(i);
      String path = "/segments/" + i;
      if (!published.ref().equals(segment.ref()))
        throw new PointContractException(path + "/ref", "SEGMENT_VERSION_MISMATCH");
      if (!published.zoneId().equals(segment.calendar().zoneId()))
        throw new PointContractException(path + "/calendar/zoneId", "SEGMENT_ZONE_MISMATCH");

      var previous = seen.putIfAbsent(segment.segmentId(), segment);
      if (previous != null) {
        if (!previous.equals(segment))
          throw new PointContractException(path + "/contentDigest", "SEGMENT_CONFLICT");
        continue;
      }

      ProductionCalendar.adjacent(cursor, segment.startMillis(), path + "/startMillis");
      var periods = segment.calendar().periods();
      for (int j = 0; j < periods.size(); j++) {
        var period = periods.get(j);
        if (joined.size() >= expected.size() || !period.equals(expected.get(joined.size())))
          throw new PointContractException(path + "/calendar/periods/" + j, "INCOMPLETE_OR_CHANGED_PERIOD");
        joined.add(period);
      }
      cursor = segment.endMillis();
    }
    if (cursor != published.expiresAtMillis())
      throw new PointContractException("/segments/" + segments.size() + "/startMillis", "SEGMENT_MISSING");
    return List.copyOf(joined);
  }
}
