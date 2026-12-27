import static io.gewu.platform.asset.MeteringResources.LocationKind.*;
import static io.gewu.platform.contracts.AssetResourceRef.Kind.*;
import static io.gewu.platform.json.WorkbenchMessages.Origin.*;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.Inherited;
import io.gewu.platform.asset.AssetDirectory.Spec;
import io.gewu.platform.asset.MeteringResources.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetResourceRef.ReadScope;
import io.gewu.platform.contracts.ProductionCalendar.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.Draft;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.json.WorkbenchMessages.Origin;
import io.gewu.platform.json.WorkbenchMessages.Resource;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** 独立 JVM 通过打包的资产服务调用。样本与预期取自两份协议，旧版只负责建档及回退试读。 */
class MeteringProbe {
  static Identity id(String value) { return new Identity(value); }
  static final Identity SPACE = id("plant");
  static AssetResourceRef calendar(String name, String version) {
    return new AssetResourceRef(SPACE, PRODUCTION_CALENDAR, id(name), new Revision(version));
  }
  static final AssetResourceRef OLD = calendar("line", "3");
  static final AssetResourceRef NEW = calendar("line", "4");
  static final AssetResourceRef YEAR = calendar("annual", "7");
  static final AssetResourceRef MISSING = calendar("line", "5");
  static final AssetResourceRef SCOPE = new AssetResourceRef(SPACE, METERING_SCOPE, id("workshop"), new Revision("1"));
  static final ReadScope READ = new ReadScope(SPACE, Set.of(OLD, NEW, YEAR, SCOPE, MISSING));
  static final AssetManagement.Access WRITE = new AssetManagement.Access(SPACE, true, Long.MAX_VALUE);
  static final Location A = new Location(ASSET, id("A"));
  static final Location LINE = new Location(GROUP, id("lineA"));
  static final Location PEER = new Location(GROUP, id("peer"));
  static final Location PLANT = new Location(GROUP, id("plant"));
  static final GraphRef GRAPH = new GraphRef("plant", "energy", "8");
  static final GraphRef EDIT = new GraphRef("plant", "energy", "9");
  static final Use FIRST = new Use(GRAPH, id("shift"), A, id("publish"));
  static final Use COPY = new Use(EDIT, id("shift"), A, id("draft"));
  static final Use RUN = new Use(GRAPH, id("shift"), A, id("run"));
  static final Use ANNUAL = new Use(GRAPH, id("year"), A, id("replay"));
  static final Set<Identity> POINTS = Set.of(id("M01"), id("M11"), id("M12"), id("M13"),
      id("M14"), id("M15"), id("M16"));
  static final Grant GRANT = new Grant(WRITE, READ, Set.of(A, LINE, PEER, PLANT,
      new Location(ASSET, id("B")), new Location(ASSET, id("C"))), Set.of(GRAPH, EDIT), POINTS);
  static final MeteringResourceJsonCodec CODEC = new MeteringResourceJsonCodec();
  static AssetManagement management;
  static MeteringResources service;
  static Path samples;

  public static void main(String[] args) throws Exception {
    var properties = new Properties();
    try (var in = Files.newInputStream(Path.of(args[0]))) { properties.load(in); }
    var source = new MysqlDataSource();
    source.setURL(properties.getProperty("jdbc.url"));
    source.setUser(properties.getProperty("jdbc.username"));
    source.setPassword(properties.getProperty("jdbc.password"));
    management = new AssetCatalog(source).management();
    samples = Path.of(args[1], "contract-json/src/test/resources");
    String action = args[2];
    if (action.equals("seed")) seed();
    if (action.equals("legacy") || action.equals("seed")) {
      equal(3, management.directory(WRITE).assets().size());
      equal(3, management.directory(WRITE).groups().size());
      System.out.println("PASS old directory " + action);
      return;
    }

    service = management.resources();
    switch (action) {
      case "annual" -> service.publish(GRANT, "全年", annual());
      case "publish" -> publish();
      case "resume" -> resume();
      case "damaged" -> reject("SEGMENT_CONFLICT", MeteringProbe::resume);
      case "release" -> {
        service.release(GRANT, FIRST, OLD);
        service.release(GRANT, FIRST, OLD);
        equal(List.of(COPY), service.impacts(GRANT, OLD));
        service.release(GRANT, COPY, OLD);
        service.release(GRANT, RUN, NEW);
        service.release(GRANT, ANNUAL, YEAR);
        service.release(GRANT, FIRST, SCOPE);
      }
      case "restored" -> {
        equal(annual(), service.calendar(GRANT, YEAR));
        equal(List.of(), service.impacts(GRANT, OLD));
        equal(NEW, service.inherited(GRANT, A).ref());
        reject("RESOURCE_RELEASED", () -> service.holdCalendar(GRANT, FIRST, projection(OLD, ASSET_INHERITED), null));
      }
      default -> throw new AssertionError(action);
    }
    System.out.println("PASS " + action);
  }

