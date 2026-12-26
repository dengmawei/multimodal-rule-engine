package io.gewu.platform.json;

import static io.gewu.platform.contracts.AssetResourceRef.Kind.*;
import static io.gewu.platform.contracts.ProductionCalendar.View.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetResourceRef.ReadScope;
import io.gewu.platform.contracts.AssetResourceRef.Source;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.contracts.ValueType.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class MeteringResourceJsonCodecTest {
  private static final Identity PLANT = new Identity("plant");
  private static final AssetResourceRef V3 = new AssetResourceRef(
      PLANT, PRODUCTION_CALENDAR, new Identity("line"), new Revision("3"));
  private static final AssetResourceRef V4 = new AssetResourceRef(
      PLANT, PRODUCTION_CALENDAR, new Identity("line"), new Revision("4"));
  private static final AssetResourceRef METERS = new AssetResourceRef(
      PLANT, METERING_SCOPE, new Identity("workshop"), new Revision("1"));
  private static final ReadScope READ = new ReadScope(PLANT, Set.of(V3, V4, METERS));
  private static final long HOUR = 3_600_000;
  private final MeteringResourceJsonCodec codec = new MeteringResourceJsonCodec();

  private static String sample(String name) throws IOException {
    return Files.readString(Path.of("src/test/resources/metering-calendar/v1", name + ".json"));
  }

  private static long time(String local) {
    return OffsetDateTime.parse("2026-01-" + local + "+08:00").toInstant().toEpochMilli();
  }

  @Test void freezesBothSourcesAndKeepsAllOpenViewsVisibleAtSwitch() throws IOException {
    var inherited = codec.readBinding(sample("inherited"), V3, READ);
    var specified = codec.readBinding(sample("specified"), V4, READ);
    assertEquals(Source.ASSET_INHERITED, inherited.source());
    assertEquals(new Identity("lineA"), inherited.sourceId());
    assertEquals(Source.RULE_SPECIFIED, specified.source());
    assertEquals(new Identity("energy"), specified.sourceId());
    for (var binding : List.of(inherited, specified))
      assertEquals(binding, codec.readBinding(codec.writeBinding(binding), binding.ref(), READ));

    var old = codec.readCalendar(sample("calendar-v3"), inherited.ref(), READ);
    var edited = codec.readCalendar(sample("calendar-v4"), specified.ref(), READ);
    assertEquals(edited, codec.readCalendar(codec.writeCalendar(edited), V4, READ));
    assertThrows(UnsupportedOperationException.class, () -> old.days().get(0).shifts().clear());

    long night = time("18T02:00");
    long cut = time("18T08:00");
    assertEquals(LocalDate.of(2026, 1, 17), old.at(PRODUCTION_DAY, night).orElseThrow().date());
    assertEquals(LocalDate.of(2026, 1, 18), old.at(NATURAL_DAY, night).orElseThrow().date());
    assertEquals("night", old.shiftAt(night).orElseThrow().code().value());
    assertEquals(old.at(SHIFT, night), old.at(SHIFT, cut - 1));
    assertEquals(LocalDate.of(2026, 1, 18), old.at(PRODUCTION_DAY, cut).orElseThrow().date());
    assertEquals("day", old.shiftAt(cut).orElseThrow().code().value());
    assertEquals(time("18T20:00"), old.shiftAt(cut).orElseThrow().endMillis());
    assertEquals(time("18T21:00"), edited.shiftAt(cut).orElseThrow().endMillis());
    assertEquals(List.of(12L, 12L), hours(old));
    assertEquals(List.of(13L, 11L), hours(edited));
    assertEquals("night", edited.shiftAt(time("18T21:00")).orElseThrow().code().value());
    assertEquals("night", old.shiftAt(time("18T20:00")).orElseThrow().code().value());

    assertTrue(old.crossing(edited, Set.of(SHIFT, PRODUCTION_DAY), cut).isEmpty());
    assertEquals(List.of(NATURAL_DAY, NATURAL_DAY), old.crossing(edited, EnumSet.allOf(View.class), cut)
        .stream().map(ProductionCalendar.Window::view).toList());
    var affected = old.crossing(edited, EnumSet.allOf(View.class), time("18T19:00"));
    assertEquals(6, affected.size());
    assertEquals(List.of(V4), old.crossing(edited, Set.of(SHIFT), time("18T20:00"))
        .stream().map(ProductionCalendar.Window::ref).toList());
  }

  private static List<Long> hours(ProductionCalendar calendar) {
    return calendar.days().get(1).shifts().stream()
        .map(shift -> (shift.endMillis() - shift.startMillis()) / HOUR).toList();
  }

  @Test void keepsMaintenanceAndUnscheduledTimeAndOnlyExpiresDependentViews() throws IOException {
    var calendar = codec.readCalendar(sample("calendar-v4"), V4, READ);
    assertEquals(time("17T11:00"), calendar.maintenance().get(0).startMillis());
    assertEquals(calendar.at(SHIFT, time("17T10:59")), calendar.at(SHIFT, time("17T11:30")));
    long off = time("19T20:00");
    assertEquals(ProductionCalendar.Kind.UNSCHEDULED, calendar.shiftAt(off).orElseThrow().kind());
    assertNotEquals(calendar.at(SHIFT, off - 1), calendar.at(SHIFT, off));
    assertEquals(calendar.at(PRODUCTION_DAY, off - 1), calendar.at(PRODUCTION_DAY, off));
    long end = time("20T08:00");
    assertEquals(end, calendar.expiresAtMillis());
    assertTrue(calendar.at(SHIFT, end - 1).isPresent());
    assertTrue(calendar.at(SHIFT, end).isEmpty());
    assertTrue(calendar.at(PRODUCTION_DAY, end).isEmpty());
    assertTrue(calendar.at(NATURAL_DAY, end).isPresent());
    assertEquals("CALENDAR_UNAVAILABLE", assertThrows(PointContractException.class,
        () -> calendar.crossing(calendar, Set.of(SHIFT), end)).code());
  }

  @Test void validatesReplacementAndReferenceFailuresAtExactPointers() throws IOException {
    for (var error : JsonSupport.parse(sample("calendar-errors"))) {
      var body = JsonSupport.parse(sample("calendar-v4"));
      var path = error.path("path").stringValue();
      int slash = path.lastIndexOf('/');
      ((ObjectNode) body.at(path.substring(0, slash))).put(path.substring(slash + 1), error.path("value").stringValue());
      rejects(error.path("code").stringValue(), error.path("pointer").stringValue(),
          () -> codec.readCalendar(body.toString(), V4, READ));
    }
  }

  @Test void deniesMissingRevokedAndForeignBeforeDecodingMembersOrGrantingAuthority() throws IOException {
    var raw = sample("calendar-v3");
    for (var error : JsonSupport.parse(sample("access-errors"))) {
      var scope = new ReadScope(new Identity(error.get("spaceId").stringValue()),
          error.get("readable").booleanValue() ? Set.of(V3) : Set.of());
      var body = error.get("body").isNull() ? null : sample(error.get("body").stringValue());
      rejects(error.get("code").stringValue(), error.get("pointer").stringValue(),
          () -> codec.readCalendar(body, V3, scope));
    }
    rejects("SCOPE_DENIED", "/ref", () -> codec.readCalendar("invalid", V3, new ReadScope(PLANT, Set.of(V4))));
    rejects("SPACE_MISMATCH", "/ref/spaceId",
        () -> codec.readCalendar(raw, V3, new ReadScope(new Identity("other"), Set.of(V3))));
    rejects("RESOURCE_VERSION_MISMATCH", "/ref", () -> codec.readCalendar(raw, V4, READ));

    var binding = JsonSupport.parse(sample("inherited"));
    ((ObjectNode) binding).put("writeToken", "not-a-grant");
    rejects("WIRE_INVALID", "/writeToken", () -> codec.readBinding(binding.toString(), V3, READ));
    var calendar = JsonSupport.parse(raw);
    ((ObjectNode) calendar.get("ref")).remove("version");
    rejects("WIRE_INVALID", "/ref/version", () -> codec.readCalendar(calendar.toString(), V3, READ));
    rejects("WIRE_INVALID", "/formatVersion",
        () -> codec.readCalendar(raw.replace("\"formatVersion\": 1", "\"formatVersion\": \"1\""), V3, READ));
    rejects("WIRE_INVALID", "/days/0/shifts/0/startMillis",
        () -> codec.readCalendar(raw.replace("\"1768608000000\"", "1768608000000"), V3, READ));
  }

  @Test void resolvesWallTimeVectorsOnlyWithValidZoneOffsets() throws IOException {
    for (var row : JsonSupport.parse(sample("time-zones"))) {
      var zone = ZoneId.of(row.get("zoneId").stringValue());
      var wall = LocalDateTime.parse(row.get("wall").stringValue());
      var offset = row.get("offset").isNull() ? null : ZoneOffset.of(row.get("offset").stringValue());
      if (row.has("instant")) {
        assertEquals(Instant.parse(row.get("instant").stringValue()).toEpochMilli(),
            ProductionCalendar.boundary(zone, wall, offset));
      } else {
        var error = assertThrows(PointContractException.class, () -> ProductionCalendar.boundary(zone, wall, offset));
        assertEquals(row.get("code").stringValue(), error.code());
        assertEquals(row.get("pointer").stringValue(), error.pointer());
      }
    }
  }

  @Test void locatesInvalidHandoffsEvenWhenEachSegmentHasAValidDigest() throws IOException {
    var published = codec.readCalendar(sample("calendar-v3"), V3, READ);
    for (var row : JsonSupport.parse(sample("segment-errors"))) {
      var segments = new ArrayList<CalendarSegment>();
      for (var name : row.get("segments"))
        segments.add(codec.readSegment(sample(name.stringValue()), V3, READ));

      var change = row.path("replaceLast");
      if (change.isObject()) {
        var last = segments.remove(segments.size() - 1);
        var version = change.has("version") ? new Revision(change.get("version").stringValue()) : V3.version();
        var ref = new AssetResourceRef(PLANT, PRODUCTION_CALENDAR, V3.resourceId(), version);
        var id = change.has("segmentId") ? new Identity(change.get("segmentId").stringValue()) : last.segmentId();
        segments.add(CalendarSegment.of(ref, id, last.calendar()));
      }
      var error = assertThrows(PointContractException.class, () -> CalendarSegment.verifyCoverage(published, segments));
      assertEquals(row.get("code").stringValue(), error.code());
      assertEquals(row.get("pointer").stringValue(), error.pointer());
    }
  }

  @Test void totalRequiresIndependentExactTargetWhileReconciliationKeepsColumns() throws IOException {
    var scope = codec.readScope(sample("scope"), METERS, READ);
    assertEquals(scope, codec.readScope(codec.writeScope(scope), METERS, READ));
    long from = scope.startMillis();
    long to = scope.endMillis();
    var main = new Identity("M01");
    var left = new Identity("M11");
    var right = new Identity("M12");
    var a = new Identity("A");
    var b = new Identity("B");
    var c = new Identity("C");
    assertEquals(3, scope.columns(List.of(main, left, right), from, to).size());
    scope.requireAdditive(List.of(main), Set.of(a, b, c), from, to);
    scope.requireAdditive(List.of(left, right), Set.of(a, b), from, to);
    assertEquals("SCOPE_OUT_OF_RANGE", assertThrows(PointContractException.class,
        () -> scope.columns(List.of(main), from, to + 1)).code());

    for (var vector : JsonSupport.parse(sample("scope-errors"))) {
      var selected = ids(vector.path("selected"));
      var target = Set.copyOf(ids(vector.path("target")));
      assertEquals(selected, scope.columns(selected, from, to).stream().map(MeteringScope.Point::pointId).toList());
      var failure = assertThrows(PointContractException.class, () -> scope.requireAdditive(selected, target, from, to));
      assertEquals(vector.path("code").stringValue(), failure.code());
      assertEquals(vector.path("pointer").stringValue(), failure.pointer());
    }
  }

  private static List<Identity> ids(JsonNode array) {
    var ids = new ArrayList<Identity>();
    for (var item : array) ids.add(new Identity(item.stringValue()));
    return ids;
  }

  @Test void joinsLegacyBoundariesAndRejectsAlteredContent() throws IOException {
    var published = codec.readCalendar(sample("calendar-v3"), V3, READ);
    var parts = new ArrayList<CalendarSegment>();
    for (int i = 0; i < 3; i++) {
      var part = codec.readSegment(sample("part" + i), V3, READ);
      assertEquals(part, codec.readSegment(codec.writeSegment(part), V3, READ));
      parts.add(part);
    }
    assertEquals(published.periods(), CalendarSegment.verifyCoverage(published, parts));
    var periodType = new ObjectType(Map.of(
        "periodId", new FieldSpec(Primitive.STRING, true),
        "startMillis", new FieldSpec(Primitive.INT64, true), "endMillis", new FieldSpec(Primitive.INT64, true)));
    var legacyType = new ObjectType(Map.of(
        "zoneId", new FieldSpec(Primitive.STRING, true), "periods", new FieldSpec(new ArrayType(periodType), true)));
    var descriptor = new PublicValueJsonCodec().decode(sample("legacy"), legacyType);
    var legacy = FixedCalendar.read((PublicValue.ObjectValue) descriptor);
    assertEquals(parts.get(0).calendar(), legacy);
    assertEquals(parts.get(0).contentDigest(), legacy.contentDigest());
    for (long instant : List.of(time("17T08:00"), time("17T20:00"), time("18T02:00"), time("18T08:00") - 1))
      assertEquals(CalendarSegment.legacyAt(legacy, instant).orElseThrow(),
          published.at(SHIFT, instant).orElseThrow().period());
    assertTrue(CalendarSegment.legacyAt(legacy, time("18T08:00")).isEmpty());

    var tampered = sample("part0").replace("2026-01-17.1", "other");
    rejects("SEGMENT_DIGEST_MISMATCH", "/contentDigest", () -> codec.readSegment(tampered, V3, READ));
    var oversized = JsonSupport.parse(sample("part0"));
    var periods = ((ObjectNode) oversized.get("calendar")).putArray("periods");
    for (int i = 0; i < 1025; i++) {
      periods.addObject().put("periodId", "slot" + i).put("startMillis", Integer.toString(i))
          .put("endMillis", Integer.toString(i + 1));
    }
    rejects("FIXED_CALENDAR_PERIOD_LIMIT", "/calendar/periods",
        () -> codec.readSegment(oversized.toString(), V3, READ));
  }

  private static void rejects(String code, String pointer, Executable decode) {
    var error = assertThrows(WireException.class, decode).diagnostic();
    assertEquals(code, error.code());
    assertEquals(pointer, error.location().jsonPointer());
  }
}
