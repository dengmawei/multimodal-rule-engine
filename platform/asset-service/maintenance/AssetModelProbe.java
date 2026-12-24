import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.asset.AssetGraph.*;
import io.gewu.platform.asset.AssetModel.*;
import io.gewu.platform.asset.PointProduction.Decision;
import io.gewu.platform.asset.PointProduction.Publication;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PointEvent;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.SourceCatalog;
import java.nio.file.*;
import java.util.*;

/** 只在隔离空库演练，沿用前序双来源样本，所有断言均经打包后的资产服务回读。 */
class AssetModelProbe extends MultiRolePersistence {
  static AssetManagement service;

  static Asset asset(String id) {
    return service.directory(WRITE).assets().stream().filter(a -> a.assetId().equals(id)).findFirst().orElseThrow();
  }

  static void change(Edge edge, boolean active) {
    var expected = service.directory(WRITE).directoryRevision();
    var preview = service.relation(WRITE, expected, edge, active, false);
    var unit = preview.impacts().stream().filter(i -> i.groupId().equals("U01")).findFirst().orElseThrow();
    equal(List.of("1", "2"), unit.snapshots().stream().map(Reference::revision).toList());
    equal(expected, service.directory(WRITE).directoryRevision());
    equal(preview, service.relation(WRITE, expected, edge, active, true));
    reject("ASSET_REVISION_CONFLICT", () -> service.relation(WRITE, expected, edge, !active, true));
    System.out.println(edge + " active=" + active + " impacts=" + preview.impacts());
  }