  static void seed() {
    var names = POINTS.stream().map(Identity::value).sorted().toList();
    management.template(WRITE, "meter", "0", "电表", names.stream().map(n ->
        new Spec("t" + n, n, n, "FLOAT64", n.equals("M16") ? "Wh" : "kWh")).toList());
    for (String asset : List.of("A", "B", "C"))
      management.asset(WRITE, asset, "0", asset, "meter", "1", names.stream().map(n ->
          new Inherited("t" + n, asset.equals("A") ? n : asset + n)).toList());
    management.members(WRITE, "lineA", "0", List.of("A"));
    management.members(WRITE, "peer", "0", List.of("A"));
    management.members(WRITE, "plant", "0", List.of("C"));
  }

  static String fixture(String name) throws Exception {
    return Files.readString(samples.resolve("metering-calendar/v1/" + name + ".json"));
  }

  static void equal(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
  }

  static void reject(String code, Runnable action) {
    try { action.run(); }
    catch (RuntimeException failure) {
      String reason = failure instanceof WireException w ? w.diagnostic().code()
          : failure instanceof PointContractException p ? p.code() : failure.getMessage();
      if (!code.equals(reason)) throw failure;
      System.out.println("rejected " + reason);
      return;
    }
    throw new AssertionError("expected " + code);
  }

  static String revision() { return management.directory(WRITE).directoryRevision(); }
  static void set(Location location, AssetResourceRef ref) {
    service.setDefault(GRANT, revision(), location, Optional.ofNullable(ref));
  }

  static Resource projection(AssetResourceRef ref, Origin origin) {
    return new Resource("plant", ref.resourceId().value(), ref.version().value(), origin);
  }

  static Resource workbench(AssetResourceRef ref, Origin origin) throws Exception {
    var text = Files.readString(samples.resolve("workbench/v2/calendar.json"))
        .replace("\"demo\"", "\"plant\"").replace("\"shifts\"", "\"line\"")
        .replace("\"shift\"", "\"energy\"").replace("\"U01\"", "\"A\"")
        .replace("\"5\"", "\"" + ref.version().value() + "\"").replace("ASSET_INHERITED", origin.name());
    var draft = (Draft) new WorkbenchJsonCodec().read(text).data();
    equal(GRAPH, draft.graph());
    equal(projection(ref, origin), draft.calendar());
    return draft.calendar();
  }

