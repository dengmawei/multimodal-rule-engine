package io.gewu.platform.asset;

import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.CatalogMapper.Row;
import io.gewu.platform.asset.persistence.CatalogSessions;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.util.*;
import javax.sql.DataSource;

/** 只接受服务端已核定的访问范围。设备目录与规则快照分开授权，读取历史版本也要核对当前权限。 */
public final class AssetCatalog {
  public record Grant(ReadScope scope, boolean manageDevices, boolean manageBindings,
                      boolean readDevices, long validUntilMillis) {
    public Grant { Objects.requireNonNull(scope); }

    public Grant(ReadScope scope, boolean manageDevices, boolean manageBindings) {
      this(scope, manageDevices, manageBindings, manageDevices, Long.MAX_VALUE);
    }

    public void requireAccess(Identity space, boolean write) {
      if (!scope.spaceId().equals(space) || !readDevices || (write && !manageDevices)
          || System.currentTimeMillis() >= validUntilMillis) throw denied();
    }
  }

  public record Directory(DataStreamContract stream, List<Point> points, String nextAfter) {}

  public record Point(Identity device, String path, Identity acquisitionPoint) {}

  private final CatalogSessions sessions;
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final AssetBindingSnapshotJsonCodec snapshots = new AssetBindingSnapshotJsonCodec();

  public AssetCatalog(DataSource source) {
    sessions = new CatalogSessions(source);
  }

  /** 试解析可以使用未登记的草案，但不能借已有修订替换来源、字段或解析规则。此处不创建目录。 */
  public void checkPreview(Grant grant, DataStreamContract stream) {
    if (grant == null) throw denied();
    grant.requireAccess(stream.ref().spaceId(), false);

    String stored = sessions.transaction(mapper -> mapper.stream(stream.ref()));
    if (stored != null && !stream.equals(streams.readStream(stored)))
      throw new IllegalArgumentException("STREAM_REVISION_CONFLICT");
  }

  /** 锁顺序为流修订、设备、采集点。相同清单允许重试，任一点冲突都回滚整个登记。 */
  public void register(Grant grant, DataStreamContract stream, Identity device,
                       Map<String, Identity> selected) {
    registerBatch(grant, stream, Map.of(device, selected));
  }

  /** 同一流的一批设备共用事务。先规范排序再批量写入，唯一键竞争后比对整批，禁止部分成功。 */
  public void registerBatch(Grant grant, DataStreamContract stream, Map<Identity, Map<String, Identity>> batch) {
    if (grant == null) throw denied();
    grant.requireAccess(stream.ref().spaceId(), true);
    sessions.transaction(mapper -> {
      registerBatch(mapper, grant, stream, batch);
      return null;
    });
  }

  public CatalogSync synchronization() {
    return new CatalogSync(sessions, this);
  }

  /** 同步确认复用原登记事务，保证候选确认标志与实际点号同时提交。 */
  void registerBatch(CatalogMapper mapper, Grant grant, DataStreamContract stream,
                     Map<Identity, Map<String, Identity>> batch) {
    if (batch.isEmpty()) throw new IllegalArgumentException("EMPTY_BATCH");

    var devices = new TreeSet<String>();
    var rows = new ArrayList<Row>();
    var ids = new HashSet<Identity>();
    batch.forEach((device, points) -> {
      devices.add(device.value());
      if (points.size() != stream.fields().size()) throw new IllegalArgumentException("POINT_SET_MISMATCH");
      for (var field : stream.fields()) {
        var point = points.get(field.fieldPath());
        if (point == null) throw new IllegalArgumentException("POINT_SET_MISMATCH");
        if (!ids.add(point)) throw new IllegalArgumentException("ACQUISITION_POINT_CONFLICT");
        rows.add(new Row(device.value(), field.fieldPath(), point.value()));
      }
    });
    rows.sort(Comparator.comparing(Row::deviceId).thenComparing(Row::path));

    var ref = stream.ref();
    mapper.ensureStream(ref, streams.writeStream(stream));
    requireStream(mapper, stream);

    mapper.ensureDevices(ref, List.copyOf(devices));
    mapper.ensurePoints(ref, rows);
    if (!rows.equals(mapper.selectPoints(ref, List.copyOf(devices))))
      throw new IllegalArgumentException("ACQUISITION_POINT_CONFLICT");

    // 等待数据库行锁可能耗尽委托有效期。提交前复核，过期则整笔撤销。
    grant.requireAccess(ref.spaceId(), true);
  }

