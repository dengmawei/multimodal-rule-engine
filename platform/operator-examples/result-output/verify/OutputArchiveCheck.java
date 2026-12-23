import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PlanningProcess;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 离线联验只信任本轮自建样包。调用包服务的静态校验及独立规划 JVM，不依赖安装库。 */
class OutputArchiveCheck {
  public static void main(String[] args) throws Exception {
    var root = Path.of("operator-examples/result-output");
    var archive = root.resolve("target/result-output.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(archive));
    var space = new Identity("demo-output");
    var profile = ValidationProfile.defaults();
    var validation = new ValidationContext(new Identity("output-check"),
        Files.createDirectories(root.resolve("target/check")), () -> false);
    var source = new PackageMaterial("result-output", () -> Files.newInputStream(archive), digest);
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream((space.value() + " " + digest.value()).getBytes(UTF_8)));
    var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000);
    var limit = Duration.ofSeconds(30);
    try (var material = new MaterialPreparer(profile).prepare(source, validation)) {
      System.out.println("Static checks passed " + digest.value() + " SDK " + planner.sdkDigest().value());
      var json = JsonMapper.builder().build();
      for (var target : json.readTree(Files.readString(root.resolve("examples/targets.json")))) {
        String node = target.get("node").stringValue();
        var expected = ResolvedNodeJson.readStageExchange(Files.readString(
            Path.of("worker-service/target/output-plans", node + ".json")));
        var context = new ResolveContext(new Identity(node), new Revision("1"), expected.resources(),
            Set.of("PORT_DISCOVERY_V1"));
        try (var session = planner.prepare(space, material, context, target.get("config").toString(),
            Defaults.PRESERVE_MISSING, validation)) {
          var discovery = session.discover(limit);
          if (!"OK".equals(discovery.code())) throw new AssertionError(discovery);
          var result = session.resolve(input(), limit);
          if (!"OK".equals(result.code()) || !expected.resolved().equals(result.resolved()))
            throw new AssertionError(result);
          System.out.println("Resolved " + node + " " + result.resolved().configFingerprint().value());
        }
      }
    } catch (MaterialPreparer.Rejected rejected) {
      throw new AssertionError(rejected.result().diagnostics());
    }
  }

  private static InputContracts input() {
    var pressure = new ValueType.NullableType(new ValueType.DecimalType(8, 2));
    var fields = Map.of("delta", new EventContract.Field(pressure, true, "MPa", null),
        "remark", new EventContract.Field(ValueType.Primitive.STRING, true, null, null));
    var row = new EventContract(new Identity("sample"), Set.of("ROW"), fields,
        new EventContract.KeySemantics("pump", List.of("entityKey"), new Identity("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false),
        Set.of("ORIGINAL_VALID"));
    var edge = new InputContracts.Binding(new Identity("edge"), new Identity("calculate"), "difference", row);
    return new InputContracts(Map.of("result", List.of(edge)));
  }
}