  public static void main(String[] args) throws Exception {
    var properties = new Properties();
    try (var input = Files.newInputStream(Path.of(args[0]))) {
      properties.load(input);
    }
    var source = new MysqlDataSource();
    source.setURL(properties.getProperty("jdbc.url"));
    source.setUser(properties.getProperty("jdbc.username"));
    source.setPassword(properties.getProperty("jdbc.password"));
    var catalog = new AssetCatalog(source);
    service = catalog.management();
    if (args.length == 3) {
      PointCommitProbe.run(service, args[1], args[2]);
      return;
    }

    var local = register(catalog, Path.of(args[1]), "local", "D061", "D063", "D064");
    for (var id : List.of("P061", "P063", "P064", "unitMeter"))
      service.asset(WRITE, id, "0", id, "pump", "1", List.of(
          new Inherited("pump.inlet", id + ".inlet"), new Inherited("pump.outlet", id + ".outlet")));
    var rows = new ArrayList<AssetPairing.Row>();
    for (var key : List.of("061.inlet", "061.outlet", "063.inlet", "063.outlet", "064.inlet")) {
      String device = "D" + key.substring(0, 3);
      rows.add(new AssetPairing.Row(local, device, key.substring(4), "local.D" + key,
          "P" + key.substring(0, 3), "P" + key, "1"));
    }
    var checks = service.preflight(WRITE, rows);
    equal(Collections.nCopies(5, "ADD"), checks.stream().map(AssetPairing.Check::code).toList());
    for (int i = 0; i < 3; i++) {
      var row = rows.get(i);
      service.bind(WRITE, row.assetId(), i == 1 ? "2" : "1", row.businessPointId(), local,
          row.acquisitionPointId(), row.deviceId(), checks.get(i).fieldPath());
    }
    equal(List.of("UNCHANGED", "UNCHANGED", "UNCHANGED", "ASSET_REVISION_CONFLICT", "ADD"),
        service.preflight(WRITE, rows).stream().map(AssetPairing.Check::code).toList());
    reject("SOURCE_OCCUPIED", () -> service.bind(WRITE, "P064", "1", "P064.inlet", local,
        "local.D061.inlet", "D061", "properties.inlet"));
    equal("1", asset("P064").revision());

    service.members(WRITE, "U01", "0", List.of("P061"));
    service.members(WRITE, "GA", "0", List.of("P061", "P063"));
    service.freeze(WRITE, "U01", "1", "pump.inlet", "1");
    var original = service.directory(WRITE).groups().stream()
        .filter(g -> g.groupId().equals("U01")).findFirst().orElseThrow();
    var ref = original.snapshots().get(0).contract();
    var before = service.read(WRITE, ref);
    var old = asset("P061");
    service.publish(WRITE, new ReleaseRequest("pump", "1",
        List.of(new Spec("pump.speed", "转速", "speed", "FLOAT64", "rpm")),
        List.of(new Attribute("ratedPower", "FLOAT64", "kW")), false));
    var upgrade = new Upgrade("P061", "3", "2", List.of(new Inherited("pump.speed", "P061.speed")));
    var plan = service.upgrade(WRITE, upgrade, false);
    equal(List.of("GA", "U01"), plan.affectedGroups());
    equal(List.of("P061.inlet", "P061.outlet"), plan.retainedBindings());
    equal(old, asset("P061"));
    equal(plan, service.upgrade(WRITE, upgrade, true));
    System.out.println(plan);
    equal(old.points(), asset("P061").points().subList(0, 2));
    equal("1", service.directory(WRITE).inheritedRevisions().get("P063"));
    reject("ASSET_REVISION_CONFLICT", () -> service.upgrade(WRITE, upgrade, true));
    reject("EXTENSION_DISABLED", () -> service.extend(WRITE, "P061", "4",
        new Extension("x", "备注", "note", "STRING", "text")));
    service.extend(WRITE, "P063", "2", new Extension("localSpeed", "转速", "speed", "FLOAT64", "rpm"));
    reject("EXTENSION_CONFLICT", () -> service.upgrade(WRITE,
        new Upgrade("P063", "3", "2", List.of(new Inherited("pump.speed", "P063.speed"))), true));

    var roles = Map.of("inlet", "pump.inlet", "outlet", "pump.outlet");
    reject("ATTRIBUTE_MISSING", () -> service.freezeModel(WRITE, "U01", "3", "2", "pump", roles));
    service.confirm(WRITE, "P061", "4", Map.of("ratedPower", "75"));
    var first = service.freezeModel(WRITE, "U01", "4", "2", "pump", roles).contract();
    var frozen = service.readModel(WRITE, first);
    equal(new PublicValue.Float64Value(75),
        frozen.content().members().get(id("P061")).attributes().get(id("ratedPower")).value());

    change(new Edge(Relation.TREE, "U01", "line", "GA"), true);
    change(new Edge(Relation.PART, "P061", "motor", "P063"), true);
    equal(asset("P063").points(), service.parts(WRITE, "P061").get(0).points());
    reject("POINT_NOT_FOUND", () -> service.bind(WRITE, "P061", "5", "P063.inlet", local,
        "local.D064.inlet", "D064", "properties.inlet"));
    change(new Edge(Relation.GROUP_POINT, "U01", "meter", "unitMeter"), true);
    change(new Edge(Relation.PRODUCTION, "P061", "feed", "P064"), true);
    var secondPath = new Edge(Relation.PRODUCTION, "P063", "feed", "P064");
    change(secondPath, true);
    var graph = service.graph(WRITE, "U01");
    equal(new Scope(List.of("P061"), List.of("P061", "P063"), List.of("P061", "P063", "P064")), graph.scope());
    equal("unitMeter", graph.groupPoints().get(0).owner());
    change(secondPath, false);
    equal(graph.scope(), service.graph(WRITE, "U01").scope());
    service.confirm(WRITE, "P061", "5", Map.of("ratedPower", "80"));
    var last = service.freezeModel(WRITE, "U01", "5", "3", "pump", roles).contract();
    equal(new AssetManagement.ModelDifference(List.of(), List.of(), List.of("P061"), List.of(), false),
        service.compareModels(WRITE, first, last));
    verifySourceRename(catalog, local);
    verifyProduction(local);
    verifyMutualChange();
    verifyIndependentBranches();
    equal(frozen, service.readModel(WRITE, first));
    equal(before, service.read(WRITE, ref));
    equal(List.of(), service.compareCurrent(WRITE, ref).difference().bindingChanges());
    System.out.println("PASS five rows, three selected, retained bindings, graph " + graph.scope()
        + " frozen " + first + " delta " + service.compareModels(WRITE, first, last));
  }

