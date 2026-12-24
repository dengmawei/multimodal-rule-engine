import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.control.application.PointDependencyGuard;
import io.gewu.platform.control.application.PointDependencyGuard.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.ExecutionPlanCodec;
import java.nio.file.*;
import java.util.*;

/** 只读合成计划，真实调用控制侧发布入口及独立资产库。凭据仅从隔离演练的临时文件读取。 */
class DependencyProbe {
  static void check(boolean ok) {
    if (!ok) throw new AssertionError("unexpected dependency decision");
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
    var assets = catalog.management();
    var space = new Identity(args.length > 2 ? args[2] : "plant");
    var access = new AssetManagement.Access(space, true, Long.MAX_VALUE);
    var root = Path.of(args[1]);
    var samples = args.length > 2 ? Path.of(args[3])
        : root.resolve("control-service/src/test/resources/point-dependencies");
    if (args.length > 4) {
      project(assets.production(), access, samples);
      return;
    }
    var stream = new DataStreamJsonCodec().readStream(Files.readString(root.resolve(
        "contract-json/src/test/resources/source-catalog/v1/local/stream.json"))
        .replace("plant-a", space.value()).replace("kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ", "sensors")
        .replace("pump-pressure", "pumps"));
    var grant = new AssetCatalog.Grant(new ReadScope(space, Set.of(new Identity("G1"))), true, true);
    var inlet = new Identity("raw.inlet");
    var outlet = new Identity("raw.outlet");
    catalog.register(grant, stream, new Identity("device"), Map.of(
        "properties.inlet", inlet, "properties.outlet", outlet));
    assets.template(access, "pump", "0", "泵", List.of(new Spec("inlet", "入口", "inlet", "FLOAT64", "MPa"),
        new Spec("outlet", "出口", "outlet", "FLOAT64", "MPa")));
    assets.asset(access, "P101", "0", "泵", "pump", "1",
        List.of(new Inherited("inlet", "P101.inlet"), new Inherited("outlet", "P101.outlet")));
    var origin = new Origin(space.value(), "pumps", "1", "1", "sensors");
    assets.bind(access, "P101", "1", "P101.inlet", origin, inlet.value(), "device", "properties.inlet");
    assets.bind(access, "P101", "2", "P101.outlet", origin, outlet.value(), "device", "properties.outlet");

    var payload = Files.readAllBytes(samples.resolve("scoped-pressure.json"));
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(payload),
        Files.readString(samples.resolve("scoped-pressure.json")));
    var target = new Selection(Files.readString(samples.resolve("scoped-target.json")), Set.of(), Set.of("P101"));
    var publication = new Proposal("pressure", "7", assets.directory(access).directoryRevision(),
        frozen, Map.of("point", target), null);

    var guard = new PointDependencyGuard(assets);
    var check = guard.preview(access, publication);
    check(check.issues().isEmpty() && check.edges().size() == 10);
    var owner = guard.prepare(access, "publish", publication);
    var registry = assets.production();
    check(registry.reserve(access, owner).equals("RESERVED"));
    check(registry.decide(access, owner, PointProduction.Decision.UNKNOWN).equals("RESERVED"));
    check(registry.decide(access, owner, PointProduction.Decision.COMMITTED).equals("BOUND"));
    check(registry.query(access, owner).equals("BOUND"));
    check(registry.reserve(access, owner).equals("BOUND"));

    var key = new PointProduction.Key("P101", "P101.dp");
    var reader = new AssetManagement.Access(space, false, Long.MAX_VALUE);
    var detail = assets.production().detail(access, key);
    var hidden = assets.production().detail(reader, key);
    check(detail.source().equals("BOUND") && detail.upstream().size() == 10);
    check(hidden.restricted() && hidden.upstream().isEmpty() && hidden.downstream().isEmpty());
    if (args.length > 2) {
      Files.writeString(samples.resolve("owner.json"), ControlJson.write(owner));
      return;
    }
    System.out.println(ControlJson.write(detail));
    System.out.println(ControlJson.write(hidden));
  }

  /** 只消费取证进程从已提交日志回读的两条结果，原发布命令必须仍持有相应绑定。 */
  static void project(PointProduction registry, AssetManagement.Access access, Path folder) throws Exception {
    var owner = ControlJson.read(Files.readAllBytes(folder.resolve("owner.json")), PointProduction.Publication.class);
    var key = new PointProduction.Key("P101", "P101.dp");
    var events = new ArrayList<PointActivity.Event>();
    var now = java.time.Instant.now().toString();
    for (int epoch = 1; epoch <= 2; epoch++) {
      var result = ControlJson.read(Files.readAllBytes(folder.resolve("committed-" + epoch + ".json")),
          tools.jackson.databind.JsonNode.class);
      check("P101".equals(result.path("objectId").asString()) && "point".equals(result.path("nodeId").asString()));
      check("VALUE".equals(result.path("kind").asString()) && "MPa".equals(result.at("/units/value").asString()));
      var sample = java.time.Instant.ofEpochSecond(result.at("/eventTime/epochSeconds").longValue(),
          result.at("/eventTime/nanoAdjustment").intValue());
      var value = java.math.BigDecimal.valueOf(result.at("/fields/value").doubleValue())
          .setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
      check(value.equals(epoch == 1 ? "0.70" : "0.65"));
      events.add(new PointActivity.Event(epoch, result.path("updateId").asString().substring(7),
          sample.toString(), value, null, null));
      registry.observe(access, owner, key, new PointActivity.Window("7", epoch, epoch, now, events, List.of()));
    }

    try {
      registry.observe(access, owner, key, new PointActivity.Window("7", 1, 3, now, events, List.of()));
      throw new AssertionError("late owner accepted");
    } catch (IllegalArgumentException rejected) {
      check("STALE_POINT_WINDOW".equals(rejected.getMessage()));
      System.out.println(rejected.getMessage());
    }

    // 同图两个独立分支，一支依赖压差，另一支直接读出口。换版时保留待决边供浏览器预检。
    var revision = registry.detail(access, key).directoryRevision();
    var other = new PointProduction.Key("P101", "P101.extra");
    var direct = new PointProduction.Key("P101", "P101.direct");
    var inlet = new PointProduction.Key("P101", "P101.inlet");
    var outlet = new PointProduction.Key("P101", "P101.outlet");
    var base = new PointProduction.Publication(access.space().value(), "siblings",
        new PointProduction.Plan("branches", "1", revision, List.of(
            branch(other, inlet, "1"), branch(direct, outlet, "1"))));
    check(registry.reserve(access, base).equals("RESERVED"));
    check(registry.decide(access, base, PointProduction.Decision.COMMITTED).equals("BOUND"));
    var next = new PointProduction.Plan("branches", "2", registry.detail(access, key).directoryRevision(),
        List.of(branch(other, key, "2"), branch(direct, outlet, "2")));
    var pending = new PointProduction.Publication(access.space().value(), "pending",
        new PointProduction.Change(next, "siblings", null));
    check(registry.reserve(access, pending).equals("RESERVED"));
    check(registry.decide(access, pending, PointProduction.Decision.UNKNOWN).equals("RESERVED"));
    check(registry.detail(access, key).downstream().size() == 1);
  }

  static PointProduction.Write branch(PointProduction.Key output, PointProduction.Key input, String revision) {
    String code = output.businessPointId().substring(5);
    return new PointProduction.Write(output, code, "FLOAT64", "MPa", revision.equals("1"),
        code, "value", revision, List.of(new PointProduction.Input(input, PointProduction.Kind.STATE, "pressure")));
  }
}
