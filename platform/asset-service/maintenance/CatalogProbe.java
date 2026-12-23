import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.asset.AssetManagement.Creation;
import io.gewu.platform.contracts.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** 仅供隔离演练。旧进程建立目录并验证回退可读，新进程核对分页、原子批次及竞争写。 */
class CatalogProbe extends MultiRolePersistence {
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
    var management = catalog.management();
    switch (args[1]) {
      case "seed" -> {
        management.extend(WRITE, "P001", "4", new Extension("spare", "备用", "spare", "INT32", "个"));
        management.members(WRITE, "G2", "0", List.of("P001"));
        management.freeze(WRITE, "G2", "1", "pump.inlet", "9");
        catalog.release(V1, new AssetCatalog.Holder(SPACE, id("retired")));
        management.template(new AssetManagement.Access(id("plant-z"), true, Long.MAX_VALUE),
            "pump", "0", "不同空间", List.of(new Spec("pump.inlet", "入口", "inlet", "FLOAT64", "MPa")));
      }
      case "blocked" -> reject("DIRECTORY_MIGRATION_REQUIRED", () -> management.directory(WRITE));
      case "edit" -> edit(management);
      case "large" -> large(management);
      case "rollback" -> {
        var view = management.directory(WRITE);
        equal(103, view.assets().size());
        equal("5", view.groups().stream().filter(g -> g.groupId().equals("G1")).findFirst().orElseThrow().revision());
        equal("3", view.groups().stream().filter(g -> g.groupId().equals("G2")).findFirst().orElseThrow().revision());
        equal("6", view.assets().stream().filter(a -> a.assetId().equals("P001")).findFirst().orElseThrow().revision());
        management.members(WRITE, "G1", "5", List.of("P002"));
      }
      default -> throw new AssertionError(args[1]);
    }
    if (!args[1].equals("blocked")) {
      var group = management.directory(WRITE).groups().stream().filter(g -> g.groupId().equals("G2"))
          .findFirst().orElseThrow();
      equal("9", management.read(WRITE, group.snapshots().get(0).contract()).ref().revision().value());
    }
  }

  /** 只追加合成空间，覆盖跨越旧正文上限后的写入和分页。 */
  private static void large(AssetManagement m) {
    var access = new AssetManagement.Access(id("plant-zz"), true, Long.MAX_VALUE);
    var specs = new ArrayList<Spec>();
    for (int i = 0; i < 32; i++)
      specs.add(new Spec("spec" + i, "测".repeat(120), "point" + i, "FLOAT64", "MPa"));
    m.template(access, "wide", "0", "压力", specs);

    var batch = new ArrayList<Creation>();
    for (int i = 0; i < 100; i++) {
      String asset = "asset" + i;
      batch.add(new Creation(asset, "0", asset, "wide", "1", specs.stream()
          .map(p -> new Inherited(p.templatePointId(), asset + "." + p.pointCode())).toList()));
    }
    equal(100, m.assets(access, batch).size());
    m.extend(access, "asset1", "1", new Extension("extra", "扩展点", "extra", "FLOAT64", "MPa"));
    m.members(access, "line", "0", List.of("asset1", "asset0"));
    m.members(access, "line", "1", List.of("asset0", "asset1"));
    equal(List.of("asset0", "asset1"), m.page(access, Kind.GROUP, null, 1).items()
        .groups().iterator().next().members());
    m.members(access, "line", "2", List.of("asset1"));
    m.extend(access, "asset0", "1", new Extension("extra0", "温度", "temp", "FLOAT64", "℃"));
    equal("3", m.page(access, Kind.GROUP, null, 1).items().groups().iterator().next().revision());
    equal(3202, m.page(access, Kind.ASSET, null, 100).items().assets().stream()
        .mapToInt(a -> a.points().size()).sum());
  }

  private static Creation creation(String id, String inlet) {
    return new Creation(id, "0", id, "pump", "1",
        List.of(new Inherited("pump.inlet", inlet), new Inherited("pump.outlet", id + ".out")));
  }

  private static void edit(AssetManagement m) throws Exception {
    equal(2, m.directory(WRITE).assets().size());
    reject("PAGE_LIMIT", () -> m.page(WRITE, Kind.ASSET, null, 101));
    reject("DUPLICATE_POINT", () -> m.assets(WRITE, List.of(
        creation("new", "new.in"), creation("bad", "P002.inlet"))));
    equal(2, m.directory(WRITE).assets().size());
    var batch = new ArrayList<Creation>();
    for (int i = 0; i < 100; i++) batch.add(creation("unit" + i, "unit" + i + ".in"));
    equal(100, m.assets(WRITE, batch).size());
    m.assets(WRITE, List.of(creation("unit100", "unit100.in")));
    var first = m.page(WRITE, Kind.ASSET, null, 100);
    var last = m.page(WRITE, Kind.ASSET, id(first.nextAfter()), 100);
    equal(100, first.items().assets().size());
    equal(3, last.items().assets().size());
    equal(true, last.nextAfter() == null);
    var ids = new TreeSet<String>();
    for (var page : List.of(first, last))
      page.items().assets().forEach(a -> equal(true, ids.add(a.assetId())));
    equal(103, ids.size());
    equal(1, m.page(WRITE, Kind.TEMPLATE, null, 1).items().templates().size());
    equal("G1", m.page(WRITE, Kind.GROUP, null, 1).nextAfter());

    var gate = new CyclicBarrier(2);
    var pool = Executors.newFixedThreadPool(2);
    try {
      Callable<String> attempt = () -> {
        gate.await(10, TimeUnit.SECONDS);
        try {
          return m.bind(WRITE, "P001", "5", "P001.inlet",
              m.directory(WRITE).assets().stream().filter(a -> a.assetId().equals("P001"))
                  .findFirst().orElseThrow().points().get(0).binding().stream(),
              "local.D001.inlet", "D001", "properties.inlet").revision();
        } catch (IllegalArgumentException conflict) {
          return conflict.getMessage();
        }
      };
      var a = pool.submit(attempt);
      var b = pool.submit(attempt);
      equal(Set.of("6", "ASSET_REVISION_CONFLICT"), Set.of(a.get(), b.get()));
    } finally {
      pool.shutdownNow();
    }
    var g2 = m.directory(WRITE).groups().stream().filter(g -> g.groupId().equals("G2")).findFirst().orElseThrow();
    equal(List.of("P001"), m.compareCurrent(WRITE, g2.snapshots().get(0).contract()).difference().bindingChanges());
    reject("SNAPSHOT_REVISION_CONFLICT", () -> m.freeze(WRITE, "G2", "3", "pump.inlet", "9"));
  }
}
