package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import testplugin.PressureSample;
import static org.junit.jupiter.api.Assertions.*;

class SamplingPackageTest {
  @TempDir Path root;
  private final Identity space = new Identity("sample-space");
  private final Identity node = new Identity("pump-1");
  private final ValidationProfile profile = ValidationProfile.defaults();
  private final Duration limit = Duration.ofSeconds(15);
  private final Set<String> capabilities = Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1",
      "KEYED_STATE_V1", "MANAGED_VALUE_STATE_V1", "BOUNDED_MAP_STATE_V1");
  private static final String MANIFEST = """
      {"packageFormatVersion":"1.1-candidate","packageId":"pressure-sample","packageVersion":"1.0.0",
       "operatorType":"sample.pressure","definition":"definition.json","configSchema":"schemas/config.schema.json",
       "compatibility":{"backendSdkMajor":1,"frontendBridgeMajor":1,"javaRelease":17,"contractProfile":"wp01-candidate-1"},
       "requiredCapabilities":["SAMPLING_GROUP_V1","KEYED_STATE_V1","MANAGED_VALUE_STATE_V1","BOUNDED_MAP_STATE_V1"],
       "providedCapabilities":["PORT_DISCOVERY_V1","SAMPLING_GROUP_V1"],
       "backend":{"mode":"java-plugin","entryJar":"backend/operator.jar","plannerClass":"testplugin.PressureSample",
         "factoryClass":"testplugin.PressureSample"},
       "frontend":{"mode":"iframe","entry":"frontend/index.html","requestedCapabilities":[]}}
      """;

  private static byte[] archive(String manifest) throws Exception {
    var files = PackageFixtures.valid();
    files.put("manifest.json", PackageFixtures.text(manifest));
    files.put("definition.json", PackageFixtures.text("{\"operatorType\":\"sample.pressure\"}"));
    return T05PackageFixture.planningJar(files, List.of(PressureSample.class, PressureSample.Pair.class));
  }

  private ValidationContext context() {
    return new ValidationContext(new Identity("sampling-test"), root, () -> false);
  }

  private PreparedMaterial prepare(byte[] bytes) throws IOException {
    return new MaterialPreparer(profile).prepare(new PackageMaterial("sampling",
        () -> new ByteArrayInputStream(bytes), PackageDigest.ofBytes(bytes)), context());
  }

  private TrustedPluginPolicy trust(PreparedMaterial material) throws IOException {
    return TrustedPluginPolicy.read(new ByteArrayInputStream(
        PackageFixtures.text(space.value() + " " + material.digest().value())));
  }

  private VerificationResult verify(byte[] bytes) throws Exception {
    try (var material = prepare(bytes)) {
      var validator = new ControlledEntryValidator(profile, trust(material), new ProcessSupervisor());
      try (var session = validator.start(space, new Identity("check"), material,
          Files.createTempDirectory(root, "entry"), limit, context())) {
        var observed = new ControlledEntryValidationTest().await(session);
        var result = observed.result();
        assertNotNull(result, observed::toString);
        assertTrue(result.loaderClosed());
        assertEquals(material.digest(), result.packageDigest());
        assertEquals(result.status() == VerificationResult.Status.PASS, observed.successful());
        return result;
      }
    }
  }

  private PlanningWire.Response plan(byte[] bytes, Set<String> available) throws Exception {
    try (var material = prepare(bytes)) {
      var planner = new PackageNodePlanner(profile, trust(material), PlanningProcess.currentExplodedOrPlainJars(), 10_000);
      var context = new ResolveContext(node, new Revision("1"), Map.of(), available);
      try (var session = planner.prepare(space, material, context, "{}", Defaults.PRESERVE_MISSING, context())) {
        var discovery = session.discover(limit);
        if (!"OK".equals(discovery.code())) return discovery;
        var reading = discovery.ports().require("reading");
        var input = new InputContracts.Binding(new Identity("edge"), new Identity("source"), "out",
            PressureSample.contract(reading));
        return session.resolve(new InputContracts(Map.of("reading", List.of(input))), limit);
      }
    }
  }

  @Test void exactArchiveAndResolvedContractAreReusableByTheWorker() throws Exception {
    byte[] bytes = archive(MANIFEST);
    var verified = verify(bytes);
    assertEquals("ENTRY_OK", verified.code());
    assertEquals(2, verified.constructedEntries());
    var response = plan(bytes, capabilities);
    assertEquals("OK", response.code());
    var resolved = response.resolved();
    assertEquals(verified.packageDigest(), resolved.packageDigest());
    assertEquals(capabilities, resolved.requiredCapabilities());
    var shape = resolved.portShape();
    assertEquals(SamplingPort.Structure.INPUT, SamplingPort.from(node, shape.require("reading")).structure());
    var row = SamplingPort.from(node, shape.require("difference"));
    assertEquals(SamplingPort.Structure.ROW, row.structure());
    assertEquals("MPa", row.require(new SamplingPort.FieldRef(node, row.portId(), new Identity("delta"))).unit());
    assertThrows(IllegalArgumentException.class, () -> row.require(
        new SamplingPort.FieldRef(new Identity("pump-2"), row.portId(), new Identity("delta"))));
    assertEquals(SamplingPort.Structure.COLLECTION, SamplingPort.from(node, shape.require("paired")).structure());
    var target = Files.createDirectories(Path.of("target/sampling-package"));
    Files.write(target.resolve("pressure.zip"), bytes);
    Files.writeString(target.resolve("node.json"), ResolvedNodeJson.write(resolved));
    Files.writeString(target.resolve("sdk.txt"), verified.sdkDigest().value());
  }

  @Test void rejectRelabelledArchiveAndOldFactoryBeforeConstruction() throws Exception {
    var changed = archive(MANIFEST.replace("1.0.0", "1.0.1"));
    var result = verify(changed);
    assertEquals("SAMPLING_PACKAGE_MISMATCH", result.code());
    assertEquals(0, result.constructedEntries());
    assertEquals("SAMPLING_PACKAGE_MISMATCH", plan(changed, capabilities).code());

    var old = new ControlledEntryValidationTest().fixture(MANIFEST.replace("testplugin.PressureSample", "example.Factory")
        .replace("\"plannerClass\":\"example.Factory\"", "\"plannerClass\":\"example.Planner\"")
        .replace("sample.pressure", "example.test.counter"));
    assertEquals("SAMPLING_CALLBACK_REQUIRED", verify(old).code());
    assertEquals("ENTRY_OK", verify(T05PackageFixture.valid()).code());
  }

  @Test void rejectMissingHostOrManifestCapability() throws Exception {
    var available = new HashSet<>(capabilities);
    available.remove("BOUNDED_MAP_STATE_V1");
    assertEquals("PLANNING_CAPABILITY_MISSING", plan(archive(MANIFEST), available).code());
    assertEquals("SAMPLING_DECLARATION_MISMATCH",
        plan(archive(MANIFEST.replace(",\"BOUNDED_MAP_STATE_V1\"", "")), capabilities).code());
    var missing = archive(MANIFEST.replace("\"PORT_DISCOVERY_V1\",\"SAMPLING_GROUP_V1\"", "\"PORT_DISCOVERY_V1\""));
    var failure = assertThrows(MaterialPreparer.Rejected.class, () -> prepare(missing));
    assertEquals("SAMPLING_CAPABILITY_MISMATCH", failure.result().diagnostics().get(0).code());
  }

  @Test void rejectAmbiguousFieldsInvalidCollectionsAndOversizedStateBeforeExecution() {
    var sample = new PressureSample();
    var config = new ConfigView(new PublicValue.ObjectValue(Map.of()));
    var shape = sample.describePorts(config);
    var input = shape.require("reading");
    var field = input.requirement().fields().get(0);
    for (var fields : List.of(List.of(field, field), List.of(field))) {
      var malformed = new PortContract.EventRequirement(Set.of("COLLECTION"),
          Set.of(EventContract.ChangeMode.APPEND), EventContract.TimeDomain.EVENT_TIME,
          fields, Set.of("ORIGINAL_VALID"), false);
      var port = new PortContract("reading", input.direction(), input.role(), input.connections(),
          malformed, input.outputRule(), null);
      assertEquals("SAMPLING_PORT_INVALID", SamplingChecks.portMismatch(node, new PortShape(List.of(port))));
    }

    var manifest = new ManifestJsonCodec().read(MANIFEST);
    var digest = PackageDigest.ofBytes(new byte[0]);
    var ctx = new ResolveContext(node, new Revision("1"), Map.of(), capabilities,
        new ResolveContext.Binding(digest, manifest.operatorType(), digest));
    var valid = sample.resolve(ctx, config, new InputContracts(Map.of()));
    var map = valid.stateDescriptors().get(1);
    for (var limit : List.of(new StateDescriptor.ResourceLimit(1, 257),
        new StateDescriptor.ResourceLimit(16_384, 2), new StateDescriptor.ResourceLimit(Long.MAX_VALUE, 2))) {
      var bad = new StateDescriptor(node, map.stateName(), map.kind(), map.keySemantics(), map.valueSchema(),
          map.mapKeySchema(), null, map.codecId(), map.stateFormatVersion(), map.cleanupPolicy(), limit);
      var candidate = new ResolvedNode(node, valid.operatorType(), digest, config, digest, shape,
          valid.outputContracts(), List.of(valid.stateDescriptors().get(0), bad), valid.requirements(),
          Map.of(), capabilities, List.of());
      assertEquals("SAMPLING_STATE_LIMIT", SamplingChecks.nodeMismatch(manifest, candidate, capabilities));
    }
  }
}
