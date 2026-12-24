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
    var space = new Identity("plant");
    var access = new AssetManagement.Access(space, true, Long.MAX_VALUE);
    var root = Path.of(args[1]);
    var stream = new DataStreamJsonCodec().readStream(Files.readString(root.resolve(
        "contract-json/src/test/resources/source-catalog/v1/local/stream.json"))
        .replace("plant-a", "plant").replace("kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ", "sensors")
        .replace("pump-pressure", "pumps"));
    var grant = new AssetCatalog.Grant(new ReadScope(space, Set.of(new Identity("G1"))), true, true);
    catalog.register(grant, stream, new Identity("device"), Map.of(
        "properties.inlet", new Identity("inlet"), "properties.outlet", new Identity("outlet")));
    assets.template(access, "pump", "0", "泵", List.of(new Spec("inlet", "入口", "inlet", "FLOAT64", "MPa"),
        new Spec("outlet", "出口", "outlet", "FLOAT64", "MPa")));
    assets.asset(access, "P101", "0", "泵", "pump", "1",
        List.of(new Inherited("inlet", "P101.inlet"), new Inherited("outlet", "P101.outlet")));
    var origin = new Origin("plant", "pumps", "1", "1", "sensors");
    assets.bind(access, "P101", "1", "P101.inlet", origin, "inlet", "device", "properties.inlet");
    assets.bind(access, "P101", "2", "P101.outlet", origin, "outlet", "device", "properties.outlet");

    var samples = root.resolve("control-service/src/test/resources/point-dependencies");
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
    System.out.println(ControlJson.write(detail));
    System.out.println(ControlJson.write(hidden));
  }
}
