package io.gewu.platform.contracts;

import java.time.*;
import java.util.*;

/**
 * 发布方按生产日期给出完整班表，例外整日替换。读取方沿用实际毫秒边界，
 * 不从班长推断结束时刻。所有覆盖区间左闭右开，最后一个生产日结束即到期。
 */
public record ProductionCalendar(
    AssetResourceRef ref, String zoneId, LocalTime cutover,
    List<Day> days, List<Maintenance> maintenance) {
  public enum Kind { SHIFT, UNSCHEDULED }
  public enum View { NATURAL_DAY, PRODUCTION_DAY, SHIFT }

  public record Shift(Identity code, String name, Kind kind, long startMillis, long endMillis) {
    public Shift {
      Checks.required(code, "code");
      Checks.text(name, "name");
      Checks.required(kind, "kind");
      if (startMillis >= endMillis) throw new PointContractException("/endMillis", "INVALID_SHIFT");
    }
  }

  public record Day(LocalDate date, boolean replacement, List<Shift> shifts) {
    public Day {
      Checks.required(date, "date");
      shifts = List.copyOf(shifts);
      if (shifts.isEmpty()) throw new PointContractException("/shifts", "EMPTY_PRODUCTION_DAY");
    }

    long start() { return shifts.get(0).startMillis(); }
    long end() { return shifts.get(shifts.size() - 1).endMillis(); }

    private int indexAt(long millis) {
      for (int i = 0; i < shifts.size(); i++)
        if (millis < shifts.get(i).endMillis()) return i;
      throw new IllegalStateException("instant outside production day");
    }

    FixedCalendar.Period period(int index) {
      var shift = shifts.get(index);
      return new FixedCalendar.Period(date + "." + index, shift.startMillis(), shift.endMillis());
    }
  }

  /** 检修是独立标记，不切断班次，也不从实际耗用中扣减。 */
  public record Maintenance(long startMillis, long endMillis) {
    public Maintenance {
      if (startMillis >= endMillis) throw new PointContractException("/endMillis", "INVALID_MAINTENANCE");
    }
  }

  public ProductionCalendar {
    ref.requireKind(AssetResourceRef.Kind.PRODUCTION_CALENDAR);
    var zone = ZoneId.of(zoneId);
    Checks.required(cutover, "cutover");
    days = List.copyOf(days);
    maintenance = List.copyOf(maintenance);
    if (days.isEmpty()) throw new PointContractException("/days", "EMPTY_CALENDAR");

    Day previous = null;
    for (int i = 0; i < days.size(); i++) {
      var day = days.get(i);
      String path = "/days/" + i;
      if (previous != null) {
        if (!day.date().equals(previous.date().plusDays(1)))
          throw new PointContractException(path + "/date", "PRODUCTION_DATE_DISCONTINUITY");
        adjacent(previous.end(), day.start(), path + "/shifts/0/startMillis");
      }

      var codes = new HashSet<Identity>();
      for (int j = 0; j < day.shifts().size(); j++) {
        var shift = day.shifts().get(j);
        String row = path + "/shifts/" + j;
        if (!codes.add(shift.code())) throw new PointContractException(row + "/code", "DUPLICATE_SHIFT");
        if (j > 0) adjacent(day.shifts().get(j - 1).endMillis(), shift.startMillis(), row + "/startMillis");
      }

      // 回拨日的两个同名墙钟时刻仍需在相邻日共用同一个实际交界。
      String reason = day.replacement() ? "INCOMPLETE_REPLACEMENT" : "CUTOVER_MISMATCH";
      if (!local(day.start(), zone).equals(day.date().atTime(cutover)))
        throw new PointContractException(path + "/shifts/0/startMillis", reason);
      if (!local(day.end(), zone).equals(day.date().plusDays(1).atTime(cutover)))
        throw new PointContractException(path + "/shifts/" + (day.shifts().size() - 1) + "/endMillis", reason);
      previous = day;
    }

    for (int i = 0; i < maintenance.size(); i++) {
      var mark = maintenance.get(i);
      if (mark.startMillis() < days.get(0).start())
        throw new PointContractException("/maintenance/" + i + "/startMillis", "MAINTENANCE_OUT_OF_RANGE");
      if (mark.endMillis() > days.get(days.size() - 1).end())
        throw new PointContractException("/maintenance/" + i + "/endMillis", "MAINTENANCE_OUT_OF_RANGE");
    }
  }

  private static LocalDateTime local(long millis, ZoneId zone) {
    return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone);
  }

  static void adjacent(long expected, long actual, String path) {
    if (actual != expected)
      throw new PointContractException(path, actual > expected ? "CALENDAR_GAP" : "CALENDAR_OVERLAP");
  }

  /** 发布前把墙钟解析为实际边界。跳时空洞必须改填，重复时刻须给出该区有效偏移。 */
  public static long boundary(ZoneId zone, LocalDateTime wall, ZoneOffset offset) {
    var valid = zone.getRules().getValidOffsets(wall);
    if (valid.isEmpty()) throw new PointContractException("/wall", "NONEXISTENT_LOCAL_TIME");
    if (valid.size() > 1 && offset == null)
      throw new PointContractException("/offset", "AMBIGUOUS_LOCAL_TIME");
    if (offset != null && !valid.contains(offset))
      throw new PointContractException("/offset", "INVALID_ZONE_OFFSET");
    if (wall.getNano() % 1_000_000 != 0)
      throw new PointContractException("/wall", "MILLISECOND_REQUIRED");
    return wall.toInstant(offset == null ? valid.get(0) : offset).toEpochMilli();
  }

  public long startMillis() { return days.get(0).start(); }
  public long expiresAtMillis() { return days.get(days.size() - 1).end(); }

  /** 周期身份还包含视图、版本和绝对边界。班次序号可回查当天实际班名及未排班标记。 */
  public record Window(AssetResourceRef ref, View view, LocalDate date, FixedCalendar.Period period) {}

  public Optional<Window> at(View view, long millis) {
    Checks.required(view, "view");
    if (view == View.NATURAL_DAY) {
      // 自然日按该日期最早存在的实际时刻分界，只依赖时区，无需尚未发布的班表。
      var zone = ZoneId.of(zoneId);
      var date = local(millis, zone).toLocalDate();
      var period = new FixedCalendar.Period(date.toString(),
          date.atStartOfDay(zone).toInstant().toEpochMilli(),
          date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli());
      return Optional.of(new Window(ref, view, date, period));
    }

    if (millis < startMillis() || millis >= expiresAtMillis()) return Optional.empty();
    var day = dayAt(millis);
    if (view == View.PRODUCTION_DAY) {
      var period = new FixedCalendar.Period(day.date().toString(), day.start(), day.end());
      return Optional.of(new Window(ref, view, day.date(), period));
    }
    return Optional.of(new Window(ref, view, day.date(), day.period(day.indexAt(millis))));
  }

  public Optional<Shift> shiftAt(long millis) {
    if (millis < startMillis() || millis >= expiresAtMillis()) return Optional.empty();
    var day = dayAt(millis);
    return Optional.of(day.shifts().get(day.indexAt(millis)));
  }

  private Day dayAt(long millis) {
    int low = 0;
    int high = days.size() - 1;
    while (low < high) {
      int mid = (low + high) >>> 1;
      if (millis < days.get(mid).end()) high = mid;
      else low = mid + 1;
    }
    return days.get(low);
  }

  /** 在切换点检查旧版左侧和新版右侧，返回会被切开的周期及各自版本。 */
  public List<Window> crossing(ProductionCalendar next, Set<View> views, long switchMillis) {
    if (!ref.spaceId().equals(next.ref.spaceId()))
      throw new PointContractException("/ref/spaceId", "SPACE_MISMATCH");
    var conflicts = new ArrayList<Window>();
    for (var view : views) {
      var old = at(view, Math.subtractExact(switchMillis, 1))
          .orElseThrow(() -> new PointContractException("/old/" + view, "CALENDAR_UNAVAILABLE"));
      var incoming = next.at(view, switchMillis)
          .orElseThrow(() -> new PointContractException("/next/" + view, "CALENDAR_UNAVAILABLE"));
      if (old.period().endMillis() != switchMillis) conflicts.add(old);
      if (incoming.period().startMillis() != switchMillis) conflicts.add(incoming);
    }
    return List.copyOf(conflicts);
  }

  public List<FixedCalendar.Period> periods() {
    var result = new ArrayList<FixedCalendar.Period>();
    for (var day : days)
      for (int i = 0; i < day.shifts().size(); i++) result.add(day.period(i));
    return List.copyOf(result);
  }
}
