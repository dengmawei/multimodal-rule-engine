package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;

import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.CatalogSessions;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiFunction;
import tools.jackson.databind.json.JsonMapper;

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
                     Collection<Asset> assets, Collection<Group> groups) {}
  public record Receipt(String spaceId, String id, String revision) {}
  public record Difference(List<String> members, List<String> added, List<String> removed,
                           List<String> missing, List<String> bindingChanges) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final CatalogSessions sessions;
  private final AssetCatalog catalog;
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final AssetBindingSnapshotJsonCodec snapshots = new AssetBindingSnapshotJsonCodec();

  AssetManagement(CatalogSessions sessions, AssetCatalog catalog) {
    this.sessions = sessions;
    this.catalog = catalog;
  }

  public View directory(Access access) {
    access.check(false);
    var directory = sessions.transaction(mapper -> load(mapper, access.space().value(), false));
    access.check(false);
    return new View(access.space().value(), access.writable(), directory.templates().values(),
        directory.assets().values(), directory.groups().values());
  }

  public Receipt template(Access access, String id, String expected, String name, List<Spec> points) {
    return edit(access, id, (directory, mapper) -> {
      directory.createTemplate(id, expected, name, points);
      return directory.templates().get(id).revision();
    });
  }

  public Receipt asset(Access access, String id, String expected, String name, String templateId,
                       String templateRevision, List<Inherited> points) {
    return edit(access, id, (directory, mapper) -> {
      directory.createAsset(id, expected, name, templateId, templateRevision, points);
      return directory.assets().get(id).revision();
    });
  }

  public Receipt extend(Access access, String id, String expected, Extension point) {
    return edit(access, id, (directory, mapper) -> {
      directory.extend(directory.asset(id, expected), point);
      return directory.assets().get(id).revision();
    });
  }

  public Receipt members(Access access, String id, String expected, List<String> members) {
    return edit(access, id, (directory, mapper) -> {
      directory.members(id, expected, members);
      return directory.groups().get(id).revision();
    });
  }

  public Receipt bind(Access access, String id, String expected, String business, Origin origin,
                      String acquisition, String device, String path) {
    return edit(access, id, (directory, mapper) -> {
      var asset = directory.asset(id, expected);
      var stream = stream(mapper, access, origin);
      var row = new CatalogMapper.Row(new Identity(device).value(), path, new Identity(acquisition).value());
      require(mapper.selectPoints(stream.ref(), List.of(device)).contains(row),
          "/acquisitionPointId", "UNREGISTERED_BINDING");

      directory.bind(asset, business, origin, acquisition, device, path, stream);
      return directory.assets().get(id).revision();
    });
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
    return edit(access, id, (directory, mapper) -> {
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
      directory.groups().put(id, updated);
      return updated.revision();
    });
  }

  /** 先锁空间目录再复核机组修订。返回精确引用，避免把多流版本送入只支持单流的旧选点器。 */
  public SnapshotRef freezeRoles(Access access, Identity groupId, Revision expected,
                                 Revision revision, RoleSelection selection) {
    access.check(true);

    return sessions.transaction(mapper -> {
      var directory = load(mapper, access.space().value(), true);
      access.check(true);
      var group = directory.group(groupId.value(), expected.value());
      var content = directory.selectRoles(group, selection, origin -> stream(mapper, access, origin));

      var snapshot = snapshots.freezeRoles(access.space(), groupId, revision, content);
      catalog.persistRoles(mapper, snapshot);
      access.check(true);
      return snapshot.ref();
    });
  }

  public AssetBindingSnapshot read(Access access, SnapshotRef ref) {
    var result = catalog.read(access.scope(ref), ref);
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
    var directory = sessions.transaction(mapper -> load(mapper, access.space().value(), false));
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

  private Receipt edit(Access access, String id, BiFunction<AssetDirectory, CatalogMapper, String> update) {
    access.check(true);
    new Identity(id);
    String space = access.space().value();

    return sessions.transaction(mapper -> {
      mapper.ensureDirectory(space, JSON.writeValueAsString(AssetDirectory.empty()));
      var directory = load(mapper, space, true);
      access.check(true);

      var revision = update.apply(directory, mapper);
      String body = JSON.writeValueAsString(directory);
      if (body.getBytes(StandardCharsets.UTF_8).length > 1_048_576)
        throw new IllegalArgumentException("DIRECTORY_LIMIT");

      mapper.saveDirectory(space, body);
      access.check(true);
      return new Receipt(space, id, revision);
    });
  }

  private AssetDirectory load(CatalogMapper mapper, String space, boolean lock) {
    String body = mapper.directory(space, lock);
    return body == null ? AssetDirectory.empty() : JSON.readValue(body, AssetDirectory.class);
  }
}
