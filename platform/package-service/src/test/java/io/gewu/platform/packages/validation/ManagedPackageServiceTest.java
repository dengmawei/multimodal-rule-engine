package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.admission.security.TestIdentityRealm.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.planning.*;
import io.gewu.platform.packages.planning.api.PackagePlanningController;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PlanningProcess;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅替换目录、对象存储。原包校验、读取租约、服务授权和两个隔离规划阶段走生产路径。 */
class ManagedPackageServiceTest {
  @TempDir Path root;
  final Scope scope = new Scope("test", "plant");
  final Identity space = new Identity(scope.spaceId());
  final Instant expiry = Instant.now().plusSeconds(120);
  final String user = UUID.randomUUID().toString(), client = UUID.randomUUID().toString();
  final TestIdentityRealm realm = new TestIdentityRealm(List.of(
      new Account("author", false, TestIdentityRealm.hash(user), expiry,
          Map.of(scope, Set.of(Permission.READ, Permission.GRAPH_WRITE))),
      new Account("client", true, TestIdentityRealm.hash(client), expiry, Map.of(scope, Set.of(Permission.DELEGATE)))));
  final String url = "/internal/package-planning/spaces/" + space.value() + "/nodes";
  final PlanningReadStore catalog = mock(PlanningReadStore.class);
  MockMvc mvc;
  PackageDigest digest;
  String requestJson;