  /** 来源同步只拥有采集展示名，确认和幂等重投均不可修改已升级实例、绑定或集合。 */
  private static void verifySourceRename(AssetCatalog catalog, Origin local) {
    var before = service.directory(WRITE);
    var stream = catalog.directory(GRANT, SPACE, id(local.streamId()), new Revision(local.streamRevision()),
        new Revision(local.parserRevision()), null, 100).stream();
    var sync = catalog.synchronization();
    for (int i = 1; i <= 2; i++) {
      var name = "采集设备 " + i;
      var entries = stream.fields().stream().map(field ->
          new SourceCatalog.Entry(id("D061"), name, field.pointCode().value(), field)).toList();
      var batch = SourceBatch.local(SourceCatalog.Source.of(stream.ref()), rev(i), entries);
      var preview = sync.preview(GRANT, stream, CatalogSync.Method.CSV, batch);
      var expected = i == 1 ? CatalogSync.State.MATCH : CatalogSync.State.RENAME;
      equal(List.of(expected, expected), preview.rows().stream().filter(row -> row.deviceId().equals("D061"))
          .map(CatalogSync.Change::state).toList());
      var confirmed = sync.confirm(GRANT, stream, rev(i), Optional.empty(), Map.of());
      equal(true, confirmed.confirmed());
      equal(confirmed, sync.confirm(GRANT, stream, rev(i), Optional.empty(), Map.of()));
    }
    var after = service.directory(WRITE);
    equal(before.directoryRevision(), after.directoryRevision());
    equal(before.attributes(), after.attributes());
    equal(before.inheritedRevisions(), after.inheritedRevisions());
    equal(List.copyOf(before.assets()), List.copyOf(after.assets()));
    equal(List.copyOf(before.groups()), List.copyOf(after.groups()));
    System.out.println("PASS D061 MATCH -> RENAME, idempotent confirmation, assets and groups unchanged");
  }

  static void verifyIndependentBranches() {
    // pressure 规则已有 inlet → dp，再添加 dp → outlet 和另一入口 → 另一输出。
    // 按规则名称会误报自环，按点则只有第一支的上游经过已绑定的 dp。
    var registry = service.production();
    var dp = new PointProduction.Key("P064", "P064.dp");
    var direct = new PointProduction.Key("P061", "P061.outlet");
    var first = new PointProduction.Write(new PointProduction.Key("P064", "P064.outlet"), "outlet",
        "FLOAT64", "MPa", false, "left", "value", "1",
        List.of(new PointProduction.Input(dp, PointProduction.Kind.TRIGGER, "dp")));
    var second = new PointProduction.Write(new PointProduction.Key("P064", "P064.extra"), "extra",
        "FLOAT64", "MPa", true, "right", "value", "1",
        List.of(new PointProduction.Input(direct, PointProduction.Kind.STATE, "outlet")));
    var plan = new PointProduction.Plan("pressure", "7", service.directory(WRITE).directoryRevision(),
        List.of(first, second));
    equal(List.of(), registry.preview(WRITE, plan).issues());
    var owner = new Publication(SPACE.value(), "branches", plan);
    equal("RESERVED", registry.reserve(WRITE, owner));
    equal("BOUND", registry.decide(WRITE, owner, Decision.COMMITTED));
    equal(2, registry.detail(WRITE, first.point()).upstream().size());
    equal(1, registry.detail(WRITE, second.point()).upstream().size());
    equal(first.point(), registry.detail(WRITE, dp).downstream().get(0).to());
    System.out.println("PASS independent branches BOUND, upstream depths 2 and 1");
  }

  static String reserve(PointProduction registry, String request, PointProduction.Change change) {
    return registry.reserve(WRITE, new Publication(SPACE.value(), request, change));
  }

