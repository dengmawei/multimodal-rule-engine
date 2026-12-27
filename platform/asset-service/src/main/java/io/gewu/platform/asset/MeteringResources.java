package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.require;
import static io.gewu.platform.contracts.AssetResourceRef.Kind.*;

import io.gewu.platform.asset.persistence.*;
import io.gewu.platform.asset.persistence.ResourceMapper.Header;
import io.gewu.platform.asset.persistence.ResourceMapper.Segment;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetResourceRef.*;
import io.gewu.platform.json.MeteringResourceJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.json.WorkbenchMessages.Resource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 资产库维护不可变版本，宿主只提交已授权的规则修订和目标。发布新版不会推进旧引用。 */
public final class MeteringResources {
  public enum LocationKind { ASSET, GROUP }
  public record Location(LocationKind kind, Identity id) {
    public Location { Objects.requireNonNull(kind); Objects.requireNonNull(id); }
  }
  public record Resolved(AssetResourceRef ref, Location source) {}
  public record Use(GraphRef graph, Identity node, Location target, Identity owner) {
    public Use {
      Objects.requireNonNull(graph);
      Objects.requireNonNull(node);
      Objects.requireNonNull(target);
      Objects.requireNonNull(owner);
    }
  }

  /** 宿主逐次签发，精确资源权限含版本正文。规则权限按修订收窄，位置独立核验，禁止取自客户端。 */
  public record Grant(AssetManagement.Access access, ReadScope scope, Set<Location> locations,
                      Set<GraphRef> graphs, Set<Identity> points) {
    public Grant {
      locations = Set.copyOf(locations);
      graphs = Set.copyOf(graphs);
      points = Set.copyOf(points);
      if (access.space() == null || !access.space().equals(scope.spaceId())) throw denied();
    }

    private static SecurityException denied() { return new SecurityException("SCOPE_DENIED"); }

    void resource(AssetResourceRef ref) {
      access.check(false);
      if (!access.space().equals(ref.spaceId()) || !scope.readable().contains(ref)) throw denied();
    }

    void location(Location location) {
      if (!locations.contains(location)) throw denied();
    }

    boolean allows(Use use) {
      return access.space().value().equals(use.graph().spaceId()) && graphs.contains(use.graph())
          && locations.contains(use.target());
    }

    void use(Use use) {
      if (!allows(use)) throw denied();
    }

    void meters(MeteringScope scope) {
      for (var point : scope.points()) {
        if (!points.contains(point.pointId())) throw denied();
        for (var id : point.objects()) location(new Location(LocationKind.ASSET, id));
      }
    }
  }

  public record Description(AssetResourceRef ref, String name, long startMillis, long endMillis,
                            PublishedSegments.Status status) {}

  public record DayChange(LocalDate date, ProductionCalendar.Day before, ProductionCalendar.Day after) {}
  public record CalendarChange(List<Use> affected, List<DayChange> dates, boolean zoneOrCutoverChanged,
                               boolean maintenanceChanged) {}

  /** 加总和分列核对分别校验。目标对象由宿主按业务范围独立确定，不从所选点并集反推。 */
  public record Selection(List<Identity> selected, Set<Identity> target, long start, long end, boolean additive) {
    public Selection {
      selected = List.copyOf(selected);
      target = Set.copyOf(target);
      require(additive == !target.isEmpty(), "/target", "INVALID_COVERAGE_TARGET");
    }

    String validate(MeteringScope scope) {
      if (additive) scope.requireAdditive(selected, target, start, end);
      else scope.columns(selected, start, end);

      String canonical = start + "/" + end + "/" + additive + "/"
          + selected.stream().map(Identity::value).collect(Collectors.joining(",")) + "/"
          + target.stream().map(Identity::value).sorted().collect(Collectors.joining(","));
      return PackageDigest.ofBytes(canonical.getBytes(StandardCharsets.UTF_8)).value();
    }
  }