  /** 仅供目录管理员读取该流修订的采集点。运行期间不得按读数回查管理库。 */
  public List<Point> points(Grant grant, DataStreamContract stream) {
    requireCatalog(grant, stream);
    return sessions.transaction(mapper -> {
      requireStream(mapper, stream);
      return mapper.selectPoints(stream.ref(), null).stream()
          .map(row -> new Point(new Identity(row.deviceId()), row.path(), new Identity(row.pointId())))
          .toList();
    });
  }

  /** 查询已登记的冻结版本。按设备翻页，保证同一设备的字段落在同一页。 */
  public Directory directory(Grant grant, Identity space, Identity streamId, Revision revision,
                             Revision parser, Identity after, int limit) {
    if (grant == null) throw denied();
    grant.requireAccess(space, false);
    if (limit < 1 || limit > 100) throw new IllegalArgumentException("PAGE_LIMIT");

    return sessions.transaction(mapper -> {
      String body = mapper.declaration(space.value(), streamId.value(), revision.value(), parser.value());
      if (body == null) throw new IllegalArgumentException("STREAM_NOT_FOUND");
      var stream = streams.readStream(body);
      var ref = stream.ref();
      if (!space.equals(ref.spaceId()) || !streamId.equals(ref.streamId())
          || !revision.equals(ref.streamRevision()) || !parser.equals(ref.parserRevision()))
        throw new IllegalStateException("STREAM_INTEGRITY");

      var page = mapper.devices(ref, after == null ? null : after.value(), limit + 1);
      var devices = page.subList(0, Math.min(limit, page.size()));
      List<Point> points = devices.isEmpty() ? List.of() : mapper.selectPoints(ref, devices).stream()
          .map(row -> new Point(new Identity(row.deviceId()), row.path(), new Identity(row.pointId())))
          .toList();

      grant.requireAccess(space, false);
      return new Directory(stream, points, page.size() > limit ? page.get(limit - 1) : null);
    });
  }

  /** 以显式成员清单校验分母。绑定须指向同一流修订下已登记的设备字段及采集点。 */
  public SnapshotRef freeze(Grant grant, Identity group, Revision revision, DataStreamContract stream,
                            TemplatePoint template, List<Identity> members, Map<Identity, Binding> bindings) {
    if (grant == null || !grant.manageBindings() || !grant.scope().groupIds().contains(group)
        || !grant.scope().spaceId().equals(stream.ref().spaceId())
        || System.currentTimeMillis() >= grant.validUntilMillis()) throw denied();

    var snapshot = snapshots.freeze(group, revision, stream, template, members, bindings);
    return sessions.transaction(mapper -> {
      persist(mapper, snapshot);
      if (System.currentTimeMillis() >= grant.validUntilMillis()) throw denied();
      return snapshot.ref();
    });
  }

  /** 在调用方的资产事务内核对登记目录。相同引用仅允许正文完全相同的重试。 */
  void persist(CatalogMapper mapper, AssetBindingSnapshot snapshot) {
    var expected = snapshot.bindings().values().stream().map(binding -> new Row(
        binding.deviceId().value(), binding.fieldPath(), binding.acquisitionPointId().value())).toList();
    String body = snapshots.write(snapshot);

    requireStream(mapper, snapshot.stream());
    var devices = expected.stream().map(Row::deviceId).toList();
    var registered = new HashSet<>(mapper.selectPoints(snapshot.stream().ref(), devices));
    if (!registered.containsAll(expected)) throw new IllegalArgumentException("UNREGISTERED_BINDING");

    store(mapper, snapshot.ref(), body);
  }

  /** 流声明由同一事务按完整修订读出。按流批量核对设备及点身份，全部成功才允许写快照。 */
  void persistRoles(CatalogMapper mapper, MultiRoleSnapshot snapshot) {
    var expected = new HashMap<DataStreamContract.StreamRef, Set<Row>>();
    snapshot.content().bindings().values().forEach(roles -> roles.values().forEach(binding -> {
      var point = binding.point();
      expected.computeIfAbsent(binding.stream(), ignored -> new HashSet<>())
          .add(new Row(point.deviceId().value(), point.fieldPath(), point.acquisitionPointId().value()));
    }));

    expected.forEach((stream, rows) -> {
      var devices = rows.stream().map(Row::deviceId).distinct().toList();
      if (!new HashSet<>(mapper.selectPoints(stream, devices)).containsAll(rows))
        throw new IllegalArgumentException("UNREGISTERED_BINDING");
    });

    store(mapper, snapshot.ref(), snapshots.writeRoles(snapshot));
  }

