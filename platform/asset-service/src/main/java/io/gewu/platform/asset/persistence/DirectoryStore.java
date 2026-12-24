package io.gewu.platform.asset.persistence;

import io.gewu.platform.asset.AssetDirectory;
import io.gewu.platform.asset.AssetGraph.Edge;
import io.gewu.platform.asset.AssetGraph.Relation;
import io.gewu.platform.asset.AssetModel.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.asset.persistence.DirectoryMapper.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.Collectors;

/** 只在调用方事务内使用。编辑预先锁定空间，读操作在一致性视图中按所有者批取子项。 */
public final class DirectoryStore {
  private final CatalogMapper db;
  private final String space;
  private final Map<String, String> inherited = new LinkedHashMap<>();

  public Map<String, String> inherited() {
    return Map.copyOf(inherited);
  }

  public String revision() {
    return Objects.requireNonNullElse(db.directoryRevision(space), "0");
  }

  public List<Edge> relations() {
    var result = new ArrayList<Edge>();
    Edge after = null;
    while (true) {
      var page = db.relations(space, after);
      result.addAll(page);
      if (page.size() < 100) return result;
      after = page.get(page.size() - 1);
    }
  }

  /** 关系校验只读取端点和显式集合。影响引用来自两代快照正文，不能混入旧选点器。 */
  public AssetDirectory graph(List<Edge> edges, boolean includeHistory) {
    var result = new AssetDirectory(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    var endpoints = new LinkedHashSet<String>();
    for (var edge : edges) {
      if (edge.kind() != Relation.TREE) endpoints.add(edge.target());
      if (edge.kind() == Relation.PART || edge.kind() == Relation.PRODUCTION) endpoints.add(edge.parent());
    }
    load(result, Kind.ASSET, List.copyOf(endpoints));
    String after = null;
    while (true) {
      var ids = keys(Kind.GROUP, after, 100);
      if (ids.isEmpty()) break;
      groupMembers(result, ids);
      if (includeHistory) {
        for (var ref : db.groupReferences(space, ids))
          result.groups().get(ref.groupId()).snapshots().add(ref);
      }
      after = ids.get(ids.size() - 1);
    }
    return result;
  }

  public List<Version> versions(Collection<Template> templates) {
    var releases = new HashMap<String, List<Release>>();
    var definitions = new HashMap<String, List<Definition>>();
    batches(templates.stream().map(Template::templateId).toList(), ids -> {
      db.releases(space, ids).forEach(row ->
          releases.computeIfAbsent(row.templateId(), ignored -> new ArrayList<>()).add(row));
      db.definitions(space, ids).forEach(row ->
          definitions.computeIfAbsent(row.templateId(), ignored -> new ArrayList<>()).add(row));
    });
    var result = new ArrayList<Version>();
    for (var template : templates) {
      String id = template.templateId();
      var history = releases.getOrDefault(id, List.of());
      if (history.isEmpty()) {
        if (!template.revision().equals("1")) throw new IllegalStateException("MISSING_RELEASE");
        result.add(new Version(id, template.revision(), template.points().size(), true, List.of()));
      }
      for (var row : history) {
        var attributes = definitions.getOrDefault(id, List.of()).stream()
            .filter(d -> Long.parseLong(d.introducedRevision()) <= Long.parseLong(row.revision()))
            .map(d -> new Attribute(d.attributeId(), d.type(), d.unit())).toList();
        result.add(new Version(id, row.revision(), row.pointCount(), row.allowExtensions(), attributes));
      }
    }
    return List.copyOf(result);
  }

  public Map<String, Map<String, String>> values(Collection<String> assets) {
    var result = new LinkedHashMap<String, Map<String, String>>();
    batches(List.copyOf(assets), ids -> db.confirmations(space, ids).forEach(row ->
        result.computeIfAbsent(row.assetId(), ignored -> new LinkedHashMap<>())
            .put(row.attributeId(), row.value())));
    return result;
  }

  public void publish(Template before, Version after, ReleaseRequest request) {
    var id = before.templateId();
    if (db.advanceTemplate(space, id, before.revision(), after.revision()) != 1) throw conflict();
    var releases = new ArrayList<Release>();
    if (before.revision().equals("1")) releases.add(new Release(id, "1", before.points().size(), true));
    releases.add(new Release(id, after.revision(), after.pointCount(), after.allowExtensions()));
    db.insertReleases(space, releases);

    var specs = new ArrayList<SpecRow>();
    for (var p : request.points())
      specs.add(new SpecRow(id, before.points().size() + specs.size(), p.templatePointId(), p.name(),
          p.pointCode(), p.type(), p.unit()));
    batches(specs, rows -> db.insertSpec(space, rows));
    batches(request.attributes().stream().map(p ->
        new Definition(id, p.id(), after.revision(), p.type(), p.unit())).toList(),
        rows -> db.insertDefinitions(space, rows));
  }

  public List<String> affected(String id) {
    return db.ownersOfMember(space, List.of(id));
  }

  public void upgrade(Asset asset, String target, List<Point> additions, List<String> groups) {
    if (db.inherit(space, asset.assetId(), asset.revision(), target) != 1) throw conflict();
    var points = new ArrayList<PointRow>();
    for (var p : additions) points.add(point(asset.assetId(), asset.points().size() + points.size(), p));
    batches(points, rows -> db.insertPoint(space, rows));
    batches(groups, ids -> db.advanceMemberships(space, ids));
  }

  public void confirm(Asset asset, String revision, Map<String, String> values) {
    var id = asset.assetId();
    if (db.advanceInstance(space, id, asset.revision(), revision) != 1) throw conflict();
    batches(values.entrySet().stream().map(e -> new Confirmation(id, e.getKey(), e.getValue())).toList(),
        rows -> db.confirm(space, rows));
    batches(affected(id), ids -> db.advanceMemberships(space, ids));
  }

  public DirectoryStore(CatalogMapper db, String space) {
    this.db = db;
    this.space = space;
  }

  public void open(boolean edit) {
    if (edit) db.ensureDirectory(space);
    if (Boolean.FALSE.equals(db.normalized(space, edit)))
      throw new IllegalStateException("DIRECTORY_MIGRATION_REQUIRED");
  }

  static <T> void batches(List<T> rows, Consumer<List<T>> action) {
    for (int i = 0; i < rows.size(); i += 100)
      action.accept(rows.subList(i, Math.min(i + 100, rows.size())));
  }

  public List<String> keys(Kind kind, String after, int limit) {
    return switch (kind) {
      case TEMPLATE -> db.pageTemplate(space, after, limit);
      case ASSET -> db.pageInstance(space, after, limit);
      case GROUP -> db.pageGroup(space, after, limit);
    };
  }

  public AssetDirectory all() {
    var result = new AssetDirectory(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    for (Kind kind : Kind.values()) {
      String after = null;
      while (true) {
        var ids = keys(kind, after, 100);
        if (ids.isEmpty()) break;
        load(result, kind, ids);
        after = ids.get(ids.size() - 1);
      }
    }
    return result;
  }

  public void load(AssetDirectory into, Kind kind, List<String> ids) {
    batches(ids, page -> {
      switch (kind) {
        case TEMPLATE -> templates(into, page);
        case ASSET -> instances(into, page);
        case GROUP -> groups(into, page);
      }
    });
  }

  private static <T> void append(List<T> list, int index, T item) {
    if (list == null || list.size() != index) throw new IllegalStateException("DIRECTORY_INTEGRITY");
    list.add(item);
  }

  private void templates(AssetDirectory into, List<String> ids) {
    for (var row : db.templateRows(space, ids))
      into.templates().put(row.templateId(), new Template(row.templateId(), row.name(),
          row.revision(), new ArrayList<>()));
    for (var row : db.specRows(space, ids))
      append(into.templates().get(row.templateId()).points(), row.positionIndex(),
          new Spec(row.templatePointId(), row.name(), row.pointCode(), row.valueType(), row.unit()));
  }

  private void instances(AssetDirectory into, List<String> ids) {
    for (var row : db.instanceRows(space, ids)) {
      inherited.put(row.assetId(), row.templateRevision());
      into.assets().put(row.assetId(), new Asset(row.assetId(), row.name(), row.templateId(),
          row.revision(), new ArrayList<>()));
    }

    var sources = db.bindingRows(space, ids).stream()
        .collect(Collectors.toMap(BindingRow::businessPointId, Function.identity()));
    for (var row : db.pointRows(space, ids)) {
      var binding = sources.remove(row.businessPointId());
      if (binding != null && !binding.assetId().equals(row.assetId()))
        throw new IllegalStateException("BINDING_OWNER_CONFLICT");
      append(into.assets().get(row.assetId()).points(), row.positionIndex(),
          new Point(row.businessPointId(), row.templatePointId(), row.name(), row.pointCode(),
              row.valueType(), row.unit(), binding == null ? null : source(binding)));
    }
    if (!sources.isEmpty()) throw new IllegalStateException("ORPHAN_BINDING");
  }

  private Source source(BindingRow row) {
    var origin = new Origin(space, row.streamId(), row.streamRevision(), row.parserRevision(),
        row.sourceInstanceId());
    return new Source(origin, row.acquisitionPointId(), row.deviceId(), row.fieldPath(), row.bindingRevision());
  }

  private void groupMembers(AssetDirectory into, List<String> ids) {
    for (var row : db.groupRows(space, ids))
      into.groups().put(row.groupId(), new Group(row.groupId(), row.revision(),
          new ArrayList<>(), new ArrayList<>()));
    for (var row : db.memberRows(space, ids))
      append(into.groups().get(row.groupId()).members(), row.positionIndex(), row.assetId());
  }

  private void groups(AssetDirectory into, List<String> ids) {
    groupMembers(into, ids);
    for (var row : db.versionRows(space, ids))
      append(into.groups().get(row.groupId()).snapshots(), row.positionIndex(),
          new Reference(space, row.groupId(), row.revision(), row.contentDigest()));
  }

  /** 冻结和比较只取目标机组、成员与指定模板点所属模板。 */
  public AssetDirectory selection(String groupId, List<String> specs) {
    var result = new AssetDirectory(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    groups(result, List.of(groupId));
    var group = result.groups().get(groupId);
    if (group != null) {
      load(result, Kind.ASSET, group.members());
      batches(specs, page -> load(result, Kind.TEMPLATE, db.ownersOfSpec(space, page)));
    }
    return result;
  }

  private static PointRow point(String asset, int index, Point p) {
    return new PointRow(asset, index, p.businessPointId(), p.templatePointId(),
        p.name(), p.pointCode(), p.type(), p.unit());
  }

  private BindingRow binding(String asset, Point p) {
    var b = p.binding();
    var origin = b.stream();
    if (!space.equals(origin.spaceId())) throw new IllegalArgumentException("BINDING_SPACE_CONFLICT");
    return new BindingRow(asset, p.businessPointId(), origin.sourceInstanceId(), origin.streamId(),
        origin.streamRevision(), origin.parserRevision(), b.acquisitionPointId(),
        b.deviceId(), b.fieldPath(), b.bindingRevision());
  }

  private static List<MemberRow> members(Group group) {
    var rows = new ArrayList<MemberRow>();
    for (int i = 0; i < group.members().size(); i++)
      rows.add(new MemberRow(group.groupId(), i, group.members().get(i)));
    return rows;
  }

  private VersionRow version(Group group, int index) {
    var ref = group.snapshots().get(index);
    if (!space.equals(ref.spaceId()) || !group.groupId().equals(ref.groupId()))
      throw new IllegalArgumentException("SNAPSHOT_OWNER_CONFLICT");
    return new VersionRow(group.groupId(), index, ref.revision(), ref.contentDigest());
  }

  /** 迁移与新建共用严格插入。模板来源修订取自锁定的模板，旧目录从未提供原地升级。 */
  public void insert(Collection<Template> templates, Collection<Asset> assets,
                     Collection<Group> groups, Map<String, Template> origins) {
    var specs = new ArrayList<SpecRow>();
    for (var template : templates) {
      for (int i = 0; i < template.points().size(); i++) {
        var p = template.points().get(i);
        specs.add(new SpecRow(template.templateId(), i, p.templatePointId(), p.name(),
            p.pointCode(), p.type(), p.unit()));
      }
    }
    batches(templates.stream().map(t -> new TemplateRow(t.templateId(), t.name(), t.revision())).toList(),
        rows -> db.insertTemplate(space, rows));
    batches(specs, rows -> db.insertSpec(space, rows));

    var points = new ArrayList<PointRow>();
    var bindings = new ArrayList<BindingRow>();
    for (var asset : assets) {
      for (int i = 0; i < asset.points().size(); i++) {
        var p = asset.points().get(i);
        points.add(point(asset.assetId(), i, p));
        if (p.binding() != null) bindings.add(binding(asset.assetId(), p));
      }
    }
    batches(assets.stream().map(a -> new InstanceRow(a.assetId(), a.name(), a.templateId(),
        origins.get(a.templateId()).revision(), a.revision())).toList(), rows -> db.insertInstance(space, rows));
    batches(points, rows -> db.insertPoint(space, rows));
    batches(bindings, rows -> db.insertBinding(space, rows));

    var members = new ArrayList<MemberRow>();
    var versions = new ArrayList<VersionRow>();
    for (var group : groups) {
      members.addAll(members(group));
      for (int i = 0; i < group.snapshots().size(); i++) versions.add(version(group, i));
    }
    batches(groups.stream().map(g -> new GroupRow(g.groupId(), g.revision())).toList(),
        rows -> db.insertGroup(space, rows));
    batches(members, rows -> db.insertMember(space, rows));
    batches(versions, rows -> db.insertVersion(space, rows));
  }

  public boolean occupied(Kind kind, List<String> points) {
    for (int i = 0; i < points.size(); i += 100) {
      var page = points.subList(i, Math.min(i + 100, points.size()));
      var owners = switch (kind) {
        case TEMPLATE -> db.ownersOfSpec(space, page);
        case ASSET -> db.ownersOfPoint(space, page);
        case GROUP -> throw new IllegalArgumentException("INVALID_POINT_OWNER");
      };
      if (!owners.isEmpty()) return true;
    }
    return false;
  }

  /** 发布建点在原空间锁下批量插入，按实例核对修订，多个同组成员只推进一次机组修订。 */
  public void appendPoints(Map<String, Asset> before, Map<String, Asset> after) {
    var rows = new ArrayList<PointRow>();
    var affected = new TreeSet<String>();
    for (var prior : before.values()) {
      var id = prior.assetId();
      var current = after.get(id);
      if (db.advanceInstance(space, id, prior.revision(), current.revision()) != 1) throw conflict();
      for (int i = prior.points().size(); i < current.points().size(); i++)
        rows.add(point(id, i, current.points().get(i)));
    }
    batches(rows, page -> db.insertPoint(space, page));
    batches(List.copyOf(before.keySet()), ids -> affected.addAll(db.ownersOfMember(space, ids)));
    batches(List.copyOf(affected), ids -> db.advanceMemberships(space, ids));
  }

  /** 换绑保留业务点及其他绑定。成员反向索引只推进受影响机组，历史版本不参与更新。 */
  public void updateAsset(Asset asset, String expected, String business) {
    var id = asset.assetId();
    if (db.advanceInstance(space, id, expected, asset.revision()) != 1) throw conflict();
    if (business == null) {
      int index = asset.points().size() - 1;
      db.insertPoint(space, List.of(point(id, index, asset.points().get(index))));
    } else {
      var p = asset.points().stream().filter(item -> business.equals(item.businessPointId()))
          .findFirst().orElseThrow();
      var row = binding(id, p);
      long revision = Long.parseLong(row.bindingRevision());
      if (revision == 1) db.insertBinding(space, List.of(row));
      else if (db.replaceBinding(space, row, Long.toString(revision - 1)) != 1) throw conflict();
    }
    batches(db.ownersOfMember(space, List.of(id)), ids -> db.advanceMemberships(space, ids));
  }

  public void updateGroup(Group before, Group after) {
    if (before == null) {
      insert(List.of(), List.of(), List.of(after), Map.of());
      return;
    }
    var id = after.groupId();
    if (db.advanceGroup(space, id, before.revision(), after.revision()) != 1) throw conflict();
    if (!before.members().equals(after.members())) {
      // 空间锁内先腾出全部次序，再按已去重的成员身份恢复次序，移出者不再影响机组修订。
      db.resetMembers(space, id);
      batches(members(after), rows -> db.assignMembers(space, rows));
    }
    if (after.snapshots().size() > before.snapshots().size())
      db.insertVersion(space, List.of(version(after, before.snapshots().size())));
  }

  private static IllegalArgumentException conflict() {
    return new IllegalArgumentException("ASSET_REVISION_CONFLICT");
  }
}