  private final CatalogSessions sessions;
  private final MeteringResourceJsonCodec codec = new MeteringResourceJsonCodec();

  MeteringResources(CatalogSessions sessions) {
    this.sessions = sessions;
  }

  /** 目录空间锁始终先于资源写。授权过期或任一段失败回滚整个事务，未知结果以原键复查。 */
  private <T> T execute(Grant grant, boolean edit, Function<CatalogMapper, T> action) {
    return execute(grant.access(), edit, action);
  }

  <T> T execute(AssetManagement.Access access, boolean edit, Function<CatalogMapper, T> action) {
    access.check(edit);
    Function<CatalogMapper, T> operation = db -> {
      new DirectoryStore(db, access.space().value()).open(edit);
      access.check(edit);
      T result = action.apply(db);
      access.check(edit);
      return result;
    };
    return edit ? sessions.transaction(operation) : sessions.read(operation);
  }

  public void publish(Grant grant, String name, ProductionCalendar calendar) {
    var ref = calendar.ref();
    grant.resource(ref);
    grant.access().check(true);

    execute(grant, true, db -> {
      publish(db, name, calendar);
      return null;
    });
  }

  void publish(CatalogMapper db, String name, ProductionCalendar calendar) {
    var ref = calendar.ref();
    var parts = PublishedSegments.split(calendar);
    String digests = parts.stream().map(part -> part.contentDigest().value()).collect(Collectors.joining(","));
    var header = new Header(AssetDirectory.label(name), calendar.startMillis(), calendar.expiresAtMillis(), digests);
    var body = codec.writeCalendar(calendar);
    var rows = new ArrayList<Segment>();
    for (var part : parts) rows.add(new Segment(rows.size(), codec.writeSegment(part)));

    if (insert(db, ref, header, body)) db.insertSegments(ref, rows);
  }

  public void publish(Grant grant, String name, MeteringScope scope) {
    var ref = scope.ref();
    grant.resource(ref);
    grant.access().check(true);
    grant.meters(scope);

    execute(grant, true, db -> {
      publish(db, name, scope, grant::location);
      return null;
    });
  }

  void publish(CatalogMapper db, String name, MeteringScope scope, Consumer<Location> authorize) {
    validateMeters(db, scope, authorize);
    var header = new Header(AssetDirectory.label(name), scope.startMillis(), scope.endMillis(), "");
    insert(db, scope.ref(), header, codec.writeScope(scope));
  }

  private boolean insert(CatalogMapper db, AssetResourceRef ref, Header header, String body) {
    var old = db.header(ref);
    if (old != null) {
      require(old.equals(header) && body.equals(db.resourceBody(ref)), "/ref", "RESOURCE_VERSION_CONFLICT");
      return false;
    }

    db.publishResource(ref, header, body);
    db.edited(ref.spaceId().value());
    return true;
  }

  /** 业务点和最小覆盖对象来自当前空间。只校验目录定义，采集绑定由规则发布时另行冻结。 */
  void validateMeters(CatalogMapper db, MeteringScope scope, Consumer<Location> authorize) {
    String space = scope.ref().spaceId().value();
    var ids = scope.points().stream().map(p -> p.pointId().value()).toList();
    var meters = new HashMap<String, DirectoryMapper.PointRow>();
    for (int i = 0; i < ids.size(); i += 100) {
      for (var row : db.meters(space, ids.subList(i, Math.min(ids.size(), i + 100)))) {
        authorize.accept(new Location(LocationKind.ASSET, new Identity(row.assetId())));
        meters.put(row.businessPointId(), row);
      }
    }

    for (var point : scope.points()) {
      var row = meters.get(point.pointId().value());
      require(row != null, "/points", "UNKNOWN_METER");
      require(Set.of("FLOAT64", "INT32", "INT64").contains(row.valueType())
          && point.unit().equals(row.unit()), "/points", "METER_DEFINITION_MISMATCH");
    }
    var objects = scope.points().stream().flatMap(p -> p.objects().stream()).map(Identity::value).distinct().toList();
    for (int i = 0; i < objects.size(); i += 100) {
      var page = objects.subList(i, Math.min(objects.size(), i + 100));
      var objectsInSpace = db.instanceRows(space, page);
      require(objectsInSpace.size() == page.size(), "/objects", "UNKNOWN_COVERAGE_OBJECT");
      for (var asset : objectsInSpace) authorize.accept(new Location(LocationKind.ASSET, new Identity(asset.assetId())));
    }
  }

