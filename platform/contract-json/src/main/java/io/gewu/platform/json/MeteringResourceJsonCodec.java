package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetResourceRef.Binding;
import io.gewu.platform.contracts.AssetResourceRef.ReadScope;
import io.gewu.platform.contracts.AssetResourceRef.Source;
import io.gewu.platform.contracts.ProductionCalendar.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/** 资产资源独立格式。只接收闭集字段，版本、倍率和毫秒按平台精确字符串传输。 */
public final class MeteringResourceJsonCodec {
  private static Map<String, Object> reference(AssetResourceRef ref) {
    return Map.of("spaceId", ref.spaceId(), "kind", ref.kind(),
        "resourceId", ref.resourceId(), "version", ref.version());
  }

  private static String write(Map<String, Object> body) {
    return JsonSupport.write(RecordWire.writeStable(body));
  }

  public String writeBinding(Binding binding) {
    return write(Map.of("formatVersion", 1, "ref", reference(binding.ref()),
        "source", binding.source(), "sourceId", binding.sourceId()));
  }

  public Binding readBinding(String json, AssetResourceRef expected, ReadScope scope) {
    var root = authorized(json, expected, scope, "source", "sourceId");
    return new Binding(expected, root.value("source", Source.class), root.value("sourceId", Identity.class));
  }

  public String writeScope(MeteringScope scope) {
    return write(Map.of("formatVersion", 1, "ref", reference(scope.ref()),
        "startMillis", scope.startMillis(), "endMillis", scope.endMillis(),
        "points", scope.points().stream().map(point -> Map.of(
            "pointId", point.pointId(), "direction", point.direction(), "unit", point.unit(),
            "multiplierOwner", point.multiplierOwner(), "multiplier", point.multiplier(),
            "objects", point.objects(), "exhaustive", point.exhaustive(), "includes", point.includes())).toList()));
  }

  public MeteringScope readScope(String json, AssetResourceRef expected, ReadScope scope) {
    var root = authorized(json, expected, scope, "startMillis", "endMillis", "points");
    return root.decode(r -> new MeteringScope(expected, r.millis("startMillis"), r.millis("endMillis"),
        r.list("points", p -> {
          p.fields("pointId", "direction", "unit", "multiplierOwner", "multiplier",
              "objects", "exhaustive", "includes");
          return new MeteringScope.Point(p.value("pointId", Identity.class),
              p.value("direction", MeteringScope.Direction.class), p.text("unit"),
              p.value("multiplierOwner", MeteringScope.MultiplierOwner.class),
              p.value("multiplier", BigDecimal.class), p.identities("objects"),
              p.value("exhaustive", Boolean.class), p.identities("includes"));
        })));
  }

  public String writeCalendar(ProductionCalendar calendar) {
    return write(Map.of("formatVersion", 1, "ref", reference(calendar.ref()),
        "zoneId", calendar.zoneId(), "cutover", calendar.cutover().toString(),
        "days", calendar.days().stream().map(day -> Map.of(
            "date", day.date().toString(), "replacement", day.replacement(),
            "shifts", day.shifts().stream().map(shift -> Map.of(
                "code", shift.code(), "name", shift.name(), "kind", shift.kind(),
                "startMillis", shift.startMillis(), "endMillis", shift.endMillis())).toList())).toList(),
        "maintenance", calendar.maintenance().stream().map(mark -> Map.of(
            "startMillis", mark.startMillis(), "endMillis", mark.endMillis())).toList()));
  }

  public ProductionCalendar readCalendar(String json, AssetResourceRef expected, ReadScope scope) {
    var root = authorized(json, expected, scope, "zoneId", "cutover", "days", "maintenance");
    return root.decode(r -> new ProductionCalendar(expected, r.text("zoneId"), LocalTime.parse(r.text("cutover")),
        r.list("days", d -> {
          d.fields("date", "replacement", "shifts");
          return new Day(LocalDate.parse(d.text("date")), d.value("replacement", Boolean.class),
              d.list("shifts", s -> {
                s.fields("code", "name", "kind", "startMillis", "endMillis");
                return new Shift(s.value("code", Identity.class), s.text("name"), s.value("kind", Kind.class),
                    s.millis("startMillis"), s.millis("endMillis"));
              }));
        }),
        r.list("maintenance", m -> {
          m.fields("startMillis", "endMillis");
          return new Maintenance(m.millis("startMillis"), m.millis("endMillis"));
        })));
  }

