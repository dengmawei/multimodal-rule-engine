package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.gewu.platform.plan.OperatorPlanAdmission.*;

/** 只读包服务按原包 Schema 规范化后的公共字段。旧包不解释这些字段，避免新宿主改变旧时钟。 */
final class ManagedRules {
  private final ExecutionPlan.NodeSpec spec;
  private final Target target;
  private final Assets assets;
  private final Fields config;
  private final Identity id;

  ManagedRules(ExecutionPlan.NodeSpec spec, Target target, Assets assets) {
    this.spec = spec;
    this.target = target;
    this.assets = assets;
    id = spec.resolved().nodeId();
    config = new Fields(spec.resolved().canonicalConfig().value(), path(id) + "/config");
  }

  String clock(ManagedProfile profile) {
    // 单事件时钟包可用封闭 Schema 明确只等事件进度。禁止为双时钟包推测默认截止策略。
    var policy = !config.value().values().containsKey("policy") && profile.clocks() == ManagedProfile.Clocks.EVENT_TIME
        ? RuntimeWindow.Policy.STRICT : config.choice("policy", RuntimeWindow.Policy.class);
    var domain = policy == RuntimeWindow.Policy.STRICT
        ? RuntimeWindow.Domain.EVENT_TIME : RuntimeWindow.Domain.RUNTIME_CLOCK;
    check(profile.supports(domain), "CLOCK_POLICY_MISMATCH", config.path + "/policy");
    if (profile.supports(RuntimeWindow.Domain.EVENT_TIME))
      check(target.progress().getOrDefault(id, RuntimeWindow.ProgressSource.NONE) != RuntimeWindow.ProgressSource.NONE,
          "TRUSTED_PROGRESS_REQUIRED", config.path + "/policy");
    if (profile.supports(RuntimeWindow.Domain.RUNTIME_CLOCK))
      check(target.reliableCutoff().contains(id), "RELIABLE_CUTOFF_REQUIRED", config.path + "/policy");
    return policy == RuntimeWindow.Policy.STRICT ? "等待可信事件进度" : "运行时钟截止，按已收计算";
  }

  record Window(RuntimeWindow.TimeSource timeSource, String alignment, long startMillis, long endMillis,
                String metric, String unit, AssetResourceRef calendar, ProductionCalendar.View view) {}

  Window window() {
    var fields = config.child("window");
    if (fields == null) return null;
    long start = fields.millis("startMillis");
    long end = fields.millis("endMillis");
    check(start < end, "INVALID_WINDOW", fields.path + "/endMillis");
    var calendar = fields.child("calendar");
    AssetResourceRef ref = null;
    ProductionCalendar.View view = null;
    if (calendar != null) {
      ref = reference(calendar, AssetResourceRef.Kind.PRODUCTION_CALENDAR);
      view = calendar.choice("view", ProductionCalendar.View.class);
      try {
        var original = document(calendar, ref, ResourceSnapshot.Kind.CALENDAR, "readCalendar");
        var resource = new MeteringResourceJsonCodec().readCalendar(original, ref, assets.access());
        var period = resource.at(view, start);
        check(period.isPresent() && period.get().period().startMillis() == start
            && period.get().period().endMillis() == end, "CALENDAR_WINDOW_MISMATCH", calendar.path);
      } catch (WireException invalid) {
        throw new Rejected(invalid.diagnostic().code(), calendar.path);
      } catch (PointContractException invalid) {
        throw new Rejected(invalid.code(), calendar.path + invalid.pointer());
      }
    }
    return new Window(fields.choice("timeSource", RuntimeWindow.TimeSource.class), fields.text("alignment"),
        start, end, fields.text("metric"), fields.text("unit"), ref, view);
  }