  private Header header(CatalogMapper db, Grant grant, AssetResourceRef ref) {
    grant.resource(ref);
    var header = db.header(ref);
    grant.scope().require(ref, header == null ? null : ref);
    return header;
  }

  public Description describe(Grant grant, AssetResourceRef ref, long at, long warnThrough) {
    grant.resource(ref);
    return execute(grant, false, db -> {
      var row = header(db, grant, ref);
      return new Description(ref, row.name(), row.startMillis(), row.endMillis(),
          PublishedSegments.status(row, at, warnThrough));
    });
  }

  public ProductionCalendar calendar(Grant grant, AssetResourceRef ref) {
    grant.resource(ref);
    return execute(grant, false, db -> readCalendar(db, grant, ref));
  }

  private ProductionCalendar readCalendar(CatalogMapper db, Grant grant, AssetResourceRef ref) {
    grant.resource(ref);
    require(ref.kind() == PRODUCTION_CALENDAR, "/ref", "RESOURCE_KIND_MISMATCH");
    return codec.readCalendar(db.resourceBody(ref), ref, grant.scope());
  }

  public MeteringScope scope(Grant grant, AssetResourceRef ref) {
    grant.resource(ref);
    return execute(grant, false, db -> readScope(db, grant, ref));
  }

  private MeteringScope readScope(CatalogMapper db, Grant grant, AssetResourceRef ref) {
    require(ref.kind() == METERING_SCOPE, "/ref", "RESOURCE_KIND_MISMATCH");
    var result = codec.readScope(db.resourceBody(ref), ref, grant.scope());
    grant.meters(result);
    return result;
  }

  /** 清除本级默认后允许重新继承。目录修订保护并发编辑，禁止覆盖不可见的原绑定。 */
  public String setDefault(Grant grant, String expected, Location target, Optional<AssetResourceRef> calendar) {
    grant.location(target);
    calendar.ifPresent(grant::resource);
    return execute(grant, true, db -> setDefault(db, grant, expected, target, calendar));
  }

  String setDefault(CatalogMapper db, Grant grant, String expected, Location target,
                    Optional<AssetResourceRef> calendar) {
    String space = grant.access().space().value();
    new CalendarInheritance(db, grant).checkTarget(target);
    AssetDirectory.checkRevision(expected, db.directoryRevision(space));
    for (var old : db.defaults(space, List.of(target)))
      grant.resource(new AssetResourceRef(grant.access().space(), PRODUCTION_CALENDAR,
          new Identity(old.calendar()), new Revision(old.version())));

    if (calendar.isPresent()) {
      var ref = calendar.get();
      readCalendar(db, grant, ref);
      db.setDefault(target, ref);
    } else if (db.removeDefault(space, target) == 0) {
      return expected;
    }
    db.edited(space);
    return db.directoryRevision(space);
  }

  public Resolved inherited(Grant grant, Location target) {
    grant.location(target);
    return execute(grant, false, db -> {
      var result = new CalendarInheritance(db, grant).nearest(target);
      header(db, grant, result.ref());
      return result;
    });
  }

  /** 工作台不提供来源身份。original 由宿主从原修订取回；初次绑定传空，继承时必须匹配最近唯一来源。 */
  public Binding holdCalendar(Grant grant, Use use, Resource calendar, Use original) {
    grant.use(use);
    var ref = new AssetResourceRef(new Identity(calendar.spaceId()), PRODUCTION_CALENDAR,
        new Identity(calendar.resourceId()), new Revision(calendar.publishedVersion()));
    grant.resource(ref);
    var source = Source.valueOf(calendar.origin().name());

    return execute(grant, true, db -> {
      readCalendar(db, grant, ref);
      return new ResourceHolds(db, grant).calendar(use, ref, source, original);
    });
  }