  public String writeSegment(CalendarSegment segment) {
    var calendar = segment.calendar();
    return write(Map.of("formatVersion", 1, "ref", reference(segment.ref()), "segmentId", segment.segmentId(),
        "startMillis", segment.startMillis(), "endMillis", segment.endMillis(),
        "contentDigest", segment.contentDigest(), "calendar", Map.of(
            "zoneId", calendar.zoneId(), "periods", calendar.periods().stream().map(period -> Map.of(
                "periodId", period.periodId(), "startMillis", period.startMillis(),
                "endMillis", period.endMillis())).toList())));
  }

  public CalendarSegment readSegment(String json, AssetResourceRef expected, ReadScope scope) {
    var root = authorized(json, expected, scope, "segmentId", "startMillis", "endMillis", "contentDigest", "calendar");
    return root.decode(r -> new CalendarSegment(expected, r.value("segmentId", Identity.class),
        r.millis("startMillis"), r.millis("endMillis"), r.value("contentDigest", PackageDigest.class),
        r.child("calendar").decode(c -> {
          c.fields("zoneId", "periods");
          var periods = c.node().get("periods");
          if (periods.isArray() && (periods.isEmpty() || periods.size() > FixedCalendar.MAX_PERIODS))
            throw new WireException("/calendar/periods", "FIXED_CALENDAR_PERIOD_LIMIT", "invalid segment size");
          return new FixedCalendar(c.text("zoneId"), c.list("periods", p -> {
            p.fields("periodId", "startMillis", "endMillis");
            return new FixedCalendar.Period(p.text("periodId"), p.millis("startMillis"), p.millis("endMillis"));
          }));
        })));
  }

  /** 先校验宿主授权和正文归属。授权失败时不解析成员或返回其字段诊断。 */
  private static Fields authorized(String json, AssetResourceRef expected, ReadScope scope, String... names) {
    if (scope == null || expected == null) throw new WireException("/ref", "SCOPE_DENIED", "read scope required");
    try {
      scope.requireReadable(expected);
      // 宿主按精确版本查无记录时传入 Java null。损坏的 JSON 与查无记录分开处理。
      if (json == null) scope.require(expected, null);
      var root = new Fields(JsonSupport.parse(json), "");
      var ref = root.child("ref");
      ref.fields("spaceId", "kind", "resourceId", "version");
      scope.require(expected, new AssetResourceRef(ref.value("spaceId", Identity.class),
          ref.value("kind", AssetResourceRef.Kind.class), ref.value("resourceId", Identity.class),
          ref.value("version", Revision.class)));

      var allowed = new HashSet<>(List.of(names));
      allowed.add("formatVersion");
      allowed.add("ref");
      JsonSupport.fields(root.node(), "", allowed, allowed);
      if (root.value("formatVersion", Integer.class) != 1)
        throw new WireException("/formatVersion", "UNSUPPORTED_VERSION", "unsupported resource version");
      return root;
    } catch (PointContractException failure) {
      throw new WireException(failure.pointer(), failure.code(), "resource reference rejected");
    }
  }

  /** 组合相对路径，避免在错误信息中回显资源正文。标量沿用现有平台校验。 */
  private record Fields(JsonNode node, String path) {
    Fields child(String name) {
      return new Fields(node.get(name), JsonSupport.child(path, name));
    }

    void fields(String... names) {
      var allowed = Set.of(names);
      JsonSupport.fields(node, path, allowed, allowed);
    }

    <T> T value(String name, Class<T> type) {
      return type.cast(RecordWire.read(node.get(name), type, JsonSupport.child(path, name)));
    }

    String text(String name) { return value(name, String.class); }
    long millis(String name) { return value(name, Long.class); }

    Set<Identity> identities(String name) {
      var ids = list(name, item -> new Identity(JsonSupport.string(item.node, item.path)));
      var unique = Set.copyOf(ids);
      if (ids.size() != unique.size()) throw new WireException(child(name).path, "duplicate identity");
      return unique;
    }

    <T> List<T> list(String name, Function<Fields, T> read) {
      var array = child(name);
      if (!array.node.isArray()) throw new WireException(array.path, "array required");
      var values = new ArrayList<T>();
      for (int i = 0; i < array.node.size(); i++)
        values.add(new Fields(array.node.get(i), array.path + "/" + i).decode(read));
      return values;
    }

    <T> T decode(Function<Fields, T> read) {
      try {
        return read.apply(this);
      } catch (WireException failure) {
        throw failure;
      } catch (PointContractException failure) {
        throw new WireException(path + failure.pointer(), failure.code(), "resource invariant violated");
      } catch (IllegalArgumentException | DateTimeException failure) {
        throw new WireException(path, "invalid resource value");
      }
    }
  }
}
