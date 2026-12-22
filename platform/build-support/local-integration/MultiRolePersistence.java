import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.*;
import io.gewu.platform.json.*;
import java.nio.file.*;
import java.util.*;

/** 使用实际打包的资产服务，写入端只提供目录和角色选择，消费端与固定 JSON 逐字段比对。 */
class MultiRolePersistence {
  static Identity id(String value) { return new Identity(value); }
  static Revision rev(int value) { return new Revision(Integer.toString(value)); }
  static final Identity SPACE = id("plant-a");
  static final Identity GROUP = id("G1");
  static final ReadScope SCOPE = new ReadScope(SPACE, Set.of(GROUP));
  static final AssetCatalog.Grant GRANT = new AssetCatalog.Grant(SCOPE, true, true);
  static final AssetManagement.Access WRITE = new AssetManagement.Access(SPACE, true, Long.MAX_VALUE);
  static final AssetCatalog.Holder HOLDER = new AssetCatalog.Holder(SPACE, id("run-pressure"));
  static final SnapshotRef V1 = new SnapshotRef(SPACE, GROUP, rev(1),
      new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));

  static void equal(Object expected, Object actual) {
    if (!expected.equals(actual)) throw new AssertionError("expected " + expected + ", got " + actual);
  }

  static void reject(String code, Runnable action) {
    try {
      action.run();
      throw new AssertionError("accepted " + code);
    } catch (WireException failure) {
      equal(code, failure.diagnostic().code());
    } catch (IllegalStateException | IllegalArgumentException | SecurityException failure) {
      equal(code, failure.getMessage());
    }
  }

  static Member pump(double power) {
    return new Member(id("pump"), Map.of(id("ratedPower"), new Attribute(new PublicValue.Float64Value(power), "kW")));
  }

  static Origin register(AssetCatalog catalog, Path root, String mode, String... devices) throws Exception {
    String json = Files.readString(root.resolve("contract-json/src/test/resources/source-catalog/v1/" + mode + "/stream.json"));
    var stream = new DataStreamJsonCodec().readStream(json);
    var batch = new HashMap<Identity, Map<String, Identity>>();
    for (String device : devices) {
      var points = new HashMap<String, Identity>();
      for (var field : stream.fields())
        points.put(field.fieldPath(), id(mode + "." + device + "." + field.pointCode().value()));
      batch.put(id(device), points);
    }
    catalog.registerBatch(GRANT, stream, batch);
    var ref = stream.ref();
    return new Origin(SPACE.value(), ref.streamId().value(), ref.streamRevision().value(),
        ref.parserRevision().value(), ref.sourceInstanceId().value());
  }

  static void freeze(AssetCatalog catalog, Path root, SnapshotRef same, SnapshotRef cross) throws Exception {
    var legacy = new AssetBindingSnapshotJsonCodec().read(Files.readString(root.resolve(
        "build-verification/src/test/resources/point-contracts/v1/snapshot-1.json")), V1, SCOPE);
    for (var binding : legacy.bindings().values())
      catalog.register(GRANT, legacy.stream(), binding.deviceId(),
          Map.of("properties.de", binding.acquisitionPointId(), "properties.nde", id(binding.deviceId().value() + ".nde")));
    equal(V1, catalog.freeze(GRANT, GROUP, rev(1), legacy.stream(), legacy.template(), legacy.members(), legacy.bindings()));

    var local = register(catalog, root, "local", "D001");
    var hybrid = register(catalog, root, "hybrid", "D001", "D002");
    var management = catalog.management();
    management.template(WRITE, "pump", "0", "泵", List.of(
        new Spec("pump.inlet", "入口", "inlet", "FLOAT64", "MPa"),
        new Spec("pump.outlet", "出口", "outlet", "FLOAT64", "MPa")));
    for (String asset : List.of("P001", "P002"))
      management.asset(WRITE, asset, "0", asset, "pump", "1", List.of(
          new Inherited("pump.inlet", asset + ".inlet"), new Inherited("pump.outlet", asset + ".outlet")));
    management.bind(WRITE, "P001", "1", "P001.inlet", local, "local.D001.inlet", "D001", "properties.inlet");
    management.bind(WRITE, "P002", "1", "P002.inlet", hybrid, "hybrid.D001.inlet", "D001", "properties.p_in");
    management.bind(WRITE, "P002", "2", "P002.outlet", hybrid, "hybrid.D001.outlet", "D001", "properties.p_out");
    management.members(WRITE, "G1", "0", List.of("P001", "P002"));

    var selection = new RoleSelection(Map.of(id("inlet"), id("pump.inlet"), id("outlet"), id("pump.outlet")),
        Map.of(id("ratedPower"), new AttributeSpec(ValueType.Primitive.FLOAT64, "kW")),
        Map.of(id("P001"), pump(100), id("P002"), pump(200)));
    reject("BINDING_MISSING", () -> management.freezeRoles(WRITE, GROUP, rev(1), rev(3), selection));
    reject("SNAPSHOT_UNAVAILABLE", () -> catalog.readAny(SCOPE, same));
    management.bind(WRITE, "P001", "2", "P001.outlet", local, "local.D001.outlet", "D001", "properties.outlet");
    reject("ASSET_REVISION_CONFLICT", () -> management.freezeRoles(WRITE, GROUP, rev(1), rev(3), selection));
    reject("SNAPSHOT_REVISION_CONFLICT", () -> management.freezeRoles(WRITE, GROUP, rev(2), rev(1), selection));
    equal(same, management.freezeRoles(WRITE, GROUP, rev(2), rev(3), selection));
    equal(same, management.freezeRoles(WRITE, GROUP, rev(2), rev(3), selection));
    catalog.retain(SCOPE, same, HOLDER);

    management.bind(WRITE, "P001", "3", "P001.outlet", hybrid, "hybrid.D002.outlet", "D002", "properties.p_out");
    reject("SNAPSHOT_REVISION_CONFLICT", () -> management.freezeRoles(WRITE, GROUP, rev(3), rev(3), selection));
    equal(cross, management.freezeRoles(WRITE, GROUP, rev(3), rev(4), selection));
  }

  public static void main(String[] args) throws Exception {
    var properties = new Properties();
    try (var input = Files.newInputStream(Path.of(args[0]))) {
      properties.load(input);
    }
    var source = new MysqlDataSource();
    source.setURL(properties.getProperty("jdbc.url"));
    source.setUser(properties.getProperty("jdbc.username"));
    source.setPassword(properties.getProperty("jdbc.password"));
    var catalog = new AssetCatalog(source);
    var root = Path.of(args[1]);
    var same = new SnapshotRef(SPACE, GROUP, rev(3), new PackageDigest(args[3]));
    var cross = new SnapshotRef(SPACE, GROUP, rev(4), new PackageDigest(args[4]));
    if ("freeze".equals(args[2])) {
      freeze(catalog, root, same, cross);
      return;
    }

    equal(V1, catalog.read(SCOPE, V1).ref());
    for (var ref : List.of(same, cross)) {
      var file = root.resolve("contract-json/src/test/resources/asset-snapshot/v2/snapshot-" + ref.revision().value() + ".json");
      equal(new AssetBindingSnapshotJsonCodec().readAny(Files.readString(file), ref, SCOPE), catalog.readAny(SCOPE, ref));
    }
    equal(same, catalog.heldAny(SCOPE, same, HOLDER).ref());
    reject("SCOPE_DENIED", () -> catalog.heldAny(new ReadScope(id("plant-b"), Set.of(GROUP)), same, HOLDER));
    catalog.release(same, HOLDER);
    reject("SNAPSHOT_NOT_HELD", () -> catalog.retain(SCOPE, same, HOLDER));
  }
}