  private void install(byte[] bytes, PackageDigest expected) throws Exception {
    digest = expected;
    var profile = ValidationProfile.defaults();
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream(PackageFixtures.text(space.value() + " " + digest.value())));
    var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000);
    var owner = new PlanningReadStore.Owner(digest.value(), 1, Instant.EPOCH.toString());
    var objects = mock(ObjectStore.class);
    when(objects.open("zip", "v1")).thenAnswer(i ->
        new ObjectStore.Stored(new ByteArrayInputStream(bytes), bytes.length, "v1", "tag"));
    var source = new Admission("upload", "id", "test", "plant", space.value(), "author", "upload", "r",
        digest.value(), (long) bytes.length, Admission.READY, "a", "zip", digest.value(), (long) bytes.length,
        "v1", "tag", 1, null);
    when(catalog.acquire(eq(scope), any(), anyString(), any(), eq(owner), eq(planner.sdkDigest()), anyLong()))
        .thenAnswer(call -> new PlanningReadStore.Admitted(new PlanningReadStore.Read(call.getArgument(2),
            "test", "plant", space.value(), "author", "client", digest.value(), 1, "catalog", "upload", "attempt",
            digest.value(), owner.hostFingerprint(), 1, owner.processStart(), false), source));
    var installed = new InstalledNodePlanner(catalog, objects, planner, profile, owner, Clock.systemUTC(), 1);
    var service = new PackagePlanningService(installed, root, Clock.systemUTC(), 20000, 1);
    mvc = MockMvcBuilders.standaloneSetup(new PackagePlanningController(service, realm, Clock.systemUTC())).build();
  }

  private Node node(String type, String config) {
    return new Node(space, new Identity("n"), digest, type, new Revision("1"), config,
        new Context(new Revision("1"), Map.of()));
  }

  private Response call(Node node, PackageDigest discovery, InputContracts inputs) throws Exception {
    var phase = discovery == null ? PlanningWire.Phase.DISCOVER : PlanningWire.Phase.RESOLVE;
    var request = new Request(new Identity("request"), phase, node, discovery, inputs);
    var json = PackagePlanningWire.write(request);
    requestJson = json;
    var response = mvc.perform(post(url).header("Authorization", "Bearer " + user)
        .header("X-Gewu-Service-Authorization", "Bearer " + client)
        .contentType("application/json").content(json.getBytes(StandardCharsets.UTF_8)))
        .andExpect(status().isOk()).andReturn().getResponse();
    return PackagePlanningWire.response(response.getContentAsString(StandardCharsets.UTF_8));
  }

  private static byte[] managed(String factory) throws Exception {
    var files = PackageFixtures.valid();
    files.put("manifest.json", PackageFixtures.text(PackageFixtures.MANIFEST
        .replace("example.Planner", "testplugin.ManagedWindow")
        .replace("example.Factory", factory)
        .replace("\"requiredCapabilities\":[]", "\"requiredCapabilities\":[\"KEYED_STATE_V1\"]")
        .replace("\"providedCapabilities\":[]",
            "\"providedCapabilities\":[\"PORT_DISCOVERY_V1\",\"MANAGED_CALLBACKS_V2.EVENT.DUAL.WINDOW\"]")));
    files.put("definition.json", PackageFixtures.text("""
        {"operatorType":"example.test.counter","inputPorts":[],"outputPorts":[]}
        """));
    files.put("schemas/config.schema.json", PackageFixtures.text("""
        {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
         "properties":{"clock":{"type":"string","default":"DUAL"}}}
        """));
    return T05PackageFixture.planningJar(files, List.of(testplugin.ManagedWindow.class, testplugin.TrustedFactory.class));
  }

  @Test void compilesActualServiceResponseWithSchemaDefaultAndTargetBudget() throws Exception {
    var bytes = managed("testplugin.ManagedWindow");
    install(bytes, PackageDigest.ofBytes(bytes));
    var pin = node("example.test.counter", """
        {"policy":"TIMELY","window":{"startMillis":"0","endMillis":"5000","alignment":"epoch",
        "metric":"sum","unit":"kWh","timeSource":"SAMPLE"}}
        """);
    var discovery = call(pin, null, null);
    var response = call(pin, discovery.discoveryDigest(), new InputContracts(Map.of()));
    assertEquals("OK", response.code());
    var resolved = response.resolved();
    assertEquals(new PublicValue.TextValue("DUAL"), resolved.canonicalConfig().field("clock").value());
    var id = resolved.nodeId();
    var demands = resolved.requirements();
    var spec = new NodeSpec(resolved, pin.catalogGeneration(), response.basis().validationAttempt(), Role.OPERATOR,
        null, PlanningFingerprint.of("node-resource-context-v1", pin.context()));
    var stage = new StageSpec(id, List.of(id), Role.OPERATOR, demands, List.of(), List.of(), List.of());
    var terminal = new TerminalSpec(new PortRef(id, new Identity("out")), TerminalMode.DISCARD_AUDITED);
    var graph = new ExecutionPlan(new Identity("rules"), digest, digest, discovery.discoveryDigest(),
        List.of(spec), List.of(stage), List.of(), List.of(terminal));
    var capabilities = resolved.requiredCapabilities().stream().map(Identity::new).toList();
    var placement = new PartitionPlanner.Stage(id, demands.partition(), demands.orderingProfile(), capabilities,
        List.of(new PartitionPlanner.Budget(1024, 64, capabilities)), null,
        List.of(new PartitionPlanner.Member(new Identity("pump"), 1024, 64, null)));
    var request = new PartitionPlanner.Request(graph.planFingerprint(), null, 1, 1, List.of(placement), List.of());
    var proof = new Proof(discovery.definition(), requestJson, response);
    var target = new Target(resolved.requiredCapabilities(),
        Set.of(new Format(StateDescriptor.Kind.VALUE, new Identity("public-value-json"), new Revision("1"))),
        Set.of(demands.resourceClass()), Map.of(id, RuntimeWindow.ProgressSource.VERIFIED_MARKER), Set.of(id), true);
    var assets = new Assets(new AssetResourceRef.ReadScope(space, Set.of()), Map.of(), Map.of());
    var candidate = OperatorPlanAdmission.compile(graph, Map.of(id, proof), target, assets, request,
        PartitionPlanner.Strategy.STABLE);
    assertEquals(digest, candidate.details().get(0).digest());
    assertTrue(candidate.details().get(0).clock().contains("按已收"));
    assertEquals(1024, candidate.partitions().selected().layouts().get(0).usage().get(0).stateBytes());
  }

  @Test void serviceResolvesOnlyTheDeclaredCombinationAndRechecksDiscovery() throws Exception {
    var bytes = managed("testplugin.ManagedWindow");
    install(bytes, PackageDigest.ofBytes(bytes));
    var node = node("example.test.counter", "{}");
    mvc.perform(post(url).header("Authorization", "Bearer " + user).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(catalog);
    var discovery = call(node, null, null);
    assertEquals("OK", discovery.code());
    var empty = new InputContracts(Map.of());
    var result = call(node, discovery.discoveryDigest(), empty);
    assertEquals("OK", result.code());
    assertEquals(digest, result.resolved().packageDigest());
    assertEquals(Set.of("KEYED_STATE_V1", "MANAGED_CALLBACKS_V2.EVENT.DUAL.WINDOW"),
        result.resolved().requiredCapabilities());

    var changed = node("example.test.counter", "{\"clock\":\"EVENT_TIME\"}");
    var stale = call(changed, discovery.discoveryDigest(), empty);
    assertEquals("PLANNING_DISCOVERY_CHANGED", stale.code());
    assertEquals("/discoveryDigest", stale.diagnostics().get(0).location().jsonPointer());
    var rejected = call(changed, call(changed, null, null).discoveryDigest(), empty);
    assertEquals("MANAGED_COMBINATION_MISSING", rejected.code());
    assertEquals("/requiredCapabilities", rejected.diagnostics().get(0).location().jsonPointer());
    verify(catalog, times(5)).release(eq(scope), anyString(), any());
  }

  @Test void aFactoryWithoutTimerCallbackCannotUseTheClaim() throws Exception {
    var bytes = managed("testplugin.TrustedFactory");
    install(bytes, PackageDigest.ofBytes(bytes));
    var node = node("example.test.counter", "{}");
    var response = call(node, call(node, null, null).discoveryDigest(), new InputContracts(Map.of()));
    assertEquals("MANAGED_CALLBACK_REQUIRED", response.code());
    assertEquals("/backend/factoryClass", response.diagnostics().get(0).location().jsonPointer());
  }

  @Test void unchangedPeriodicZipResolvesOnCurrentSdkAndChangedBytesAreRejected() throws Exception {
    var bytes = Files.readAllBytes(Path.of("../plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip"));
    var expected = new PackageDigest("sha256:369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478");
    assertEquals(expected, PackageDigest.ofBytes(bytes));
    install(bytes, expected);
    var node = node("asset.periodic", """
        {"roles":[{"id":"inlet","unit":"MPa","node":"source","port":"reading","kind":"INPUT",
        "field":"inlet","point":"inlet","ageMs":15000}],"trigger":"periodic","periodMs":5000}
        """);
    var discovery = call(node, null, null);
    assertEquals("OK", discovery.code());
    var input = testplugin.PressureSample.contract(discovery.definition().ports().require("inlet"));
    var event = new EventContract(input.contractId(), input.recordKinds(), input.fields(),
        new EventContract.KeySemantics("asset", List.of("entityKey"), new Identity("text")),
        input.timeSemantics(), input.changeSemantics(), input.qualityCodes());
    var edge = new InputContracts.Binding(new Identity("edge"), new Identity("source"), "reading", event);
    var result = call(node, discovery.discoveryDigest(), new InputContracts(Map.of("inlet", List.of(edge))));
    assertEquals("OK", result.code());
    assertEquals(expected, result.resolved().packageDigest());
    assertTrue(result.resolved().requiredCapabilities().contains("EVENT_TIME_TIMER_V1"));
    assertFalse(ManagedProfile.requested(result.resolved()));

    bytes[0] ^= 1;
    var mismatch = call(node, null, null);
    assertEquals("DIGEST_MISMATCH", mismatch.code());
    assertEquals("/node/packageDigest", mismatch.diagnostics().get(0).location().jsonPointer());
    verify(catalog, times(3)).release(eq(scope), anyString(), any());
  }
}