  private void store(CatalogMapper mapper, SnapshotRef ref, String body) {
    mapper.ensureSnapshot(ref.spaceId().value(), ref.groupId().value(), ref.revision().value(), body);
    if (!body.equals(mapper.snapshot(ref.spaceId().value(), ref.groupId().value(), ref.revision().value())))
      throw new IllegalArgumentException("SNAPSHOT_REVISION_CONFLICT");
  }

  public AssetManagement management() {
    return new AssetManagement(sessions, this);
  }

  public AssetBindingSnapshot read(ReadScope scope, SnapshotRef ref) {
    return original(readAny(scope, ref));
  }

  public BindingSnapshot readAny(ReadScope scope, SnapshotRef ref) {
    if (scope == null || ref == null || !scope.permits(ref)) throw denied();

    return sessions.transaction(mapper -> load(mapper, scope, ref));
  }

  private static AssetBindingSnapshot original(BindingSnapshot snapshot) {
    if (snapshot instanceof AssetBindingSnapshot original) return original;
    throw new IllegalArgumentException("UNSUPPORTED_VERSION");
  }

  private BindingSnapshot load(CatalogMapper mapper, ReadScope scope, SnapshotRef ref) {
    String body = mapper.snapshot(ref.spaceId().value(), ref.groupId().value(), ref.revision().value());
    if (body == null) throw new IllegalArgumentException("SNAPSHOT_UNAVAILABLE");
    return snapshots.readAny(body, ref, scope);
  }

  /** 持有身份由服务端从已授权的发布或运行产生，禁止直接采用客户端自报的 owner。 */
  public record Holder(Identity space, Identity owner) {
    public Holder {
      Objects.requireNonNull(space);
      Objects.requireNonNull(owner);
    }
  }

  public void retain(ReadScope current, SnapshotRef ref, Holder holder) {
    requireOwner(ref, holder);
    if (current == null || !current.permits(ref)) throw denied();

    sessions.transaction(mapper -> {
      load(mapper, current, ref);
      mapper.ensureHolder(ref, holder.owner().value(), false);
      requireActive(mapper, ref, holder);
      return null;
    });
  }

  /** 归还只核对原持有者及精确版本，读权撤销后仍可清理。释放先到时写终态，防止迟到占用。 */
  public void release(SnapshotRef ref, Holder holder) {
    requireOwner(ref, holder);

    sessions.transaction(mapper -> {
      String owner = holder.owner().value();
      mapper.ensureHolder(ref, owner, true);
      if (mapper.released(ref, owner) == null) throw new IllegalStateException("HOLDER_CONFLICT");
      mapper.release(ref, owner);
      return null;
    });
  }

  public AssetBindingSnapshot held(ReadScope current, SnapshotRef ref, Holder holder) {
    return original(heldAny(current, ref, holder));
  }

  public BindingSnapshot heldAny(ReadScope current, SnapshotRef ref, Holder holder) {
    requireOwner(ref, holder);
    if (current == null || !current.permits(ref)) throw denied();

    return sessions.transaction(mapper -> {
      requireActive(mapper, ref, holder);
      return load(mapper, current, ref);
    });
  }

  private static void requireActive(CatalogMapper mapper, SnapshotRef ref, Holder holder) {
    if (!Boolean.FALSE.equals(mapper.released(ref, holder.owner().value())))
      throw new IllegalStateException("SNAPSHOT_NOT_HELD");
  }

  private static void requireOwner(SnapshotRef ref, Holder holder) {
    if (ref == null || holder == null || !holder.space().equals(ref.spaceId())) throw denied();
  }

  private static void requireCatalog(Grant grant, DataStreamContract stream) {
    if (grant == null) throw denied();
    grant.requireAccess(stream.ref().spaceId(), true);
  }

  private void requireStream(CatalogMapper mapper, DataStreamContract stream) {
    String stored = mapper.stream(stream.ref());
    if (stored == null || !stream.equals(streams.readStream(stored)))
      throw new IllegalArgumentException("STREAM_REVISION_CONFLICT");
  }

  private static SecurityException denied() {
    return new SecurityException("SCOPE_DENIED");
  }
}
