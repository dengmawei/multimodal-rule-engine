package io.gewu.platform.asset;

import static io.gewu.platform.contracts.AssetResourceRef.Kind.*;

import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.MeteringResources.*;
import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.ResourceMapper.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetResourceRef.ReadScope;
import io.gewu.platform.json.MeteringResourceJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.Origin;
import io.gewu.platform.json.WorkbenchMessages.Resource;
import java.util.*;

/** 目录维护只接收宿主签发的空间读写权。资源属空间，路径位置决定默认来源，不是版本所有者。 */
public final class MeteringDirectory {
  public record Target(LocationKind kind, String id) {}
  public record Ref(String spaceId, AssetResourceRef.Kind kind, String resourceId, String version) {
    static Ref of(AssetResourceRef ref) {
      return new Ref(ref.spaceId().value(), ref.kind(), ref.resourceId().value(), ref.version().value());
    }
  }
  public record Affected(String graphId, String graphRevision, String nodeId) {}
  public record Item(Ref ref, String name, PublishedSegments.Status status, List<Affected> affected) {}
  public record Index(String spaceId, Target target, String directoryRevision,
                      boolean canPublish, boolean canSetDefault, Resource calendar,
                      String sourceLabel, Ref localDefault, List<Item> resources) {}

  private final MeteringResources resources;
  private final MeteringResourceJsonCodec codec = new MeteringResourceJsonCodec();

  MeteringDirectory(MeteringResources resources) {
    this.resources = resources;
  }

  private static ReadScope authorized(Access access, AssetResourceRef ref, boolean write) {
    access.check(write);
    if (!access.space().equals(ref.spaceId())) throw new SecurityException();
    return new ReadScope(access.space(), Set.of(ref));
  }

  /** 同一读视图解析来源和版本。组没有独立名称，以组标识展示。缺版不当作未绑定。 */
  public Index index(Access access, Location target, long at, long warnThrough) {
    return resources.execute(access, false, db -> {
      String space = access.space().value();
      var resolved = new CalendarInheritance(db, access).find(target);
      var items = entries(db, access, at, warnThrough);
      Resource calendar = null;
      String label = null;
      Ref local = null;
      if (resolved.isPresent()) {
        var ref = resolved.get().ref();
        var source = resolved.get().source();
        if (items.stream().noneMatch(item -> item.ref().equals(Ref.of(ref))))
          throw AssetDirectory.failure("/calendar", "CALENDAR_VERSION_MISSING");

        String id = source.id().value();
        if (source.kind() == LocationKind.ASSET) {
          var rows = db.instanceRows(space, List.of(id));
          if (rows.isEmpty()) throw new SecurityException();
          label = rows.get(0).name();
        } else {
          if (db.groupRows(space, List.of(id)).isEmpty()) throw new SecurityException();
          label = id;
        }
        calendar = new Resource(space, ref.resourceId().value(), ref.version().value(), Origin.ASSET_INHERITED);
        if (source.equals(target)) local = Ref.of(ref);
      }

      return new Index(space, new Target(target.kind(), target.id().value()), db.directoryRevision(space),
          access.writable(), access.writable(), calendar, label, local, items);
    });
  }

  private List<Item> entries(CatalogMapper db, Access access, long at, long warnThrough) {
    String space = access.space().value();
    // 沿用测点依赖的可见性：只读主体无权查看规则关联。只投影图、修订、节点，去掉责任身份。
    var impacts = new HashMap<Ref, Set<Affected>>();
    if (access.writable()) {
      long after = 0;
      while (true) {
        var page = db.activeResourceUses(space, after);
        for (var use : page) {
          var ref = new Ref(space, AssetResourceRef.Kind.valueOf(use.kind()), use.resource(), use.version());
          impacts.computeIfAbsent(ref, ignored -> new LinkedHashSet<>())
              .add(new Affected(use.graph(), use.revision(), use.node()));
          after = use.id();
        }
        if (page.size() < 100) break;
      }
    }

    var items = new ArrayList<Item>();
    Version after = null;
    while (true) {
      var page = db.resourceVersions(space, after);
      for (var row : page) {
        var ref = new Ref(space, AssetResourceRef.Kind.valueOf(row.kind()), row.resource(), row.version());
        var header = new Header(row.name(), row.start(), row.end(), "");
        items.add(new Item(ref, row.name(), PublishedSegments.status(header, at, warnThrough),
            List.copyOf(impacts.getOrDefault(ref, Set.of()))));
        after = row;
      }
      if (page.size() < 100) return List.copyOf(items);
    }
  }

  public String read(Access access, Location target, AssetResourceRef ref) {
    var scope = authorized(access, ref, false);
    return resources.execute(access, false, db -> {
      new CalendarInheritance(db, access).checkTarget(target);
      var body = db.resourceBody(ref);
      if (ref.kind() == PRODUCTION_CALENDAR) {
        codec.readCalendar(body, ref, scope);
      } else {
        var meters = codec.readScope(body, ref, scope);
        resources.validateMeters(db, meters, location -> access.check(false));
      }
      return body;
    });
  }

  /** 权限来自空间委托。先按 v1 闭集解码，锁内复核位置、计量点与覆盖实例归属，回执取同一事务修订。 */
  public String publish(Access access, Location target, AssetResourceRef ref, String name, String body) {
    var scope = authorized(access, ref, true);
    var calendar = ref.kind() == PRODUCTION_CALENDAR ? codec.readCalendar(body, ref, scope) : null;
    var meters = ref.kind() == METERING_SCOPE ? codec.readScope(body, ref, scope) : null;

    return resources.execute(access, true, db -> {
      new CalendarInheritance(db, access).checkTarget(target);
      if (calendar != null) resources.publish(db, name, calendar);
      else resources.publish(db, name, meters, location -> access.check(true));

      return db.directoryRevision(access.space().value());
    });
  }

  /** 只允许替换本级默认。原绑定从锁内数据库取得，既不接受客户端来源，也不授予规则持有权。 */
  public String setDefault(Access access, Location target, String expected, Optional<AssetResourceRef> calendar) {
    calendar.ifPresent(ref -> authorized(access, ref, true));
    return resources.execute(access, true, db -> {
      var refs = new HashSet<AssetResourceRef>();
      calendar.ifPresent(refs::add);
      for (var row : db.defaults(access.space().value(), List.of(target)))
        refs.add(new AssetResourceRef(access.space(), PRODUCTION_CALENDAR,
            new Identity(row.calendar()), new Revision(row.version())));

      var grant = new Grant(access, new ReadScope(access.space(), refs), Set.of(target), Set.of(), Set.of());
      return resources.setDefault(db, grant, expected, target, calendar);
    });
  }
}