  static PointProduction.Change replacement(String side, String revision) {
    String other = side.equals("inlet") ? "outlet" : "inlet";
    var dependency = new PointProduction.Input(new PointProduction.Key("unitMeter", "unitMeter." + other),
        side.equals("inlet") ? PointProduction.Kind.TRIGGER : PointProduction.Kind.STATE, other);
    var output = new PointProduction.Write(new PointProduction.Key("unitMeter", "unitMeter." + side),
        side, "FLOAT64", "MPa", false, "publish", "value", "2", List.of(dependency));
    return new PointProduction.Change(new PointProduction.Plan(side, "2", revision, List.of(output)),
        "base." + side, io.gewu.platform.contracts.PackageDigest.ofBytes(new byte[]{2}));
  }

  /** 两个已绑定输出从同一修订出发，各自单独合法。用真实事务次序验证互加，不能靠未绑定或写点冲突拒绝。 */
  static void verifyMutualChange() throws Exception {
    var registry = service.production();
    var sides = List.of("inlet", "outlet");
    var owners = new HashMap<String, Publication>();
    for (var side : sides) {
      var input = new PointProduction.Input(new PointProduction.Key("P061", "P061." + side),
          PointProduction.Kind.VALUE, side);
      var output = new PointProduction.Write(new PointProduction.Key("unitMeter", "unitMeter." + side),
          side, "FLOAT64", "MPa", false, "publish", "value", "1", List.of(input));
      var plan = new PointProduction.Plan(side, "1", service.directory(WRITE).directoryRevision(), List.of(output));
      var owner = new Publication(SPACE.value(), "base." + side, plan);
      owners.put(side, owner);
      equal("RESERVED", registry.reserve(WRITE, owner));
      equal("BOUND", registry.decide(WRITE, owner, Decision.COMMITTED));
    }

    var revision = service.directory(WRITE).directoryRevision();
    for (var side : sides) equal(List.of(), registry.previewChange(WRITE, replacement(side, revision)).issues());
    var gate = new java.util.concurrent.CyclicBarrier(2);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    var results = new TreeMap<String, java.util.concurrent.Future<String>>();
    String winner = null;
    try {
      for (var side : sides) results.put(side, pool.submit(() -> {
        gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
        try {
          return reserve(registry, "change." + side, replacement(side, revision));
        } catch (io.gewu.platform.json.WireException rejected) {
          return rejected.diagnostic().code();
        }
      }));
      for (var side : sides) {
        var result = results.get(side).get(20, java.util.concurrent.TimeUnit.SECONDS);
        if (result.equals("RESERVED")) {
          if (winner != null) throw new AssertionError("both reserved");
          winner = side;
        } else equal("STALE_DIRECTORY", result);
      }
    } finally {
      pool.shutdownNow();
    }

    String first = Objects.requireNonNull(winner);
    String second = sides.get(1 - sides.indexOf(first));
    String request = "change." + first;
    var old = replacement(first, revision);
    var point = old.plan().writes().get(0).point();
    equal("RESERVED", reserve(registry, request, old));
    reject("REQUEST_CONFLICT", () -> reserve(registry, request,
        new PointProduction.Change(old.plan(), old.previousRequest(), null)));
    var pending = registry.detail(WRITE, point);
    equal("1", pending.bindingRevision());
    equal(List.of("BOUND", "RESERVED"), pending.upstream().stream().filter(e -> e.to().equals(point))
        .map(PointProduction.Edge::phase).toList());
    var retry = replacement(second, pending.directoryRevision());
    var cycle = registry.previewChange(WRITE, retry);
    equal(List.of("DEPENDENCY_CYCLE"), cycle.issues());
    equal(2, cycle.cycle().size());
    equal(Set.of(PointProduction.Kind.TRIGGER, PointProduction.Kind.STATE),
        Set.of(cycle.cycle().get(0).kind(), cycle.cycle().get(1).kind()));
    equal(cycle.cycle().get(0).from(), cycle.cycle().get(1).to());
    equal(cycle.cycle().get(1).from(), cycle.cycle().get(0).to());
    reject("DEPENDENCY_CYCLE", () -> reserve(registry, "retry." + second, retry));
    System.out.println("R" + revision + " both previews clear -> " + first + " RESERVED -> " + second
        + " STALE_DIRECTORY -> " + tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(cycle));

    var read = new AssetManagement.Access(WRITE.space(), false, Long.MAX_VALUE);
    equal(List.of(), registry.detail(read, point).upstream());
    equal(List.of(), registry.detail(read, point).downstream());
    reject("SCOPE_DENIED", () -> registry.previewChange(read, retry));
    equal("RELEASED", registry.decide(WRITE, new Publication(SPACE.value(), request, old), Decision.ABORTED));
    equal(1, registry.detail(WRITE, point).upstream().size());
    var change = replacement(second, service.directory(WRITE).directoryRevision());
    var activated = new Publication(SPACE.value(), "retry." + second, change);
    equal("RESERVED", registry.reserve(WRITE, activated));
    equal("BOUND", registry.decide(WRITE, activated, Decision.COMMITTED));
    equal("BOUND", registry.decide(WRITE, activated, Decision.COMMITTED));
    equal("SUPERSEDED", registry.query(WRITE, owners.get(second)));
    reject("POINT_WRITE_DENIED", () -> registry.boundWrites(WRITE, owners.get(second)));
    var bound = registry.detail(WRITE, change.plan().writes().get(0).point());
    equal("2", bound.bindingRevision());
    equal(2, bound.upstream().size());
    equal(1, registry.detail(WRITE, point).downstream().size());
    reject("DEPENDENCY_CYCLE", () -> reserve(registry, "late",
        replacement(first, bound.directoryRevision())));
    System.out.println("PASS release -> " + second + " BOUND R" + bound.directoryRevision()
        + " -> reverse blocked, read-only paths hidden");
  }

