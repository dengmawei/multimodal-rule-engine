package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;

import io.gewu.platform.asset.AssetGraph.*;
import io.gewu.platform.asset.AssetModel.*;
import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.CatalogSessions;
import io.gewu.platform.asset.persistence.DirectoryStore;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.util.*;
import java.util.function.BiFunction;

/** 资产库独占编辑权。授权由受信宿主逐次签发，客户端不能传入目录、绑定修订或快照正文。 */
public final class AssetManagement {
  public record Access(Identity space, boolean writable, long validUntilMillis) {
    public void check(boolean write) {
      if (space == null || (write && !writable) || System.currentTimeMillis() >= validUntilMillis)
        throw new SecurityException("SCOPE_DENIED");
    }

    public ReadScope scope(SnapshotRef ref) {
      check(false);
      if (!space.equals(ref.spaceId())) throw new SecurityException("SCOPE_DENIED");
      return new ReadScope(space, Set.of(ref.groupId()));
    }
  }

  public record View(String spaceId, boolean writable, Collection<Template> templates,
                     Collection<Asset> assets, Collection<Group> groups,
                     Map<String, String> inheritedRevisions, List<Version> versions,
                     Map<String, Map<String, String>> attributes, String directoryRevision) {}
  public record Receipt(String spaceId, String id, String revision) {}
  public record Difference(List<String> members, List<String> added, List<String> removed,
                           List<String> missing, List<String> bindingChanges) {}

  private final CatalogSessions sessions;
  private final AssetCatalog catalog;
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final AssetBindingSnapshotJsonCodec snapshots = new AssetBindingSnapshotJsonCodec();

  AssetManagement(CatalogSessions sessions, AssetCatalog catalog) {
    this.sessions = sessions;
    this.catalog = catalog;
  }

  public PointProduction production() {
    return new PointProduction(sessions);
  }

  public MeteringResources resources() {
    return new MeteringResources(sessions);
  }

  public MeteringDirectory metering() {
    return new MeteringDirectory(resources());
  }

  public View directory(Access access) {
    access.check(false);
    return sessions.read(mapper -> {
      var store = open(mapper, access, false);
      return view(access, store, store.all());
    });
  }

  private View view(Access access, DirectoryStore store, AssetDirectory directory) {
    var templates = directory.templates().values();
    var result = new View(access.space().value(), access.writable(), templates,
        directory.assets().values(), directory.groups().values(), store.inherited(),
        store.versions(templates), store.values(directory.assets().keySet()), store.revision());
    access.check(false);
    return result;
  }

  public record Page(View items, String nextAfter) {}

  /** 各类对象独立翻页。点和成员随所属对象完整返回，游标是该页最后一个稳定标识。 */
  public Page page(Access access, Kind kind, Identity after, int limit) {
    access.check(false);
    if (limit < 1 || limit > 100) throw new IllegalArgumentException("PAGE_LIMIT");

    return sessions.read(mapper -> {
      var store = open(mapper, access, false);
      var ids = store.keys(kind, after == null ? null : after.value(), limit + 1);
      var result = AssetDirectory.empty();
      store.load(result, kind, ids.subList(0, Math.min(ids.size(), limit)));
      access.check(false);

      var items = view(access, store, result);
      return new Page(items, ids.size() > limit ? ids.get(limit - 1) : null);
    });
  }

