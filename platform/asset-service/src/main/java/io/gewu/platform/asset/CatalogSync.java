package io.gewu.platform.asset;

import io.gewu.platform.asset.AssetCatalog.Grant;
import io.gewu.platform.asset.persistence.*;
import io.gewu.platform.asset.persistence.SourceCatalogMapper.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.PointField;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.util.*;

/** 资产方独占候选及来源身份。对端只提供事实，任何预览都不能创建采集点或改变业务绑定。 */
public final class CatalogSync {
  public enum Method { HTTP, CSV, XLSX, DISCOVERY }
  public enum State { ADD, MATCH, RENAME, RETAIN }
  public record Change(String deviceId, String pointCode, String fieldPath, String type, String unit,
                       String deviceName, String pointName, String acquisitionPointId, State state) {}
  public record Review(String spaceId, String sourceInstanceId, String snapshotVersion,
                       Method method, boolean confirmed, List<Change> rows) {}

  private record CodeKey(String device, String code) {}
  private record FieldKey(String device, String path) {}

  private final CatalogSessions sessions;
  private final AssetCatalog catalog;
  private final DataStreamJsonCodec streams = new DataStreamJsonCodec();

  CatalogSync(CatalogSessions sessions, AssetCatalog catalog) {
    this.sessions = sessions;
    this.catalog = catalog;
  }

  /** 首次插入与并发重读均锁定相同的来源行。断页、旧版、同版异文及身份冲突不推进候选。 */
  public Review preview(Grant grant, DataStreamContract stream, Method method, SourceBatch batch) {
    var source = Source.of(stream.ref());
    grant.requireAccess(source.spaceId(), true);
    if (!source.equals(batch.source())) throw new SecurityException();
    var incoming = new Preview(batch.version().value(), method.name(), streams.writeStream(stream),
        batch.body(), false);

    return sessions.transaction(mapper -> {
      mapper.ensurePreview(source, incoming);
      var previous = mapper.preview(source, true);
      int order = batch.version().compareTo(new Revision(previous.version()));
      if (order < 0) throw new IllegalArgumentException("STALE_SNAPSHOT");
      if (order == 0) {
        requireSame(previous, stream, Optional.of(batch), method == Method.HTTP);
      } else {
        mapper.replacePreview(source, incoming);
      }

      var result = difference(mapper, stream, batch, order == 0 ? previous : incoming);
      grant.requireAccess(source.spaceId(), true);
      return result;
    });
  }

  /** 查询和确认均以宿主的当前来源授权为准。外部来源须在进入事务前重新取得完整版本。 */
  public Review current(Grant grant, DataStreamContract stream, Optional<SourceBatch> external) {
    var source = Source.of(stream.ref());
    grant.requireAccess(source.spaceId(), false);
    return sessions.read(mapper -> {
      var stored = requirePreview(mapper, source, false);
      var batch = requireSame(stored, stream, external, external.isPresent());

      var result = difference(mapper, stream, batch, stored);
      grant.requireAccess(source.spaceId(), false);
      return result;
    });
  }

  /** 先锁来源，再沿用流修订、设备、点的锁序。重发原点号可查证，换号或缺报均整批拒绝。 */
  public Review confirm(Grant grant, DataStreamContract stream, Revision expected,
                        Optional<SourceBatch> external, Map<Identity, Map<String, Identity>> devices) {
    var source = Source.of(stream.ref());
    grant.requireAccess(source.spaceId(), true);

    return sessions.transaction(mapper -> {
      var stored = requirePreview(mapper, source, true);
      if (!stored.version().equals(expected.value())) throw new IllegalArgumentException("STALE_SNAPSHOT");
      var batch = requireSame(stored, stream, external, external.isPresent());
      if (!batch.entries().isEmpty()) mapper.ensureStream(stream.ref(), stored.declaration());

      var review = difference(mapper, stream, batch, stored);
      validateSelection(review, devices);
      if (stored.confirmed()) {
        grant.requireAccess(source.spaceId(), true);
        return review;
      }

      if (!devices.isEmpty()) catalog.registerBatch(mapper, grant, stream, devices);
      var points = batch.entries().stream().map(CatalogSync::point).toList();
      for (int offset = 0; offset < points.size(); offset += 100) {
        mapper.rememberPoints(source, points.subList(offset, Math.min(offset + 100, points.size())));
      }
      mapper.confirmPreview(source);

      var result = difference(mapper, stream, batch, mapper.preview(source, false));
      grant.requireAccess(source.spaceId(), true);
      return result;
    });
  }

  private static Preview requirePreview(CatalogMapper mapper, Source source, boolean lock) {
    var preview = mapper.preview(source, lock);
    if (preview == null) throw new IllegalArgumentException("PREVIEW_NOT_FOUND");
    return preview;
  }

