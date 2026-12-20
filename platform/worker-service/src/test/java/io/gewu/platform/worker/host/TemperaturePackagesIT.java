package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 消费包服务实测导出的 RUN 原材料。复核当前 Worker 的 SDK 字节后，逐包隔离加载并实际执行。 */
class TemperaturePackagesIT {
  private final Path materials = Path.of("../package-service/target/temperature-versions");
  private final JsonMapper json = JsonMapper.builder().build();
  private final Map<String, Operator> operators = new LinkedHashMap<>();
  private final Map<String, OperatorExecutionContext> contexts = new HashMap<>();
  private final Map<String, String> state = new HashMap<>();
  private final List<ReceiptOutput.Intent> results = new ArrayList<>();
  private AssetBindingSnapshot snapshot;

  @Test void verifyInstalledPackages(@TempDir Path temp) throws Exception {
    var refs = json.readTree(Files.readString(materials.resolve("references.json")));
    assertEquals(4, refs.size());
    var sdk = LocalSdkBinding.fingerprint(temp);
    var group = new Identity("G1");
    var space = new Identity(refs.get(0).at("/run/spaceId").asString());
    var source = ResolvedNodeJson.read(Files.readString(materials.resolve("input.json")));
    snapshot = new AssetBindingSnapshotJsonCodec().read(Files.readString(materials.resolve("snapshot.json")),
        new SnapshotRef(space, group, new Revision("1"), source.fixedDependencies().get(group)),
        new ReadScope(space, Set.of(group)));

    try (var owner = new PassiveOperatorLoader.OwnedPreparation(Files.createDirectory(temp.resolve("operators")))) {
      try {
        for (var ref : refs) {
          String role = ref.get("role").asString();
          assertTrue(Set.of("input","associate","mean","output").contains(role));
          assertEquals(sdk.value(), ref.get("sdkDigest").asString());
          var node = ResolvedNodeJson.read(Files.readString(materials.resolve(role + ".json")));
          var archive = materials.resolve(role + ".zip");
          var digest = PackageDigest.ofBytes(Files.readAllBytes(archive));
          assertEquals(node.packageDigest(), digest);
          assertEquals(ref.at("/validationReport/packageDigest").asString(), digest.value());
          assertEquals(ref.at("/validationReport/reportId"), ref.at("/run/validationAttemptId"));
          for (var field : List.of("spaceId","digest","operatorType","validationAttemptId","catalogGeneration"))
            assertEquals(ref.at("/plan/" + field), ref.at("/run/" + field));
          assertEquals(digest.value(), ref.at("/run/digest").asString());
          assertEquals(node.operatorType(), ref.at("/run/operatorType").asString());
          assertEquals(space.value(), ref.at("/run/spaceId").asString());

          try (var zip = new ZipFile(archive.toFile())) {
            var manifest = PassiveOperatorLoader.manifest(zip);
            assertEquals(node.operatorType(), manifest.operatorType());
            assertEquals("1.0.0", manifest.packageVersion());
            assertEquals(ref.get("packageId").asString(), manifest.packageId());
            assertEquals(ManifestCapabilityRegistry.deploymentRequirements(manifest), node.requiredCapabilities());
            var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
            var run = new Identity(ref.at("/run/runId").asString());
            var context = new OperatorExecutionContext(run, node, resources(role));
            contexts.put(role, context);
            try (var invocation = new PluginInvocationScope(factory.getClass().getClassLoader())) {
              if (!node.fixedDependencies().isEmpty())
                assertThrows(IllegalArgumentException.class, () -> factory.create(node, new OperatorExecutionContext(run, node)));
              var operator = factory.create(node, context);
              operators.put(role, operator);
              operator.open();
            }
          }
        }

        var readings = Files.readAllLines(Path.of("../build-verification/src/test/resources/group-temperature/v1/readings.jsonl"));
        for (int position : List.of(100,101,102,103,103,100,104,105,106,107)) {
          int before = results.size();
          for (var reading : new DataStreamJsonCodec().parse(snapshot.stream(), 0, position, readings.get(position - 100)))
            onPoint(reading);
          if (position == 106) assertEquals(before, results.size(), "15000 ms 必须等待补齐");
        }
        assertEquals(List.of(25.0,30.0,35.0,35.0,36.0,37.0), results.stream().map(intent -> {
          assertEquals(new Identity("A"), intent.target());
          assertEquals(new Revision("7"), intent.bindingRevision());
          assertEquals(new Identity("V3"), intent.ruleVersion());
          return ((Float64Value) intent.result().payload().field("mean").value()).value();
        }).toList());
        assertEquals(List.of("p101","p102","p103","p104","p105","p107"),
            results.stream().map(i -> i.result().trace().get("trigger").value()).toList());
      } finally {
        var opened = new ArrayList<>(operators.values());
        Collections.reverse(opened);
        for (var operator : opened) {
          try (var invocation = new PluginInvocationScope(operator.getClass().getClassLoader())) { operator.close(); }
        }
      }
    }
  }

  private Map<Identity,ResourceSnapshot> resources(String role) {
    if (role.equals("input") || role.equals("associate"))
      return Map.of(snapshot.ref().groupId(), PointResources.relation(snapshot, Set.of("group.read","stream.read")));
    if (!role.equals("output")) return Map.of();
    var target = new Identity("A");
    return Map.of(target, new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        PackageDigest.ofBytes("A/7".getBytes(UTF_8)), new ObjectValue(Map.of("bindingRevision", new TextValue("7"))),
        Set.of("result.publish")));
  }

  private void onPoint(DataStreamContract.Reading reading) {
    var source = (PointInput) operators.get("input");
    var trigger = new Identity("p" + reading.source().position());
    try (var invocation = new PluginInvocationScope(source.getClass().getClassLoader())) {
      source.onReading(reading, snapshot, (port, value) -> deliver(trigger, port, value));
    }
  }

  private void deliver(Identity trigger, String port, OutputRecord value) {
    var role = Map.of("reading","associate","members","mean","average","output").get(port);
    var destination = Map.of("reading","sample","members","collection","average","result").get(port);
    var event = new EventRecord(new Identity(port + "-" + trigger.value()), value, Map.of("trigger", trigger));
    var input = new InputEvent(destination, event);
    var operator = operators.get(role);
    var context = contexts.get(role);
    context.enterKeyed(value.payload().field("groupId").value(), value.eventTime(), role.equals("associate") ? state : Map.of());
    try (var invocation = new PluginInvocationScope(operator.getClass().getClassLoader())) {
      if (operator instanceof ReceiptOutput sink) sink.onResult(input, results::add);
      else operator.onEvent(input, (next, record) -> deliver(trigger, next, record));
    } finally {
      context.exit();
    }
  }
}