  public Receipt template(Access access, String id, String expected, String name, List<Spec> points) {
    return edit(access, id, (store, mapper) -> {
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.TEMPLATE, List.of(id));
      directory.createTemplate(id, expected, name, points);
      require(!store.occupied(Kind.TEMPLATE, points.stream().map(Spec::templatePointId).toList()),
          "/points", "DUPLICATE_POINT");
      store.insert(directory.templates().values(), List.of(), List.of(), Map.of());
      return directory.templates().get(id).revision();
    });
  }

  public Receipt asset(Access access, String id, String expected, String name, String templateId,
                       String templateRevision, List<Inherited> points) {
    return assets(access, List.of(new Creation(id, expected, name, templateId, templateRevision, points))).get(0);
  }

  public record Creation(String id, String expected, String name, String templateId,
                         String templateRevision, List<Inherited> points) {}

  /** 同一批次共用授权与空间锁。任一实例或业务点被占用，整批撤销。 */
  public List<Receipt> assets(Access access, List<Creation> requests) {
    access.check(true);
    var batch = List.copyOf(requests);
    if (batch.isEmpty() || batch.size() > 100) throw new IllegalArgumentException("BATCH_LIMIT");
    String space = access.space().value();

    return sessions.transaction(mapper -> {
      var store = open(mapper, access, true);
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.TEMPLATE, batch.stream().map(Creation::templateId).distinct().toList());
      store.load(directory, Kind.ASSET, batch.stream().map(Creation::id).distinct().toList());

      var receipts = new ArrayList<Receipt>();
      var points = new ArrayList<String>();
      for (var item : batch) {
        new Identity(item.id());
        directory.createAsset(item.id(), item.expected(), item.name(), item.templateId(),
            item.templateRevision(), item.points());
        item.points().forEach(p -> points.add(p.businessPointId()));
        receipts.add(new Receipt(space, item.id(), directory.assets().get(item.id()).revision()));
      }
      require(!store.occupied(Kind.ASSET, points), "/points", "DUPLICATE_POINT");
      var reservations = PointProduction.pending(mapper, space);
      for (var receipt : receipts)
        for (var point : directory.assets().get(receipt.id()).points())
          reservations.check(receipt.id(), point.businessPointId(), point.pointCode());

      store.insert(List.of(), directory.assets().values(), List.of(), directory.templates());
      mapper.edited(space);
      access.check(true);
      return List.copyOf(receipts);
    });
  }

  private Version inherited(DirectoryStore store, AssetDirectory directory, Asset asset) {
    store.load(directory, Kind.TEMPLATE, List.of(asset.templateId()));
    return AssetModel.version(store.versions(directory.templates().values()), asset.templateId(),
        store.inherited().get(asset.assetId()));
  }

  public Receipt publish(Access access, ReleaseRequest request) {
    return edit(access, request.id(), (store, mapper) -> {
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.TEMPLATE, List.of(request.id()));
      var template = directory.templates().get(request.id());
      require(template != null, "/id", "TEMPLATE_NOT_FOUND");
      var current = AssetModel.version(store.versions(List.of(template)), request.id(), template.revision());
      var version = AssetModel.publish(template, current, request);
      require(!store.occupied(Kind.TEMPLATE, request.points().stream().map(Spec::templatePointId).toList()),
          "/points", "DUPLICATE_POINT");

      store.publish(template, version, request);
      return version.revision();
    });
  }

  /** 预检与提交使用同一套约束。提交重新读取锁内状态，不接收客户端传入的绑定或差异。 */
  public UpgradeResult upgrade(Access access, Upgrade request, boolean apply) {
    return model(access, apply, (store, mapper) -> {
      var directory = AssetDirectory.empty();
      var id = new Identity(request.id()).value();
      store.load(directory, Kind.ASSET, List.of(id));
      var asset = directory.asset(id, request.expectedRevision());
      store.load(directory, Kind.TEMPLATE, List.of(asset.templateId()));
      var template = directory.templates().get(asset.templateId());
      var history = store.versions(List.of(template));
      var from = AssetModel.version(history, asset.templateId(), store.inherited().get(id));
      var to = AssetModel.version(history, asset.templateId(), request.templateRevision());
      var additions = AssetModel.additions(template, asset, from, to, request);
      var ids = additions.stream().map(Point::businessPointId).toList();
      require(new HashSet<>(ids).size() == ids.size() && !store.occupied(Kind.ASSET, ids),
          "/points", "DUPLICATE_POINT");
      var reservations = PointProduction.pending(mapper, access.space().value());
      reservations.checkUpgrade(id, to.allowExtensions());
      for (var point : additions)
        reservations.check(id, point.businessPointId(), point.pointCode());

      var confirmed = store.values(List.of(id)).getOrDefault(id, Map.of());
      var pending = to.attributes().stream().map(Attribute::id).filter(k -> !confirmed.containsKey(k)).toList();
      var retained = asset.points().stream().filter(p -> p.binding() != null).map(Point::businessPointId).toList();
      var affected = store.affected(id);
      if (apply) store.upgrade(asset, to.revision(), additions, affected);
      return new UpgradeResult(id, next(asset.revision()), from.revision(), to.revision(),
          ids, retained, pending, affected);
    });
  }

  public Receipt confirm(Access access, String id, String expected, Map<String, String> attributes) {
    return edit(access, id, (store, mapper) -> {
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.ASSET, List.of(id));
      var asset = directory.asset(id, expected);
      var values = Map.copyOf(attributes);
      require(!values.isEmpty(), "/attributes", "ATTRIBUTE_MISSING");
      AssetModel.validate(inherited(store, directory, asset), values);

      var revision = next(expected);
      store.confirm(asset, revision, values);
      return revision;
    });
  }

  public record GraphView(String directoryRevision, List<Edge> relations, Scope scope,
                          List<Projection> groupPoints) {}
  public record RelationResult(String directoryRevision, List<Impact> impacts) {}

  public GraphView graph(Access access, String group) {
    return model(access, false, (store, mapper) -> {
      var edges = store.relations();
      var graph = new AssetGraph(store.graph(edges, false), edges);
      return new GraphView(store.revision(), edges, graph.scope(group),
          graph.project(Relation.GROUP_POINT, group));
    });
  }

  public List<Projection> parts(Access access, String id) {
    return model(access, false, (store, mapper) -> {
      var edges = mapper.directParts(access.space().value(), id);
      var owners = new ArrayList<String>();
      owners.add(id);
      edges.forEach(edge -> owners.add(edge.target()));
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.ASSET, owners);
      return new AssetGraph(directory, edges).project(Relation.PART, id);
    });
  }

  public RelationResult relation(Access access, String expected, Edge edge, boolean active, boolean apply) {
    return model(access, apply, (store, mapper) -> {
      checkRevision(expected, store.revision());
      var edges = store.relations();
      require(active != edges.contains(edge), "/active", "RELATION_STATE_CONFLICT");
      var updated = new ArrayList<>(edges);
      if (active) updated.add(edge);
      else updated.remove(edge);
      var directory = store.graph(active ? updated : edges, true);
      var before = new AssetGraph(directory, edges);
      var impacts = before.impacts(new AssetGraph(directory, updated), edge);

      // 只修改关系和目录修订，成员集合与运行范围须经另一次显式确认。
      if (apply) mapper.setRelation(access.space().value(), edge, active);
      return new RelationResult(next(expected), impacts);
    });
  }

  private <T> T model(Access access, boolean apply, BiFunction<DirectoryStore, CatalogMapper, T> action) {
    access.check(apply);
    java.util.function.Function<CatalogMapper, T> work = mapper -> {
      var result = action.apply(open(mapper, access, apply), mapper);
      if (apply) mapper.edited(access.space().value());
      access.check(apply);
      return result;
    };
    return apply ? sessions.transaction(work) : sessions.read(work);
  }

  public Receipt extend(Access access, String id, String expected, Extension point) {
    return edit(access, id, (store, mapper) -> {
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.ASSET, List.of(id));
      var asset = directory.asset(id, expected);
      require(inherited(store, directory, asset).allowExtensions(), "/point", "EXTENSION_DISABLED");
      directory.extend(asset, point);
      require(!store.occupied(Kind.ASSET, List.of(point.businessPointId())), "/point", "DUPLICATE_POINT");
      PointProduction.pending(mapper, access.space().value()).check(id, point.businessPointId(), point.pointCode());

      store.updateAsset(directory.assets().get(id), expected, null);
      return directory.assets().get(id).revision();
    });
  }

  public Receipt members(Access access, String id, String expected, List<String> members) {
    return edit(access, id, (store, mapper) -> {
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.GROUP, List.of(id));
      store.load(directory, Kind.ASSET, members);
      var previous = directory.groups().get(id);
      directory.members(id, expected, members);
      var owner = mapper.groupOwner(access.space().value(), id);
      require(owner == null || !members.contains(owner), "/members", "INVALID_GROUP_OWNER");
      store.updateGroup(previous, directory.groups().get(id));
      return directory.groups().get(id).revision();
    });
  }

  public Receipt bind(Access access, String id, String expected, String business, Origin origin,
                      String acquisition, String device, String path) {
    return edit(access, id, (store, mapper) -> {
      var directory = AssetDirectory.empty();
      store.load(directory, Kind.ASSET, List.of(id));
      var asset = directory.asset(id, expected);
      require(!PointProduction.occupied(mapper, access.space().value()).contains(business),
          "/businessPointId", "POINT_PRODUCER_CONFLICT");
      var stream = stream(mapper, access, origin);
      var row = new CatalogMapper.Row(new Identity(device).value(), path, new Identity(acquisition).value());
      require(mapper.selectPoints(stream.ref(), List.of(device)).contains(row),
          "/acquisitionPointId", "UNREGISTERED_BINDING");

      directory.bind(asset, business, origin, acquisition, device, path, stream);
      // 空间锁内按来源、设备和点码复查，防止两份清单在预检后争抢同一采集点。
      var owners = AssetPairing.owners(store, mapper, access.space().value(), List.of(device));
      var point = directory.assets().get(id).points().stream()
          .filter(p -> p.businessPointId().equals(business)).findFirst().orElseThrow();
      AssetPairing.available(owners, origin, device, point.pointCode(), business);
      store.updateAsset(directory.assets().get(id), expected, business);
      return directory.assets().get(id).revision();
    });
  }

  public List<AssetPairing.Check> preflight(Access access, List<AssetPairing.Row> rows) {
    return model(access, false, (store, mapper) ->
        AssetPairing.check(access, store, mapper, rows, origin -> stream(mapper, access, origin)));
  }

  private DataStreamContract stream(CatalogMapper mapper, Access access, Origin origin) {
    var ref = origin.ref();
    if (!access.space().equals(ref.spaceId())) throw new SecurityException("SCOPE_DENIED");
    var body = mapper.stream(ref);
    if (body == null) throw new IllegalArgumentException("STREAM_NOT_FOUND");
    var stream = streams.readStream(body);
    if (!ref.equals(stream.ref())) throw new IllegalArgumentException("STREAM_REVISION_CONFLICT");
    return stream;
  }

  /** 先锁空间目录再写精确快照，正文与目录引用同时提交。缺绑时既不缩减分母也不消耗修订。 */
  public Receipt freeze(Access access, String id, String expected, String templatePointId, String revision) {
    return edit(access, id, (store, mapper) -> {
      var directory = store.selection(id, List.of(templatePointId));
      var group = directory.group(id, expected);
      var selection = directory.select(group, templatePointId);
      if (!selection.missing().isEmpty())
        throw failure("/bindings/" + selection.missing().get(0), "BINDING_MISSING");

      var snapshot = snapshots.freeze(new Identity(id), new Revision(revision),
          stream(mapper, access, selection.origin()), selection.spec().contract(),
          group.members().stream().map(Identity::new).toList(), selection.bindings());
      catalog.persist(mapper, snapshot);

      var refs = new ArrayList<>(group.snapshots());
      var ref = Reference.of(snapshot.ref());
      if (!refs.contains(ref)) refs.add(ref);
      var updated = new Group(id, next(expected), group.members(), refs);
      store.updateGroup(group, updated);
      return updated.revision();
    });
  }

  /** 先锁空间目录再复核机组修订。返回精确引用，避免把多流版本送入只支持单流的旧选点器。 */
  public SnapshotRef freezeRoles(Access access, Identity groupId, Revision expected,
                                 Revision revision, RoleSelection selection) {
    access.check(true);

    return sessions.transaction(mapper -> {
      var directory = open(mapper, access, true).selection(groupId.value(),
          selection.templateByRole().values().stream().map(Identity::value).distinct().toList());
      access.check(true);
      var group = directory.group(groupId.value(), expected.value());
      var content = directory.selectRoles(group, selection, origin -> stream(mapper, access, origin));

      var snapshot = snapshots.freezeRoles(access.space(), groupId, revision, content);
      catalog.persistRoles(mapper, snapshot);
      access.check(true);
      return snapshot.ref();
    });
  }

  /** 客户端只选模板点和成员角色。属性按实际继承版本读取，未确认或跨版本定义不一致时拒绝冻结。 */
  public Reference freezeModel(Access access, String id, String expected, String revision,
                               String memberRole, Map<String, String> roles) {
    access.check(true);
    var templates = new LinkedHashMap<Identity, Identity>();
    roles.forEach((role, point) -> templates.put(new Identity(role), new Identity(point)));
    return sessions.transaction(mapper -> {
      var store = open(mapper, access, true);
      var directory = store.selection(id, List.copyOf(roles.values()));
      var group = directory.group(id, expected);
      store.load(directory, Kind.TEMPLATE, directory.assets().values().stream()
          .map(Asset::templateId).distinct().toList());
      var versions = store.versions(directory.templates().values());
      var inherited = store.inherited();
      var values = store.values(group.members());
      var specs = new LinkedHashMap<Identity, MultiRoleSnapshot.AttributeSpec>();
      var members = new LinkedHashMap<Identity, MultiRoleSnapshot.Member>();
      for (var member : group.members()) {
        var asset = directory.assets().get(member);
        var version = AssetModel.version(versions, asset.templateId(), inherited.get(member));
        var confirmed = values.getOrDefault(member, Map.of());
        AssetModel.validate(version, confirmed);

        var attributes = new LinkedHashMap<Identity, MultiRoleSnapshot.Attribute>();
        for (var attribute : version.attributes()) {
          var key = new Identity(attribute.id());
          var spec = new MultiRoleSnapshot.AttributeSpec(ValueType.Primitive.valueOf(attribute.type()),
              attribute.unit());
          require(spec.equals(specs.computeIfAbsent(key, ignored -> spec)),
              "/attributes", "ATTRIBUTE_CONFLICT");
          attributes.put(key, new MultiRoleSnapshot.Attribute(attribute.parse(confirmed.get(attribute.id())),
              attribute.unit()));
        }
        members.put(new Identity(member), new MultiRoleSnapshot.Member(new Identity(memberRole), attributes));
      }

      var selection = new RoleSelection(templates, specs, members);
      var content = directory.selectRoles(group, selection, origin -> stream(mapper, access, origin));
      var snapshot = snapshots.freezeRoles(access.space(), new Identity(id), new Revision(revision), content);
      catalog.persistRoles(mapper, snapshot);
      access.check(true);
      return Reference.of(snapshot.ref());
    });
  }

  public MultiRoleSnapshot readModel(Access access, SnapshotRef ref) {
    var snapshot = catalog.readAny(access.scope(ref), ref);
    access.check(false);
    if (snapshot instanceof MultiRoleSnapshot model) return model;
    throw failure("/snapshot", "UNSUPPORTED_VERSION");
  }

  public record ModelDifference(List<String> added, List<String> removed, List<String> memberChanges,
                                List<String> bindingChanges, boolean definitionsChanged) {}

  public ModelDifference compareModels(Access access, SnapshotRef before, SnapshotRef after) {
    if (!before.groupId().equals(after.groupId())) throw new SecurityException("SCOPE_DENIED");
    access.scope(before);
    access.scope(after);
    var first = readModel(access, before).content();
    var last = readModel(access, after).content();
    var old = first.members().keySet();
    var current = last.members().keySet();
    var common = current.stream().filter(old::contains).toList();
    return new ModelDifference(
        current.stream().filter(id -> !old.contains(id)).map(Identity::value).sorted().toList(),
        old.stream().filter(id -> !current.contains(id)).map(Identity::value).sorted().toList(),
        common.stream().filter(id -> !first.members().get(id).equals(last.members().get(id)))
            .map(Identity::value).sorted().toList(),
        common.stream().filter(id -> !first.bindings().get(id).equals(last.bindings().get(id)))
            .map(Identity::value).sorted().toList(),
        !first.componentRoles().equals(last.componentRoles()) || !first.attributeSpecs().equals(last.attributeSpecs()));
  }

  public AssetBindingSnapshot read(Access access, SnapshotRef ref) {
    var result = catalog.read(access.scope(ref), ref);
    access.check(false);
    return result;
  }

  /** 读取精确引用时沿用空间授权和读后过期检查，旧版业务仍只接收单角色快照。 */
  public BindingSnapshot readAny(Access access, SnapshotRef ref) {
    var result = catalog.readAny(access.scope(ref), ref);
    access.check(false);
    return result;
  }

  public record Comparison(AssetBindingSnapshot before, Difference difference) {}

  /** 对比历史与待补绑候选，基准必须是仍可读的同空间机组精确版本。 */
  public Comparison compare(Access access, SnapshotRef ref, String groupRevision) {
    return compareDirectory(access, ref, Objects.requireNonNull(groupRevision));
  }

  /** 准入由资产方在同一次目录读取中确定当前机组和绑定，避免由浏览器指定待比较的范围。 */
  public Comparison compareCurrent(Access access, SnapshotRef ref) {
    return compareDirectory(access, ref, null);
  }

  private Comparison compareDirectory(Access access, SnapshotRef ref, String groupRevision) {
    var before = read(access, ref);
    var directory = sessions.read(mapper -> open(mapper, access, false).selection(
        ref.groupId().value(), List.of(before.template().templatePointId().value())));
    var group = groupRevision == null ? directory.groups().get(ref.groupId().value())
        : directory.group(ref.groupId().value(), groupRevision);
    if (group == null) throw new IllegalArgumentException("SNAPSHOT_UNAVAILABLE");
    var selection = directory.select(group, before.template().templatePointId().value());
    access.check(false);
    boolean changedStream = selection.origin() != null && !before.stream().ref().equals(selection.origin().ref());
    return new Comparison(before, difference(before, group.members(), selection.bindings(),
        selection.missing(), changedStream));
  }

  public Difference compare(Access access, SnapshotRef before, SnapshotRef after) {
    if (!before.groupId().equals(after.groupId())) throw new SecurityException("SCOPE_DENIED");
    access.scope(before);
    access.scope(after);
    var first = read(access, before);
    var second = read(access, after);
    boolean changedSource = !first.stream().ref().equals(second.stream().ref())
        || !first.template().equals(second.template());
    return difference(first, second.members().stream().map(Identity::value).toList(),
        second.bindings(), List.of(), changedSource);
  }

  static Difference difference(AssetBindingSnapshot before, List<String> members,
                               Map<Identity, Binding> bindings, List<String> missing, boolean changedSource) {
    var previous = before.members().stream().map(Identity::value).toList();
    var old = new HashSet<>(previous);
    var current = new HashSet<>(members);
    var changed = new LinkedHashSet<>(previous);
    changed.addAll(members);
    if (!changedSource) {
      changed.removeIf(id -> old.contains(id) && current.contains(id)
          && before.bindings().get(new Identity(id)).equals(bindings.get(new Identity(id))));
    }
    return new Difference(members, members.stream().filter(id -> !old.contains(id)).toList(),
        previous.stream().filter(id -> !current.contains(id)).toList(), missing, List.copyOf(changed));
  }

  private Receipt edit(Access access, String id, BiFunction<DirectoryStore, CatalogMapper, String> update) {
    access.check(true);
    new Identity(id);
    String space = access.space().value();

    return sessions.transaction(mapper -> {
      var store = open(mapper, access, true);
      var revision = update.apply(store, mapper);
      mapper.edited(space);
      access.check(true);
      return new Receipt(space, id, revision);
    });
  }

  private DirectoryStore open(CatalogMapper mapper, Access access, boolean edit) {
    var store = new DirectoryStore(mapper, access.space().value());
    store.open(edit);
    access.check(edit);
    return store;
  }
}