  static void publish() throws Exception {
    var old = CODEC.readCalendar(fixture("calendar-v3"), OLD, READ);
    var next = CODEC.readCalendar(fixture("calendar-v4"), NEW, READ);
    var inherited = workbench(OLD, ASSET_INHERITED);
    var specified = workbench(NEW, RULE_SPECIFIED);
    var binding = CODEC.readBinding(fixture("inherited"), OLD, READ);
    service.publish(GRANT, "产线", old);
    service.publish(GRANT, "产线", old);
    reject("RESOURCE_VERSION_CONFLICT", () -> service.publish(GRANT, "覆盖", old));
    reject("CALENDAR_SOURCE_MISSING", () -> service.holdCalendar(GRANT, FIRST, inherited, null));
    set(LINE, OLD);
    equal(binding, service.holdCalendar(GRANT, FIRST, inherited, null));

    service.publish(GRANT, "产线", next);
    equal(List.of(FIRST), service.impacts(GRANT, OLD));
    var changes = service.changes(GRANT, OLD, NEW);
    equal(List.of(FIRST), changes.affected());
    equal(List.of("2026-01-18", "2026-01-19"),
        changes.dates().stream().map(change -> change.date().toString()).toList());
    equal(false, changes.maintenanceChanged());
    equal(false, changes.zoneOrCutoverChanged());
    equal(OLD, service.inherited(GRANT, A).ref());
    equal(CODEC.readBinding(fixture("specified"), NEW, READ), service.holdCalendar(GRANT, RUN, specified, null));
    equal(old, service.calendar(GRANT, OLD));
    var shifts = service.calendar(GRANT, NEW).days().get(1).shifts();
    equal(13 * 3600000L, shifts.get(0).endMillis() - shifts.get(0).startMillis());
    equal(11 * 3600000L, shifts.get(1).endMillis() - shifts.get(1).startMillis());
    equal(shifts.get(0).endMillis(), shifts.get(1).startMillis());
    equal(List.of(), service.conflicts(GRANT, FIRST, OLD, NEW, Set.of(View.SHIFT, View.PRODUCTION_DAY),
        1768694400000L));
    equal(1, service.conflicts(GRANT, FIRST, OLD, NEW, Set.of(View.SHIFT), 1768737600000L).size());
    equal(2, service.conflicts(GRANT, FIRST, OLD, NEW, Set.of(View.NATURAL_DAY), 1768694400000L).size());
    System.out.println("V3/V4 shared 08:00, 13+11 hours, reject 20:00 and open natural day");

    String stale = revision();
    set(PEER, NEW);
    reject("ASSET_REVISION_CONFLICT", () -> service.setDefault(GRANT, stale, PEER, Optional.empty()));
    reject("CALENDAR_SOURCE_AMBIGUOUS", () -> service.inherited(GRANT, A));
    set(A, NEW);
    equal(A, service.inherited(GRANT, A).source());
    set(A, null);
    set(PEER, null);
    set(LINE, null);
    management.relation(WRITE, revision(), new AssetGraph.Edge(AssetGraph.Relation.TREE,
        "plant", "line", "lineA"), true, true);
    set(PLANT, NEW);
    equal(new Resolved(NEW, PLANT), service.inherited(GRANT, A));
    reject("CALENDAR_SOURCE_MISMATCH", () -> service.holdCalendar(GRANT, COPY, inherited, null));
    reject("ORIGINAL_BINDING_MISSING", () -> service.holdCalendar(GRANT, COPY, inherited,
        new Use(GRAPH, FIRST.node(), A, id("unknown"))));
    equal(binding, service.holdCalendar(GRANT, COPY, inherited, FIRST));
    equal(binding, service.holdCalendar(GRANT, FIRST, inherited, null));
    reject("RESOURCE_HOLD_CONFLICT", () -> service.holdCalendar(GRANT, FIRST, specified, null));

    var hidden = new Grant(WRITE, READ, Set.of(A, PLANT, PEER), GRANT.graphs(), POINTS);
    equal(List.of(), service.impacts(hidden, OLD));
    equal(List.of(), service.changes(hidden, OLD, NEW).affected());
    reject("SCOPE_DENIED", () -> service.inherited(hidden, A));
    reject("SCOPE_DENIED", () -> service.holdCalendar(hidden, COPY, inherited, FIRST));
    reject("SCOPE_DENIED", () -> service.next(hidden, FIRST, OLD, null, 0, 0));
    var other = new Use(EDIT, FIRST.node(), A, id("fork"));
    reject("SCOPE_DENIED", () -> service.holdCalendar(hidden, other, inherited, FIRST));
    var revokedRule = new Grant(WRITE, READ, GRANT.locations(), Set.of(EDIT), POINTS);
    reject("SCOPE_DENIED", () -> service.holdCalendar(revokedRule, other, specified, RUN));
    reject("SCOPE_DENIED", () -> service.holdCalendar(revokedRule, RUN, specified, null));
    var expired = new Grant(new AssetManagement.Access(SPACE, true, 0), READ,
        GRANT.locations(), GRANT.graphs(), POINTS);
    reject("SCOPE_DENIED", () -> service.calendar(expired, NEW));
    var crossSpace = new Resource("other", "line", "4", RULE_SPECIFIED);
    reject("SCOPE_DENIED", () -> service.holdCalendar(GRANT, other, crossSpace, null));
    var revoked = new Grant(WRITE, new ReadScope(SPACE, Set.of(NEW)), GRANT.locations(), GRANT.graphs(), POINTS);
    reject("SCOPE_DENIED", () -> service.calendar(revoked, OLD));
    reject("SCOPE_DENIED", () -> service.calendar(revoked, MISSING));
    var readonly = new Grant(new AssetManagement.Access(SPACE, false, Long.MAX_VALUE), READ,
        GRANT.locations(), GRANT.graphs(), POINTS);
    reject("SCOPE_DENIED", () -> service.release(readonly, FIRST, OLD));
    reject("CALENDAR_VERSION_MISSING", () -> service.holdCalendar(GRANT, COPY, projection(MISSING, RULE_SPECIFIED), null));
    var late = new Use(EDIT, FIRST.node(), A, id("cancelled"));
    service.release(GRANT, late, NEW);
    reject("RESOURCE_RELEASED", () -> service.holdCalendar(GRANT, late, specified, null));
    metering();
    service.publish(GRANT, "全年", annual());
    service.holdCalendar(GRANT, ANNUAL, projection(YEAR, RULE_SPECIFIED), null);
    var head = service.next(GRANT, ANNUAL, YEAR, null, 1793145599999L, 1798761600000L);
    equal(PublishedSegments.Status.EXPIRING, head.status());
    equal(900, head.segment().calendar().periods().size());
    equal(cursor(), head.cursor());
    System.out.println("900 " + head.cursor());
  }