  private SourceBatch requireSame(Preview stored, DataStreamContract stream,
                                  Optional<SourceBatch> incoming, boolean external) {
    if (stored.method().equals(Method.HTTP.name()) != external) throw new SecurityException();
    var saved = SourceBatch.read(Source.of(stream.ref()), stored.pages());
    if (!stored.version().equals(saved.version().value())) throw new IllegalStateException("PREVIEW_INTEGRITY");

    incoming.ifPresent(saved::requireSame);
    if (!streams.readStream(stored.declaration()).equals(stream))
      throw new IllegalArgumentException("STREAM_REVISION_CONFLICT");
    return saved;
  }

  private static void validateSelection(Review review, Map<Identity, Map<String, Identity>> devices) {
    int matched = 0;
    for (var row : review.rows()) {
      if (row.state() == State.RETAIN) continue;
      var id = devices.getOrDefault(new Identity(row.deviceId()), Map.of()).get(row.fieldPath());
      if (id == null) {
        if (row.state() == State.ADD) throw new IllegalArgumentException("POINT_SET_MISMATCH");
        continue;
      }
      if (row.acquisitionPointId() != null && !id.value().equals(row.acquisitionPointId()))
        throw new IllegalArgumentException("ACQUISITION_POINT_CONFLICT");
      matched++;
    }
    if (devices.values().stream().anyMatch(Map::isEmpty)
        || matched != devices.values().stream().mapToInt(Map::size).sum())
      throw new IllegalArgumentException("POINT_SET_MISMATCH");
  }

  /** 跨流修订以物理来源核对点码和路径，名称仅供展示。旧登记由精确流声明补足点码。 */
  private Review difference(CatalogMapper mapper, DataStreamContract stream, SourceBatch batch, Preview preview) {
    var declaration = mapper.stream(stream.ref());
    if (declaration != null && !stream.equals(streams.readStream(declaration)))
      throw new IllegalArgumentException("STREAM_REVISION_CONFLICT");

    var known = new HashMap<CodeKey, KnownPoint>();
    var paths = new HashMap<FieldKey, String>();
    for (var point : mapper.knownPoints(batch.source(), SourceBatch.MAX_POINTS + 1)) {
      known.put(new CodeKey(point.device(), point.code()), point);
      paths.put(new FieldKey(point.device(), point.path()), point.code());
    }
    var registered = new LinkedHashMap<FieldKey, String>();
    for (var row : mapper.comparisonPoints(stream.ref(), SourceBatch.MAX_POINTS + 1))
      registered.put(new FieldKey(row.deviceId(), row.path()), row.pointId());

    var fields = new HashMap<String, PointField>();
    stream.fields().forEach(field -> fields.put(field.fieldPath(), field));
    var counts = new HashMap<String, Integer>();
    var changes = new ArrayList<Change>();
    int newKeys = 0;
    for (var entry : batch.entries()) {
      var incoming = point(entry);
      var key = new CodeKey(incoming.device(), incoming.code());
      var path = new FieldKey(incoming.device(), incoming.path());
      var old = known.get(key);
      if (old == null) newKeys++;
      if (!paths.getOrDefault(path, incoming.code()).equals(incoming.code())
          || old != null && (!old.path().equals(incoming.path()) || !old.type().equals(incoming.type())
          || !old.unit().equals(incoming.unit())))
        throw new IllegalArgumentException("POINT_CODE_REUSED");
      if (!entry.field().equals(fields.get(incoming.path())))
        throw new IllegalArgumentException("FIELD_MISMATCH");

      counts.merge(incoming.device(), 1, Integer::sum);
      var id = registered.remove(path);
      var state = id == null ? State.ADD : old != null && !old.equals(incoming) ? State.RENAME : State.MATCH;
      changes.add(change(incoming, id, state));
    }
    if (stream.fields().size() > 32 || counts.values().stream().anyMatch(n -> n != fields.size()))
      throw new IllegalArgumentException("POINT_SET_MISMATCH");
    if (known.size() + newKeys > SourceBatch.MAX_POINTS
        || changes.size() + registered.size() > SourceBatch.MAX_POINTS)
      throw new IllegalArgumentException("DIRECTORY_LIMIT");

    registered.forEach((key, id) -> {
      var field = fields.get(key.path());
      if (field == null) throw new IllegalStateException("STREAM_INTEGRITY");
      var old = known.get(new CodeKey(key.device(), field.pointCode().value()));
      if (old == null) {
        old = point(new Entry(new Identity(key.device()), key.device(), field.pointCode().value(), field));
      }
      changes.add(change(old, id, State.RETAIN));
    });
    return new Review(batch.source().spaceId().value(), batch.source().sourceInstanceId().value(),
        preview.version(), Method.valueOf(preview.method()), preview.confirmed(), List.copyOf(changes));
  }

  private static KnownPoint point(Entry entry) {
    var field = entry.field();
    return new KnownPoint(entry.deviceId().value(), field.pointCode().value(), field.fieldPath(),
        field.type().toString(), field.unit(), entry.deviceName(), entry.pointName());
  }

  private static Change change(KnownPoint point, String id, State state) {
    return new Change(point.device(), point.code(), point.path(), point.type(), point.unit(),
        point.deviceName(), point.pointName(), id, state);
  }
}