  static void verifyProduction(Origin local) throws Exception {
    var registry = service.production();
    var key = new PointProduction.Key("P064", "P064.dp");
    var input = new PointProduction.Input(new PointProduction.Key("P061", "P061.inlet"),
        PointProduction.Kind.TRIGGER, "inlet");
    var output = new PointProduction.Write(key, "dp", "FLOAT64", "MPa", true,
        "publish", "delta", "1", List.of(input));
    var revision = service.directory(WRITE).directoryRevision();
    var plan = new PointProduction.Plan("pressure", "7", revision, List.of(output));
    var back = new PointProduction.Write(input.point(), "inlet", "FLOAT64", "MPa", false, "back",
        "delta", "1", List.of(new PointProduction.Input(key, PointProduction.Kind.VALUE, "dp")));
    var cyclic = new PointProduction.Plan("pressure", "7", revision, List.of(output, back));
    var blocked = registry.preview(WRITE, cyclic);
    equal(true, blocked.issues().containsAll(List.of("DEPENDENCY_CYCLE", "DIRECT_SOURCE")));
    equal(2, blocked.cycle().size());
    equal(true, blocked.cycle().stream().anyMatch(e -> e.kind() == PointProduction.Kind.TRIGGER));
    var independent = new PointProduction.Write(new PointProduction.Key("P064", "P064.outlet"), "outlet",
        "FLOAT64", "MPa", false, "branch", "value", "1", List.of(input));
    equal(List.of(), registry.preview(WRITE, new PointProduction.Plan("pressure", "7", revision,
        List.of(output, independent))).issues());
    System.out.println("PASS actual trigger cycle blocked, independent branch accepted");
    equal(List.of(), registry.preview(WRITE, plan).issues());
    equal(revision, service.directory(WRITE).directoryRevision());
    var delayed = new Publication(SPACE.value(), "delayed", plan);
    equal("RELEASED", registry.decide(WRITE, delayed, Decision.ABORTED));
    equal("RELEASED", registry.reserve(WRITE, delayed));
    equal(revision, service.directory(WRITE).directoryRevision());
    var cancelled = new Publication(SPACE.value(), "cancelled", plan);
    reject("REQUEST_NOT_FOUND", () -> registry.boundWrites(WRITE, cancelled));
    reject("POINT_NOT_FOUND", () -> registry.detail(WRITE, key));
    equal("RESERVED", registry.reserve(WRITE, cancelled));
    var held = service.directory(WRITE).directoryRevision();
    equal("RESERVED", registry.decide(WRITE, cancelled, Decision.UNKNOWN));
    reject("POINT_WRITE_DENIED", () -> registry.boundWrites(WRITE, cancelled));
    reject("POINT_NOT_FOUND", () -> registry.detail(WRITE, key));
    var altered = new Publication(SPACE.value(), "cancelled", new PointProduction.Plan(
        "pressure", "8", revision, List.of(output)));
    reject("REQUEST_CONFLICT", () -> registry.decide(WRITE, altered, Decision.ABORTED));
    reject("POINT_PRODUCER_CONFLICT", () -> service.bind(WRITE, "P061", asset("P061").revision(),
        "P061.inlet", null, null, null, null));
    reject("POINT_PRODUCER_CONFLICT", () -> service.upgrade(WRITE,
        new Upgrade("P064", asset("P064").revision(), "2",
            List.of(new Inherited("pump.speed", "P064.speed"))), true));
    reject("POINT_PRODUCER_CONFLICT", () -> service.asset(WRITE, "P065", "0", "extra", "pump", "2",
        List.of(new Inherited("pump.inlet", "P065.inlet"), new Inherited("pump.outlet", "P065.outlet"),
            new Inherited("pump.speed", "P064.dp"))));
    reject("POINT_PRODUCER_CONFLICT", () -> service.extend(WRITE, "P064", asset("P064").revision(),
        new Extension("P064.other", "压差", "dp", "FLOAT64", "MPa")));
    reject("POINT_PRODUCER_CONFLICT", () -> service.extend(WRITE, "unitMeter", asset("unitMeter").revision(),
        new Extension("P064.dp", "压差", "other", "FLOAT64", "MPa")));
    var alias = new PointProduction.Write(new PointProduction.Key("P064", "P064.other"), "dp",
        "FLOAT64", "MPa", true, "publish", "delta", "1", List.of(input));
    var other = new Publication(SPACE.value(), "alias",
        new PointProduction.Plan("pressure", "8", held, List.of(alias)));
    reject("CREATE_CONFLICT", () -> registry.reserve(WRITE, other));
    equal(held, service.directory(WRITE).directoryRevision());
    equal("RELEASED", registry.decide(WRITE, cancelled, Decision.ABORTED));
    equal("RELEASED", registry.reserve(WRITE, cancelled));
    reject("POINT_WRITE_DENIED", () -> registry.boundWrites(WRITE, cancelled));
    reject("DECISION_CONFLICT", () -> registry.decide(WRITE, cancelled, Decision.COMMITTED));
    equal(false, asset("P064").points().stream().anyMatch(p -> p.pointCode().equals("dp")));

    var next = new PointProduction.Plan("pressure", "7", service.directory(WRITE).directoryRevision(),
        List.of(output));
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    var gate = new java.util.concurrent.CyclicBarrier(2);
    var contenders = new ArrayList<java.util.concurrent.Future<String>>();
    try {
      for (var request : List.of("first", "second")) contenders.add(pool.submit(() -> {
        gate.await();
        try {
          equal("RESERVED", registry.reserve(WRITE, new Publication(SPACE.value(), request, next)));
          return request;
        } catch (io.gewu.platform.json.WireException conflict) {
          equal("STALE_DIRECTORY", conflict.diagnostic().code());
          return "";
        }
      }));
      var winners = new ArrayList<String>();
      for (var contender : contenders) {
        var result = contender.get(20, java.util.concurrent.TimeUnit.SECONDS);
        if (!result.isEmpty()) winners.add(result);
      }
      equal(1, winners.size());
      var owner = new Publication(SPACE.value(), winners.get(0), next);
      equal("RESERVED", registry.reserve(WRITE, owner));
      var branch = new Publication(SPACE.value(), "branch", new PointProduction.Plan(
          "other", "1", service.directory(WRITE).directoryRevision(), List.of(independent)));
      equal("RESERVED", registry.reserve(WRITE, branch));
      equal("BOUND", registry.decide(WRITE, owner, Decision.COMMITTED));
      equal("RELEASED", registry.decide(WRITE, branch, Decision.ABORTED));
      equal("UNBOUND", registry.detail(WRITE, independent.point()).source());
      equal("BOUND", registry.decide(WRITE, owner, Decision.COMMITTED));
      equal("BOUND", registry.reserve(WRITE, owner));
      equal(next.writes(), registry.boundWrites(WRITE, owner));
      reject("DECISION_CONFLICT", () -> registry.decide(WRITE, owner, Decision.ABORTED));
      reject("REQUEST_CONFLICT", () -> registry.reserve(WRITE, new Publication(SPACE.value(), owner.requestId(), plan)));
      equal(1L, asset("P064").points().stream().filter(p -> p.pointCode().equals("dp")).count());
      equal("BOUND", registry.detail(WRITE, key).source());
      var events = new ArrayList<PointActivity.Event>();
      for (String value : List.of("0.65", "0.80", "0.75", "0.75", "0.85")) {
        int n = events.size() + 1;
        events.add(new PointActivity.Event(n, "s" + n, "2026-12-23T00:00:0" + n + "Z", value, null, null));
      }
      var cursors = List.of(
          new PointActivity.Cursor("live", PointActivity.Mode.RESIDENT, 0, 5, 0, 0),
          new PointActivity.Cursor("late", PointActivity.Mode.FIRST, 4, 5, 0, 0),
          new PointActivity.Cursor("return", PointActivity.Mode.RESTORED, 0, 5, 2, 5));
      var observation = new PointActivity.Window("1", 2, 1, "2026-12-23T00:00:06Z", events, cursors);
      reject("POINT_SOURCE_CHANGED", () -> registry.observe(WRITE, key, observation));
      reject("POINT_WRITE_DENIED", () -> registry.observe(WRITE, cancelled, key, observation));
      registry.observe(WRITE, owner, key, observation);
      registry.observe(WRITE, owner, key, observation);
      reject("STALE_POINT_WINDOW", () -> registry.observe(WRITE, owner, key,
          new PointActivity.Window("1", 1, 99, observation.observedAt(), events, cursors)));
      var readers = registry.detail(WRITE, key).activity().subscriptions();
      equal(List.of(5, 1, 5), readers.stream().map(PointActivity.Subscription::count).toList());
      equal(3, readers.get(2).recovered());
      events.add(new PointActivity.Event(6, "expired", "2026-12-23T00:00:20Z", null, "EXPIRED", input.point()));
      registry.observe(WRITE, owner, key,
          new PointActivity.Window("1", 2, 2, "2026-12-23T00:00:21Z", events, cursors));
      equal(input.point(), registry.detail(WRITE, key).activity().cause());
      equal("EXPIRED", registry.detail(WRITE, key).activity().invalidReason());
      System.out.println("PASS point subscriptions 5/1/5, restored 3, same-position replay and expiry cause");

      var target = new BusinessPointKey(SPACE, new Identity(key.assetId()), new Identity(key.businessPointId()));
      var cause = new BusinessPointKey(SPACE, new Identity(input.point().assetId()),
          new Identity(input.point().businessPointId()));
      var sample = java.time.Instant.parse("2026-12-23T00:00:22Z");
      var recovered = new PointEvent(target, new Revision("1"), 7, new Identity("restored"),
          sample.toString(), sample.toString(), sample.plusSeconds(15).toString(), "0.85", null, null);
      var offline = new PointEvent(target, new Revision("1"), 8, new Identity("offline"),
          sample.toString(), sample.plusSeconds(1).toString(), sample.plusSeconds(15).toString(),
          null, "SENSOR_OFFLINE", cause);
      registry.observeCommitted(WRITE, owner, key, 2, 3, sample, 7, List.of(recovered), List.of());
      equal("0.85", registry.detail(WRITE, key).activity().value());
      var page = List.of(recovered, offline);
      for (int i = 0; i < 2; i++)
        registry.observeCommitted(WRITE, owner, key, 2, 4, sample.plusSeconds(1), 8, page, List.of());
      var withdrawn = registry.detail(WRITE, key).activity();
      equal("SENSOR_OFFLINE", withdrawn.invalidReason());
      equal(sample.toString(), withdrawn.sampleTime());
      equal(input.point(), withdrawn.cause());
      equal(true, withdrawn.value() == null);
      reject("POINT_WRITE_DENIED", () -> registry.observeCommitted(WRITE, cancelled, key, 2, 5,
          sample.plusSeconds(1), 8, page, List.of()));
      System.out.println("PASS committed recovery, explicit withdrawal with original time, replay and revoked write");
      equal(1, registry.detail(WRITE, input.point()).downstream().size());
      var readonly = new AssetManagement.Access(WRITE.space(), false, Long.MAX_VALUE);
      equal(true, registry.detail(readonly, key).restricted());
      equal(List.of(), registry.detail(readonly, key).upstream());
      reject("SCOPE_DENIED", () -> registry.preview(readonly, next));
      reject("POINT_PRODUCER_CONFLICT", () -> service.bind(WRITE, "P064", asset("P064").revision(),
          "P064.dp", null, null, null, null));
      System.out.println("PASS point preview, cancellation, concurrent reservation, readback and redaction");
      competeWithDirectSource(local, input, pool);
    } finally {
      pool.shutdownNow();
    }
  }