  public void holdScope(Grant grant, Use use, AssetResourceRef ref, Selection selection) {
    grant.use(use);
    grant.resource(ref);
    execute(grant, true, db -> {
      var scope = readScope(db, grant, ref);
      new ResourceHolds(db, grant).scope(use, ref, selection.validate(scope));
      return null;
    });
  }

  /** 一个持有者的释放不影响其余发布、运行或重放。即使已释放也保留版本和终态。 */
  public void release(Grant grant, Use use, AssetResourceRef ref) {
    grant.use(use);
    grant.resource(ref);
    execute(grant, true, db -> {
      new ResourceHolds(db, grant).release(use, ref);
      return null;
    });
  }

  public List<Use> impacts(Grant grant, AssetResourceRef ref) {
    grant.resource(ref);
    return execute(grant, false, db -> {
      if (ref.kind() == METERING_SCOPE) readScope(db, grant, ref);
      else header(db, grant, ref);
      return new ResourceHolds(db, grant).impacts(ref);
    });
  }

  /** 在同一读视图对照实际起止、整日例外与受影响的持有者。缺一侧表示新增或移除的生产日。 */
  public CalendarChange changes(Grant grant, AssetResourceRef old, AssetResourceRef candidate) {
    grant.resource(old);
    grant.resource(candidate);

    return execute(grant, false, db -> {
      var before = readCalendar(db, grant, old);
      var after = readCalendar(db, grant, candidate);
      var left = new TreeMap<LocalDate, ProductionCalendar.Day>();
      var right = new TreeMap<LocalDate, ProductionCalendar.Day>();
      before.days().forEach(day -> left.put(day.date(), day));
      after.days().forEach(day -> right.put(day.date(), day));
      var dates = new TreeSet<>(left.keySet());
      dates.addAll(right.keySet());
      var changes = dates.stream().filter(date -> !Objects.equals(left.get(date), right.get(date)))
          .map(date -> new DayChange(date, left.get(date), right.get(date))).toList();

      return new CalendarChange(new ResourceHolds(db, grant).impacts(old), changes,
          !before.zoneId().equals(after.zoneId()) || !before.cutover().equals(after.cutover()),
          !before.maintenance().equals(after.maintenance()));
    });
  }

  public PublishedSegments.Page next(Grant grant, Use use, AssetResourceRef ref,
                                     PublishedSegments.Cursor previous, long at, long warnThrough) {
    grant.use(use);
    grant.resource(ref);
    require(ref.kind() == PRODUCTION_CALENDAR, "/ref", "RESOURCE_KIND_MISMATCH");

    return execute(grant, false, db -> {
      new ResourceHolds(db, grant).active(use, ref);
      var row = header(db, grant, ref);
      return PublishedSegments.next(ref, row, previous, at, warnThrough, index -> {
        String body = db.segment(ref, index);
        return body == null ? null : codec.readSegment(body, ref, grant.scope());
      });
    });
  }

  /** 宿主提供所有仍开放的统计视图。返回非空时不得交接，已运行版本保持原样。 */
  public List<ProductionCalendar.Window> conflicts(Grant grant, Use use, AssetResourceRef old,
      AssetResourceRef candidate, Set<ProductionCalendar.View> views, long switchMillis) {
    grant.use(use);
    grant.resource(old);
    grant.resource(candidate);
    require(!views.isEmpty(), "/views", "MISSING_VIEWS");

    return execute(grant, false, db -> {
      new ResourceHolds(db, grant).active(use, old);
      return readCalendar(db, grant, old).crossing(readCalendar(db, grant, candidate),
          Set.copyOf(views), switchMillis);
    });
  }
}