  /** 关联继承上游窗口，透传中间节点不能消掉窗口身份。禁止将未分窗读数混入同窗汇合。 */
  static void inherit(Identity id, List<Identity> upstream, Map<Identity, Window> windows) {
    Window current = windows.get(id);
    int count = 0;
    for (var source : upstream) {
      var actual = windows.get(source);
      if (actual == null) continue;
      count++;
      if (current == null) current = actual;
      String field = path(id) + "/config/window/";
      check(current.timeSource() == actual.timeSource(), "WINDOW_TIME_SOURCE_MISMATCH", field + "timeSource");
      check(current.alignment().equals(actual.alignment()), "WINDOW_ALIGNMENT_MISMATCH", field + "alignment");
      check(current.startMillis() == actual.startMillis(), "WINDOW_START_MISMATCH", field + "startMillis");
      check(current.endMillis() == actual.endMillis(), "WINDOW_END_MISMATCH", field + "endMillis");
      check(current.metric().equals(actual.metric()), "WINDOW_METRIC_MISMATCH", field + "metric");
      check(current.unit().equals(actual.unit()), "WINDOW_UNIT_MISMATCH", field + "unit");
      check(current.equals(actual), "WINDOW_CALENDAR_MISMATCH", field + "calendar");
    }
    check(count == 0 || count == upstream.size(), "WINDOW_INPUT_MISSING", path(id) + "/ports");
    if (current != null) windows.put(id, current);
  }

  String metering(String fallback, Map<Identity, Set<Identity>> meterKeys) {
    if (spec.resolved().operatorType().equals("gewu.industrial.meter-delta"))
      return meterDelta(meterKeys);
    var fields = config.child("metering");
    if (fields == null) {
      check(spec.resourceSnapshots().values().stream().noneMatch(s -> s.permittedActions().contains("readMetering")),
          "METERING_SELECTION_REQUIRED", config.path + "/metering");
      return fallback;
    }
    var ref = reference(fields, AssetResourceRef.Kind.METERING_SCOPE);
    var selected = fields.ids("selected");
    long start = fields.millis("startMillis");
    long end = fields.millis("endMillis");
    try {
      var original = document(fields, ref, ResourceSnapshot.Kind.RELATION, "readMetering");
      var scope = new MeteringResourceJsonCodec().readScope(original, ref, assets.access());
      String mode = fields.text("mode");
      if (mode.equals("SUM")) {
        scope.requireAdditive(selected, Set.copyOf(fields.ids("target")), start, end);
      } else {
        check(mode.equals("COLUMNS"), "METERING_MODE_INVALID", fields.path + "/mode");
        scope.columns(selected, start, end);
      }
      return ref.resourceId().value() + " 第 " + ref.version().value() + " 版，" + selected.size()
          + (mode.equals("SUM") ? " 块表互斥汇总" : " 块表分列核对");
    } catch (PointContractException invalid) {
      throw new Rejected(invalid.code(), fields.path + invalid.pointer());
    } catch (WireException invalid) {
      throw new Rejected(invalid.diagnostic().code(), fields.path);
    }
  }

  /** 表计差值逐表持有原始基准，不做跨表相加。计量点选择和倍率责任与包内绑定一致。 */
  private String meterDelta(Map<Identity, Set<Identity>> meterKeys) {
    var space = config.id("spaceId");
    check(space.equals(assets.access().spaceId()), "SPACE_MISMATCH", config.path + "/spaceId");
    var scopeId = config.id("scopeId");
    var version = config.text("scopeVersion");
    AssetResourceRef ref;
    try {
      ref = new AssetResourceRef(space, AssetResourceRef.Kind.METERING_SCOPE, scopeId, new Revision(version));
    } catch (IllegalArgumentException invalid) {
      throw new Rejected("VERSION_INVALID", config.path + "/scopeVersion");
    }
    var snapshot = spec.resourceSnapshots().get(ref.resourceId());
    check(snapshot != null && snapshot.kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
        && snapshot.permittedActions().contains("read"), "RESOURCE_ACTION_REQUIRED", config.path + "/scopeId");
    var codec = new MeteringResourceJsonCodec();
    try {
      var scope = codec.readScope(assets.documents().get(ref), ref, assets.access());
      String body = codec.writeScope(scope);
      check(PackageDigest.ofBytes(body.getBytes(StandardCharsets.UTF_8)).equals(snapshot.contentDigest())
          && new ConfigurationJsonCodec().canonicalize(body).value().equals(snapshot.description()),
          "RESOURCE_DIGEST_MISMATCH", config.path + "/scopeId");
      var direction = config.text("direction");
      var unit = config.text("unit");
      var owner = config.text("multiplierOwner");
      var points = new HashSet<Identity>();
      for (var point : scope.points()) {
        if (point.direction().name().equals(direction) && point.unit().equals(unit)
            && point.multiplierOwner().name().equals(owner))
          points.add(point.pointId());
      }
      check(!points.isEmpty(), "METER_SCOPE_INCOMPATIBLE", config.path + "/scopeId");
      meterKeys.put(id, Set.copyOf(points));
      return ref.resourceId().value() + " 第 " + ref.version().value() + " 版，逐表计算差值";
    } catch (PointContractException invalid) {
      throw new Rejected(invalid.code(), config.path + "/scopeVersion");
    } catch (WireException invalid) {
      throw new Rejected(invalid.diagnostic().code(), config.path + "/scopeVersion");
    }
  }