  /** 同一预建点上，直报提交和正式发布竞争空间锁。无论调度顺序，都只能出现一个来源。 */
  private static void competeWithDirectSource(Origin local, PointProduction.Input input,
                                              java.util.concurrent.ExecutorService pool) throws Exception {
    var registry = service.production();
    var target = new PointProduction.Key("P064", "P064.inlet");
    var write = new PointProduction.Write(target, "inlet", "FLOAT64", "MPa", false,
        "publish", "value", "1", List.of(input));
    var plan = new PointProduction.Plan("feed", "1", service.directory(WRITE).directoryRevision(), List.of(write));
    var owner = new Publication(SPACE.value(), "race", plan);
    var revision = asset("P064").revision();
    var barrier = new java.util.concurrent.CyclicBarrier(2);
    var direct = pool.submit(() -> {
      barrier.await();
      try {
        service.bind(WRITE, "P064", revision, "P064.inlet", local, "local.D064.inlet", "D064", "properties.inlet");
        return true;
      } catch (io.gewu.platform.json.WireException conflict) {
        equal("POINT_PRODUCER_CONFLICT", conflict.diagnostic().code());
        return false;
      }
    });
    var virtual = pool.submit(() -> {
      barrier.await();
      try {
        equal("RESERVED", registry.reserve(WRITE, owner));
        return true;
      } catch (io.gewu.platform.json.WireException conflict) {
        equal("STALE_DIRECTORY", conflict.diagnostic().code());
        return false;
      }
    });
    var won = virtual.get(20, java.util.concurrent.TimeUnit.SECONDS);
    equal(!won, direct.get(20, java.util.concurrent.TimeUnit.SECONDS));
    if (won) equal("BOUND", registry.decide(WRITE, owner, Decision.COMMITTED));
    else reject("REQUEST_NOT_FOUND", () -> registry.query(WRITE, owner));
    var source = registry.detail(WRITE, target).source();
    equal(won ? "BOUND" : "DIRECT", source);
    System.out.println("PASS one winner for direct vs virtual " + source);
  }
}
