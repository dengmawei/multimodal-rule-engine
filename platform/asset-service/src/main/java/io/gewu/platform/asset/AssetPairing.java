package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;

import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.DirectoryStore;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WireException;
import java.util.*;
import java.util.function.Function;

/** bindings 工作表只提供定位键。字段、类型、单位和占用状态必须来自同一空间的权威目录。 */
public final class AssetPairing {
  private AssetPairing() {}

  public record Row(Origin stream, String deviceId, String pointCode, String acquisitionPointId,
                    String assetId, String businessPointId, String assetRevision) {
    public Row {
      stream.ref();
      new Identity(deviceId);
      new Identity(pointCode);
      new Identity(acquisitionPointId);
      new Identity(assetId);
      new Identity(businessPointId);
      new Revision(assetRevision);
    }

    Key key() {
      return new Key(stream.sourceInstanceId(), deviceId, pointCode);
    }
  }
  public record Check(int line, String code, String fieldPath) {}
  record Key(String source, String device, String code) {}

  static Map<Key, Set<String>> owners(DirectoryStore store, CatalogMapper db, String space, List<String> devices) {
    var existing = AssetDirectory.empty();
    store.load(existing, Kind.ASSET, db.boundAssets(space, devices));
    var result = new HashMap<Key, Set<String>>();
    for (var asset : existing.assets().values()) {
      for (var point : asset.points()) {
        var binding = point.binding();
        if (binding == null) continue;
        var key = new Key(binding.stream().sourceInstanceId(), binding.deviceId(), point.pointCode());
        result.computeIfAbsent(key, ignored -> new HashSet<>()).add(point.businessPointId());
      }
    }
    return result;
  }

  static void available(Map<Key, Set<String>> owners, Origin origin, String device, String code, String business) {
    var used = owners.get(new Key(origin.sourceInstanceId(), device, code));
    require(used == null || used.equals(Set.of(business)), "/acquisitionPointId", "SOURCE_OCCUPIED");
  }

  static List<Check> check(AssetManagement.Access access, DirectoryStore store, CatalogMapper mapper,
                           List<Row> rows, Function<Origin, DataStreamContract> load) {
    require(!rows.isEmpty() && rows.size() <= 500, "/rows", "BATCH_LIMIT");
    var devices = new LinkedHashMap<Origin, Set<String>>();
    var sources = new HashMap<Key, Integer>();
    var targets = new HashMap<String, Integer>();
    for (var row : rows) {
      if (!access.space().equals(row.stream().ref().spaceId())) throw new SecurityException("SCOPE_DENIED");
      devices.computeIfAbsent(row.stream(), ignored -> new LinkedHashSet<>()).add(row.deviceId());
      sources.merge(row.key(), 1, Integer::sum);
      targets.merge(row.businessPointId(), 1, Integer::sum);
    }

    var directory = AssetDirectory.empty();
    store.load(directory, Kind.ASSET, rows.stream().map(Row::assetId).distinct().toList());
    var owners = owners(store, mapper, access.space().value(), rows.stream().map(Row::deviceId).distinct().toList());
    var streams = new HashMap<Origin, DataStreamContract>();
    var registered = new HashMap<Origin, Map<String, CatalogMapper.Row>>();
    devices.forEach((origin, ids) -> {
      var stream = load.apply(origin);
      streams.put(origin, stream);
      var points = new HashMap<String, CatalogMapper.Row>();
      mapper.selectPoints(stream.ref(), List.copyOf(ids)).forEach(p -> points.put(p.pointId(), p));
      registered.put(origin, points);
    });

    var producers = PointProduction.occupied(mapper, access.space().value());
    var result = new ArrayList<Check>();
    for (var row : rows) {
      int line = result.size() + 2;
      try {
        require(targets.get(row.businessPointId()) == 1, "/rows", "DUPLICATE_TARGET");
        require(!producers.contains(row.businessPointId()), "/rows", "POINT_PRODUCER_CONFLICT");
        require(sources.get(row.key()) == 1, "/rows", "DUPLICATE_SOURCE");
        var asset = directory.assets().get(row.assetId());
        require(asset != null, "/assetId", "ASSET_NOT_FOUND");
        var point = asset.points().stream().filter(p -> p.businessPointId().equals(row.businessPointId()))
            .findFirst().orElseThrow(() -> failure("/businessPointId", "POINT_NOT_FOUND"));
        var input = registered.get(row.stream()).get(row.acquisitionPointId());
        require(input != null && input.deviceId().equals(row.deviceId()) && point.pointCode().equals(row.pointCode()),
            "/acquisitionPointId", "UNREGISTERED_BINDING");
        validateBinding(point, input.path(), streams.get(row.stream()));
        var old = point.binding();
        if (old != null && old.stream().equals(row.stream()) && old.deviceId().equals(row.deviceId())
            && old.acquisitionPointId().equals(input.pointId()) && old.fieldPath().equals(input.path())) {
          result.add(new Check(line, "UNCHANGED", input.path()));
          continue;
        }

        require(asset.revision().equals(row.assetRevision()), "/assetRevision", "ASSET_REVISION_CONFLICT");
        available(owners, row.stream(), row.deviceId(), row.pointCode(), row.businessPointId());
        result.add(new Check(line, old == null ? "ADD" : "REPLACE", input.path()));
      } catch (WireException invalid) {
        result.add(new Check(line, invalid.diagnostic().code(), null));
      }
    }
    return List.copyOf(result);
  }
}