  private AssetResourceRef reference(Fields fields, AssetResourceRef.Kind kind) {
    var resourceId = fields.id("resourceId");
    String version = fields.text("version");
    try {
      return new AssetResourceRef(assets.access().spaceId(), kind, resourceId, new Revision(version));
    } catch (IllegalArgumentException invalid) {
      throw new Rejected("VERSION_INVALID", fields.path + "/version");
    }
  }

  private String document(Fields fields, AssetResourceRef ref, ResourceSnapshot.Kind kind, String action) {
    assets.access().requireReadable(ref);
    var snapshot = spec.resourceSnapshots().get(ref.resourceId());
    check(snapshot != null && snapshot.kind() == kind && snapshot.permittedActions().contains(action),
        "RESOURCE_ACTION_REQUIRED", fields.path + "/resourceId");
    String original = assets.documents().get(ref);
    check(original != null, "RESOURCE_VERSION_MISSING", fields.path + "/version");
    check(PackageDigest.ofBytes(original.getBytes(StandardCharsets.UTF_8)).equals(snapshot.contentDigest()),
        "RESOURCE_DIGEST_MISMATCH", fields.path + "/resourceId");
    return original;
  }

  private record Fields(ObjectValue value, String path) {
    Fields child(String key) {
      var item = value.values().get(key);
      if (item == null) return null;
      if (item instanceof ObjectValue object) return new Fields(object, path + "/" + key);
      throw new Rejected("OBJECT_REQUIRED", path + "/" + key);
    }

    String text(String key) {
      if (value.values().get(key) instanceof TextValue text && !text.value().isBlank()) return text.value();
      throw new Rejected("TEXT_REQUIRED", path + "/" + key);
    }

    <T extends Enum<T>> T choice(String key, Class<T> type) {
      String name = text(key);
      try { return Enum.valueOf(type, name); }
      catch (IllegalArgumentException invalid) { throw new Rejected("CHOICE_INVALID", path + "/" + key); }
    }

    long millis(String key) {
      String raw = text(key);
      try { return Long.parseLong(raw); }
      catch (NumberFormatException invalid) { throw new Rejected("MILLIS_INVALID", path + "/" + key); }
    }

    Identity id(String key) { return identity(value.values().get(key), path + "/" + key); }

    List<Identity> ids(String key) {
      if (!(value.values().get(key) instanceof ListValue items)) throw new Rejected("LIST_REQUIRED", path + "/" + key);
      var result = new ArrayList<Identity>();
      for (var item : items.values()) result.add(identity(item, path + "/" + key + "/" + result.size()));
      return List.copyOf(result);
    }

    private static Identity identity(PublicValue item, String path) {
      if (item instanceof TextValue text) {
        try { return new Identity(text.value()); }
        catch (IllegalArgumentException invalid) { throw new Rejected("IDENTITY_INVALID", path); }
      }
      throw new Rejected("IDENTITY_INVALID", path);
    }
  }
}
