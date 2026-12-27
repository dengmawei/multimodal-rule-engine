package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

import static io.gewu.examples.metershift.MeterRecords.*;

/** 资产侧授权并冻结原件。算子只读本次计划的版本、点集和完整续段，重启不查询当前班表。 */
record ReportCalendar(ProductionCalendar calendar, View view, long delay, Identity domain,
                      String unit, Set<String> points, Map<Identity, PackageDigest> dependencies) {
  private static final Set<String> FIELDS = Set.of("field", "spaceId", "scopeId", "scopeVersion",
      "direction", "unit", "calendarId", "calendarVersion", "view", "policy", "delayMillis");

  static String digest(String... parts) {
    return PackageDigest.ofBytes(String.join("\n", parts).getBytes(StandardCharsets.UTF_8)).value().substring(7);
  }

  static long validate(ObjectValue config) {
    if (!config.values().keySet().equals(FIELDS)) throw new IllegalArgumentException("REPORT_CONFIG_FIELDS");
    for (var key : FIELDS) {
      if (key.equals("delayMillis")) continue;
      if (!(config.values().get(key) instanceof TextValue t) || t.value().isBlank())
        throw new IllegalArgumentException("REPORT_TEXT_REQUIRED");
    }
    for (var key : List.of("spaceId", "scopeId", "calendarId", "field")) new Identity(string(config, key));
    new Revision(string(config, "scopeVersion"));
    new Revision(string(config, "calendarVersion"));
    View.valueOf(string(config, "view"));
    if (!"TIMELY".equals(string(config, "policy")) || string(config, "unit").length() > 32
        || !Set.of("IMPORT", "EXPORT").contains(string(config, "direction")))
      throw new IllegalArgumentException("REPORT_UNSUPPORTED_POLICY_OR_METER");

    if (!(config.values().get("delayMillis") instanceof DecimalValue delay))
      throw new IllegalArgumentException("REPORT_DELAY_REQUIRED");
    long millis = delay.value().longValueExact();
    if (millis < 0 || millis > 86_400_000) throw new IllegalArgumentException("REPORT_DELAY_RANGE");
    return millis;
  }

  static ReportCalendar bind(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    long delay = validate(config);
    var space = new Identity(string(config, "spaceId"));
    var ref = new AssetResourceRef(space, AssetResourceRef.Kind.PRODUCTION_CALENDAR,
        new Identity(string(config, "calendarId")), new Revision(string(config, "calendarVersion")));
    var scope = new AssetResourceRef(space, AssetResourceRef.Kind.METERING_SCOPE,
        new Identity(string(config, "scopeId")), new Revision(string(config, "scopeVersion")));
    var source = require(resources, ref, ResourceSnapshot.Kind.CALENDAR, "readCalendar");
    var meters = require(resources, scope, ResourceSnapshot.Kind.EXTERNAL_RESOURCE, "read");
    var published = readCalendar(child(source.description(), "published"), ref);
    var segments = rows(source.description(), "segments").stream().map(row -> readSegment(row, ref)).toList();
    CalendarSegment.verifyCoverage(published, segments);

    var body = meters.description();
    verify(body, scope);
    String unit = string(config, "unit");
    String direction = string(config, "direction");
    var points = new HashSet<String>();
    for (var point : rows(body, "points")) {
      if (direction.equals(string(point, "direction")) && unit.equals(string(point, "unit")))
        points.add(string(point, "pointId"));
    }
    if (points.isEmpty() || at(body, "startMillis") > published.startMillis()
        || at(body, "endMillis") < published.expiresAtMillis())
      throw new IllegalArgumentException("REPORT_SCOPE_MISMATCH");

    // 与表计差值的覆盖域逐字段一致，已处理的倍率不能在这里再乘。
    var domain = new Identity("meter-" + digest(space.value(), scope.resourceId().value(),
        scope.version().value(), direction, string(config, "field")));
    Math.addExact(published.expiresAtMillis(), delay);
    return new ReportCalendar(published, View.valueOf(string(config, "view")), delay, domain,
        unit, Set.copyOf(points), Map.of(source.resourceId(), source.contentDigest(),
            meters.resourceId(), meters.contentDigest()));
  }

  private static ResourceSnapshot require(Map<Identity, ResourceSnapshot> resources, AssetResourceRef ref,
                                          ResourceSnapshot.Kind kind, String permission) {
    var snapshot = resources.get(ref.resourceId());
    if (snapshot == null || !snapshot.resourceId().equals(ref.resourceId()) || snapshot.kind() != kind
        || !snapshot.permittedActions().contains(permission))
      throw new IllegalArgumentException("REPORT_RESOURCE_UNAVAILABLE");
    return snapshot;
  }

  private static void verify(ObjectValue body, AssetResourceRef expected) {
    var ref = child(body, "ref");
    if (!(body.values().get("formatVersion") instanceof DecimalValue v)
        || v.value().compareTo(BigDecimal.ONE) != 0
        || !expected.kind().name().equals(string(ref, "kind"))
        || !expected.spaceId().value().equals(string(ref, "spaceId"))
        || !expected.resourceId().value().equals(string(ref, "resourceId"))
        || !expected.version().value().equals(string(ref, "version")))
      throw new IllegalArgumentException("REPORT_RESOURCE_VERSION");
  }

  private static ObjectValue child(ObjectValue row, String key) {
    return (ObjectValue) row.values().get(key);
  }

  private static List<ObjectValue> rows(ObjectValue row, String key) {
    return list(row, key).stream().map(ObjectValue.class::cast).toList();
  }

  private static long at(ObjectValue row, String key) { return Long.parseLong(string(row, key)); }

  private static ProductionCalendar readCalendar(ObjectValue body, AssetResourceRef ref) {
    verify(body, ref);
    var days = rows(body, "days").stream().map(day -> new Day(LocalDate.parse(string(day, "date")),
        ((BooleanValue) day.values().get("replacement")).value(),
        rows(day, "shifts").stream().map(s -> new Shift(new Identity(string(s, "code")),
            string(s, "name"), Kind.valueOf(string(s, "kind")), at(s, "startMillis"), at(s, "endMillis"))).toList()
    )).toList();
    var marks = rows(body, "maintenance").stream()
        .map(s -> new Maintenance(at(s, "startMillis"), at(s, "endMillis"))).toList();
    return new ProductionCalendar(ref, string(body, "zoneId"), LocalTime.parse(string(body, "cutover")), days, marks);
  }

  private static CalendarSegment readSegment(ObjectValue row, AssetResourceRef ref) {
    verify(row, ref);
    var part = child(row, "calendar");
    var periods = rows(part, "periods").stream().map(p ->
        new FixedCalendar.Period(string(p, "periodId"), at(p, "startMillis"), at(p, "endMillis"))).toList();
    return new CalendarSegment(ref, new Identity(string(row, "segmentId")), at(row, "startMillis"),
        at(row, "endMillis"), new PackageDigest(string(row, "contentDigest")),
        new FixedCalendar(string(part, "zoneId"), periods));
  }

  Window window(long at) {
    return calendar.at(view, at).orElseThrow(() -> new IllegalStateException("REPORT_CALENDAR_EXPIRED"));
  }
}