  static void metering() throws Exception {
    var scope = CODEC.readScope(fixture("scope"), SCOPE, READ);
    service.publish(GRANT, "车间", scope);
    equal(scope, service.scope(GRANT, SCOPE));
    var target = Set.of(id("A"), id("B"), id("C"));
    var total = new Selection(List.of(id("M01")), target, scope.startMillis(), scope.endMillis(), true);
    var pair = new Selection(List.of(id("M11"), id("M14")), target, scope.startMillis(), scope.endMillis(), true);
    var overlap = new Selection(List.of(id("M01"), id("M11")), target, scope.startMillis(), scope.endMillis(), true);
    reject("INCLUDED_METER", () -> service.holdScope(GRANT, FIRST, SCOPE, overlap));
    var partial = new Selection(List.of(id("M11"), id("M13")), target, scope.startMillis(), scope.endMillis(), true);
    reject("UNPROVEN_ADDITIVITY", () -> service.holdScope(GRANT, FIRST, SCOPE, partial));
    var columns = new Selection(overlap.selected(), Set.of(), scope.startMillis(), scope.endMillis(), false);
    service.holdScope(GRANT, RUN, SCOPE, columns);
    service.release(GRANT, RUN, SCOPE);
    equal(List.of(), service.impacts(GRANT, SCOPE));
    service.holdScope(GRANT, FIRST, SCOPE, pair);
    service.holdScope(GRANT, FIRST, SCOPE, pair);
    reject("RESOURCE_HOLD_CONFLICT", () -> service.holdScope(GRANT, FIRST, SCOPE, total));
    equal(List.of(FIRST), service.impacts(GRANT, SCOPE));
    var denied = new Grant(WRITE, READ, GRANT.locations(), GRANT.graphs(), Set.of(id("M01")));
    reject("SCOPE_DENIED", () -> service.scope(denied, SCOPE));
    reject("SCOPE_DENIED", () -> service.impacts(denied, SCOPE));
  }

  static ProductionCalendar annual() {
    var days = new ArrayList<Day>();
    for (int i = 0; i < 365; i++) {
      var shifts = new ArrayList<Shift>();
      var date = LocalDate.of(2026, 1, 1).plusDays(i);
      for (int j = 0; j < 3; j++) {
        var start = date.atTime(8, 0).atZone(ZoneId.of("Asia/Shanghai")).plusHours(j * 8L);
        shifts.add(new Shift(id("s" + j), "班次" + j, Kind.SHIFT,
            start.toInstant().toEpochMilli(), start.plusHours(8).toInstant().toEpochMilli()));
      }
      days.add(new Day(date, false, shifts));
    }
    return new ProductionCalendar(YEAR, "Asia/Shanghai", LocalTime.of(8, 0), days, List.of());
  }

  static PublishedSegments.Cursor cursor() {
    return new PublishedSegments.Cursor(YEAR, 0, 1793145600000L,
        new PackageDigest("sha256:0e2a9d1ad9df155eae92b414a6999165a11e9a4d3b9a7251c822ccf250333b91"));
  }

  static void resume() {
    long end = 1798761600000L;
    var tail = service.next(GRANT, ANNUAL, YEAR, cursor(), end, end);
    equal(tail, service.next(GRANT, ANNUAL, YEAR, cursor(), end, end));
    equal(PublishedSegments.Status.EXPIRED, tail.status());
    equal(195, tail.segment().calendar().periods().size());
    equal("sha256:0f46cd3223b4ca088e1e21886018a5a8b43cab06cb00073b820d14baee6e4138",
        tail.cursor().digest().value());
    var first = service.next(GRANT, ANNUAL, YEAR, null, 0, 0);
    equal(PublishedSegments.Status.EXPIRED, service.describe(GRANT, YEAR, end, end).status());
    equal(PublishedSegments.Status.EXPIRING, service.describe(GRANT, YEAR, end - 1, end).status());
    service.publish(GRANT, "全年", annual());
    reject("RESOURCE_HOLD_CONFLICT", () -> service.next(GRANT, FIRST, YEAR, null, end, end));
    var joined = CalendarSegment.verifyCoverage(service.calendar(GRANT, YEAR), List.of(first.segment(), tail.segment()));
    equal(1095, joined.size());
    for (int i = 0; i < 1095; i++) {
      equal(1767225600000L + i * 28800000L, joined.get(i).startMillis());
      equal(1767225600000L + (i + 1) * 28800000L, joined.get(i).endMillis());
    }
    reject("CALENDAR_EXHAUSTED", () -> service.next(GRANT, ANNUAL, YEAR, tail.cursor(), end, end));
    System.out.println("195 " + tail.cursor() + " covered=" + joined.size());
  }
}
