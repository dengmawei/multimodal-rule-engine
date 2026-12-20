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
  public record Grant(ReadScope scope, boolean manageDevices, boolean manageBindings) {
    public Grant { Objects.requireNonNull(scope); }
  }

  public record Point(Identity device, String path, Identity acquisitionPoint) {}

  private final CatalogSessions sessions;
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();
  private final AssetBindingSnapshotJsonCodec snapshots = new AssetBindingSnapshotJsonCodec();

  public AssetCatalog(DataSource source) {
    sessions = new CatalogSessions(source);
  }

  /** 锁顺序为流修订、设备、采集点。相同清单允许重试，任一点冲突都回滚整个登记。 */
  public void register(Grant grant, DataStreamContract stream, Identity device,
                       Map<String, Identity> selected) {
    requireCatalog(grant, stream);
    var points = Map.copyOf(selected);
    if (points.size() != stream.fields().size() || new HashSet<>(points.values()).size() != points.size())
      throw new IllegalArgumentException("POINT_SET_MISMATCH");

    var rows = new ArrayList<Row>();
    for (var field : stream.fields()) {
      var point = points.get(field.fieldPath());
      if (point == null) throw new IllegalArgumentException("POINT_SET_MISMATCH");
      rows.add(new Row(device.value(), field.fieldPath(), point.value()));
    }
    rows.sort(Comparator.comparing(Row::path));

    sessions.transaction(mapper -> {
      var ref = stream.ref();
      mapper.ensureStream(ref, streams.writeStream(stream));
      requireStream(mapper, stream);

      mapper.ensureDevice(ref, device.value());
      mapper.ensurePoints(ref, rows);
      if (!rows.equals(mapper.selectPoints(ref, List.of(device.value()))))
        throw new IllegalArgumentException("ACQUISITION_POINT_CONFLICT");
      return null;
    });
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

  /** 以显式成员清单校验分母。绑定须指向同一流修订下已登记的设备字段及采集点。 */
  public SnapshotRef freeze(Grant grant, Identity group, Revision revision, DataStreamContract stream,
                            TemplatePoint template, List<Identity> members, Map<Identity, Binding> bindings) {
    if (grant == null || !grant.manageBindings() || !grant.scope().groupIds().contains(group)
        || !grant.scope().spaceId().equals(stream.ref().spaceId())) throw denied();

    var snapshot = snapshots.freeze(group, revision, stream, template, members, bindings);
    var expected = snapshot.bindings().values().stream().map(binding -> new Row(
        binding.deviceId().value(), binding.fieldPath(), binding.acquisitionPointId().value())).toList();
    String body = snapshots.write(snapshot);

    return sessions.transaction(mapper -> {
      requireStream(mapper, stream);
      var devices = expected.stream().map(Row::deviceId).toList();
      var registered = new HashSet<>(mapper.selectPoints(stream.ref(), devices));
      if (!registered.containsAll(expected)) throw new IllegalArgumentException("UNREGISTERED_BINDING");

      var ref = snapshot.ref();
      mapper.ensureSnapshot(ref.spaceId().value(), group.value(), revision.value(), body);
      if (!body.equals(mapper.snapshot(ref.spaceId().value(), group.value(), revision.value())))
        throw new IllegalArgumentException("SNAPSHOT_REVISION_CONFLICT");
      return ref;
    });
  }

  public AssetBindingSnapshot read(ReadScope scope, SnapshotRef ref) {
    if (scope == null || ref == null || !scope.permits(ref)) throw denied();

    return sessions.transaction(mapper -> load(mapper, scope, ref));
  }

  private AssetBindingSnapshot load(CatalogMapper mapper, ReadScope scope, SnapshotRef ref) {
    String body = mapper.snapshot(ref.spaceId().value(), ref.groupId().value(), ref.revision().value());
    if (body == null) throw new IllegalArgumentException("SNAPSHOT_UNAVAILABLE");
    return snapshots.read(body, ref, scope);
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
    if (grant == null || !grant.manageDevices() || !grant.scope().spaceId().equals(stream.ref().spaceId()))
      throw denied();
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
