package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningWire;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PlanningProcess;
import io.gewu.platform.verifier.RuntimeLayout;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PackageNodePlannerTest {
  @TempDir Path root;
  private final ValidationProfile profile = ValidationProfile.defaults();
  private final Identity space = new Identity("space-test");
  private final Duration limit = Duration.ofSeconds(8);

  @Test void preparesExactZipNormalizesFromBundledSchemaAndRunsBothPhases() throws Exception {
    try (var material = fixture()) {
      var planner = planner(material.digest());
      try (var session = planner.prepare(space,material,resolveContext(),"{}",Defaults.APPLY_DIRECT_LITERALS,context())) {
        var early = assertThrows(IOException.class,() -> session.resolve(new InputContracts(Map.of()),limit));
        assertEquals("PLANNING_DISCOVERY_REQUIRED",early.getMessage());
        var discovered = session.discover(limit);
        assertEquals("OK",discovered.code());
        assertEquals("temperature-out",discovered.ports().ports().get(0).portId());
        var response = session.resolve(new InputContracts(Map.of()),limit);
        assertEquals("OK",response.code());
        assertEquals(material.digest(),response.resolved().packageDigest());
        assertTrue(response.resolved().outputContracts().containsKey("temperature-out"));
        assertEquals("PLANNING_NEW_SESSION_REQUIRED",
            assertThrows(IOException.class,() -> session.resolve(new InputContracts(Map.of()),limit)).getMessage());
      }
    }
    try (var files = Files.list(root)) { assertEquals(0,files.count()); }
  }

  @Test void checksTrustAndSchemaBeforeLoadingPackageCode() throws Exception {
    try (var material = fixture()) {
      var planner = planner(material.digest());
      assertEquals("PLUGIN_NOT_TRUSTED",assertThrows(IOException.class,() -> planner.prepare(
          new Identity("other-space"),material,resolveContext(),"{}",Defaults.APPLY_DIRECT_LITERALS,context())).getMessage());
      var schema = assertThrows(PackageNodePlanner.ConfigurationRejected.class,() -> planner.prepare(
          space,material,resolveContext(),"{\"port\":false}",Defaults.APPLY_DIRECT_LITERALS,context()));
      assertEquals("/port",schema.issues().get(0).instancePointer());
    }
    try (var files = Files.list(root)) { assertEquals(0,files.count()); }
  }

  @Test void packageDeploymentRequirementsRemainMandatoryWhenThePluginOmitsThem() throws Exception {
    var entries=new LinkedHashMap<String,byte[]>();
    try (var zip=new java.util.zip.ZipInputStream(new ByteArrayInputStream(T05PackageFixture.planning("0.1.0")))) {
      for (var entry=zip.getNextEntry(); entry!=null; entry=zip.getNextEntry())
        if (!entry.isDirectory()) entries.put(entry.getName(),zip.readAllBytes());
    }
    String manifest=new String(entries.get("manifest.json"),StandardCharsets.UTF_8);
    String declaration=manifest.replace("\"requiredCapabilities\":[]",
        "\"requiredCapabilities\":[\"WATERMARK_AWARE_V1\",\"BUSINESS_COVERAGE_V1\",\"config.validate\"]");
    assertNotEquals(manifest,declaration);
    entries.put("manifest.json",PackageFixtures.text(declaration));
    try (var material=fixture(PackageFixtures.zip(entries));
         var session=planner(material.digest()).prepare(space,material,resolveContext(),"{}",Defaults.APPLY_DIRECT_LITERALS,context())) {
      assertEquals("OK",session.discover(limit).code());
      var resolved=session.resolve(new InputContracts(Map.of()),limit);
      assertEquals("OK",resolved.code());
      // 页面能力不传播为 Worker 义务。插件返回值不能删去包声明的部署义务。
      assertEquals(Set.of("PORT_DISCOVERY_V1","WATERMARK_AWARE_V1","BUSINESS_COVERAGE_V1"),
          resolved.resolved().requiredCapabilities());
    }
  }

  @Test void derivesFixedPortsAndOutputOnlyFromThePackagedDefinition() throws Exception {
    try (var material = fixture(T05PackageFixture.fixedPlanning("0.1.0"));
         var session = planner(material.digest()).prepare(space,material,resolveContext(),"{}",
             Defaults.PRESERVE_MISSING,context())) {
      var discovered = session.discover(limit);
      assertEquals("OK",discovered.code());
      assertEquals(PortContract.OutputRule.FIXED,discovered.ports().require("temperature-out").outputRule());
      var response = session.resolve(new InputContracts(Map.of()),limit);
      assertEquals("OK",response.code());
      assertEquals(new Identity("fixed-temperature"),response.resolved().outputContracts().get("temperature-out").contractId());
    }
  }

  @Test void rejectsAPlannerOutputThatDriftsFromThePackagedFixedContract() throws Exception {
    try (var material = fixture(T05PackageFixture.fixedPlanning("0.1.0"));
         var session = planner(material.digest()).prepare(space,material,resolveContext(),"{\"drift\":true}",
             Defaults.PRESERVE_MISSING,context())) {
      assertEquals("OK",session.discover(limit).code());
      var response = session.resolve(new InputContracts(Map.of()),limit);
      assertEquals("FIXED_OUTPUT_CONTRACT_MISMATCH",response.code());
      assertNull(response.resolved());
      assertEquals("/fixedOutputContracts/temperature-out",response.diagnostics().get(0).location().jsonPointer());
    }
  }

  @Test void preservesOldInstallabilityButDoesNotInferAbsentPortDeclarations() throws Exception {
    try (var material = fixture(T05PackageFixture.valid("0.1.0"))) {
      var invalid = assertThrows(PackageNodePlanner.DefinitionRejected.class, () -> planner(material.digest())
          .prepare(space,material,resolveContext(),"{}",Defaults.PRESERVE_MISSING,context()));
      assertEquals("PLANNING_FIXED_PORTS_REQUIRED",invalid.getMessage());
      assertEquals("definition.json",invalid.diagnostic().location().packagePath().value());
      assertEquals("/inputPorts",invalid.diagnostic().location().jsonPointer());
    }
  }

  @Test void rejectsContractEntriesForPortsThatDoNotUseTheFixedRule() throws Exception {
    var definition = T05PackageFixture.FIXED_DEFINITION.replace("\"FIXED\"", "\"RESOLVED\"");
    try (var material = fixture(T05PackageFixture.fixedPlanning("0.1.0",definition))) {
      var invalid = assertThrows(PackageNodePlanner.DefinitionRejected.class, () -> planner(material.digest())
          .prepare(space,material,resolveContext(),"{}",Defaults.PRESERVE_MISSING,context()));
      assertEquals("PLANNING_DEFINITION_INVALID",invalid.getMessage());
      assertEquals("/fixedOutputContracts/temperature-out",invalid.diagnostic().location().jsonPointer());
    }
  }

  @Test void legacyHintsCannotOverrideOrPreventDynamicDiscovery() throws Exception {
    var definition = """
        {"operatorType":"example.test.counter","inputPorts":null,"outputPorts":[{"label":"旧目录展示提示"}]}
        """;
    try (var material = fixture(T05PackageFixture.planning("0.1.0",definition));
         var session = planner(material.digest()).prepare(space,material,resolveContext(),"{}",
             Defaults.APPLY_DIRECT_LITERALS,context())) {
      var discovered = session.discover(limit);
      assertEquals("OK",discovered.code());
      assertEquals(List.of("temperature-out"),discovered.ports().ports().stream().map(PortContract::portId).toList());
    }
  }

  @Test void aBundledFixedAlternativeDoesNotOverrideTheRuleForThisDynamicConfiguration() throws Exception {
    String bundled = T05PackageFixture.FIXED_DEFINITION;
    var definition = "{\"operatorType\":\"example.test.counter\","
        + bundled.substring(bundled.indexOf("\"fixedOutputContracts\""));
    try (var material = fixture(T05PackageFixture.planning("0.1.0",definition));
         var session = planner(material.digest()).prepare(space,material,resolveContext(),"{}",
             Defaults.APPLY_DIRECT_LITERALS,context())) {
      var discovered = session.discover(limit);
      assertEquals("OK",discovered.code());
      assertEquals(PortContract.OutputRule.RESOLVED,discovered.ports().require("temperature-out").outputRule());
      assertEquals("OK",session.resolve(new InputContracts(Map.of()),limit).code());
    }
  }

  @Test void anAlreadyPreparedSessionRejectsAnSdkChangeBeforeItsFirstPhase() throws Exception {
    var current = RuntimeLayout.currentExplodedOrPlainJars();
    var sdk = root.resolve("private-sdk.jar");
    if (Files.isDirectory(current.sdk())) {
      try (var entries = Files.walk(current.sdk());
           var out = new java.util.jar.JarOutputStream(Files.newOutputStream(sdk))) {
        for (var file : entries.filter(Files::isRegularFile).toList()) {
          out.putNextEntry(new java.util.jar.JarEntry(current.sdk().relativize(file).toString().replace('\\', '/')));
          Files.copy(file, out);
          out.closeEntry();
        }
      }
    } else Files.copy(current.sdk(), sdk);
    var libraries = new ArrayList<Path>();
    for (var type : List.of(PlanningWire.class, tools.jackson.databind.ObjectMapper.class,
        tools.jackson.core.JsonParser.class, com.fasterxml.jackson.annotation.JsonProperty.class))
      libraries.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()));
    var process = new PlanningProcess(new RuntimeLayout(current.javaExecutable(), current.verifier(),
        current.contracts(), sdk), libraries);
    try (var material = fixture()) {
      var policy = TrustedPluginPolicy.read(new ByteArrayInputStream((space.value() + " " + material.digest().value())
          .getBytes(StandardCharsets.UTF_8)));
      var planner = new PackageNodePlanner(profile, policy, process, 10_000);
      try (var session = planner.prepare(space, material, resolveContext(), "{}", Defaults.APPLY_DIRECT_LITERALS, context())) {
        // 追加可忽略的字节改变精确指纹，但仍保留原 SDK 类，能区分制品替换和损坏 JAR。
        Files.write(sdk, new byte[]{0}, StandardOpenOption.APPEND);
        assertEquals("PLANNING_BINDING", assertThrows(IOException.class, () -> session.discover(limit)).getMessage());
      }
    }
  }

  private PackageNodePlanner planner(PackageDigest digest) throws Exception {
    var policy = TrustedPluginPolicy.read(new ByteArrayInputStream((space.value() + " " + digest.value())
        .getBytes(StandardCharsets.UTF_8)));
    return new PackageNodePlanner(profile,policy,PlanningProcess.currentExplodedOrPlainJars(),10_000);
  }

  @Test void freezesOriginalPackageSchemaAndRejectsMissingOrAmbiguousBindings() throws Exception {
    String operation = """
        {"id":"device-area","interfaceProfile":"PACKAGE_ASYNC_EXECUTOR_V1","implementationClass":"testplugin.TrustedExtension",
         "operationRevision":"1","parameterSchema":"schemas/config.schema.json","resultSchema":"schemas/result.json",
         "continuationSchema":"schemas/config.schema.json","effectMode":"READ_ONLY","requestedCapabilities":["resource.dimension.read"]}
        """.strip();
    var entries = PackageFixtures.valid();
    String manifest = PackageFixtures.MANIFEST.replace("\"requiredCapabilities\":[]",
        "\"requiredCapabilities\":[\"STRICT_ASYNC_V1\",\"PACKAGE_ASYNC_EXECUTOR_V1\",\"CUSTOM_CODEC_V1\"]")
        .replace("\"providedCapabilities\":[]", "\"providedCapabilities\":[\"PORT_DISCOVERY_V1\"]")
        .replace("example.Planner", "testplugin.AsyncBindingPlanner")
        .replace("example.Factory", "testplugin.TrustedFactory")
        .replace("\"entryJar\":", "\"asyncOperations\":[" + operation + "]," + """
            "codecs":[{"id":"cache-codec","formatVersion":"1","implementationClass":"testplugin.TrustedExtension",
            "interfaceProfile":"PUBLIC_VALUE_CODEC_V1","valueSchema":"schemas/result.json"}],"entryJar":
            """.strip());
    entries.put("manifest.json", PackageFixtures.text(manifest));
    var types = List.<Class<?>>of(testplugin.AsyncBindingPlanner.class, testplugin.TrustedFactory.class,
        testplugin.TrustedExtension.class);
    var absent = assertThrows(MaterialPreparer.Rejected.class, () -> fixture(T05PackageFixture.planningJar(entries, types)));
    assertFalse(absent.result().staticChecksPassed());
    entries.put("schemas/result.json", PackageFixtures.text("""
        {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"string"}
        """));
    try (var material = fixture(T05PackageFixture.planningJar(entries, types));
         var session = planner(material.digest()).prepare(space, material, resolveContext(), "{}",
             Defaults.PRESERVE_MISSING, context())) {
      assertEquals("OK", session.discover(limit).code());
      var response = session.resolve(new InputContracts(Map.of()), limit);
      assertEquals("OK", response.code());
      var node = response.resolved();
      var operationRef = node.asyncOperation();
      assertEquals("device-area", operationRef.declaration().id());
      assertEquals(material.digest(), operationRef.packageDigest());
      assertEquals(PackageDigest.ofBytes(entries.get("schemas/config.schema.json")), operationRef.parameterSchemaDigest());
      assertEquals(operationRef.parameterSchemaDigest(), operationRef.continuationSchemaDigest());
      assertEquals(PackageDigest.ofBytes(entries.get("schemas/result.json")), operationRef.resultSchemaDigest());
      assertEquals(operationRef.resultSchemaDigest(), node.codecs().get(0).valueSchemaDigest());
      assertEquals(node, io.gewu.platform.json.ResolvedNodeJson.read(io.gewu.platform.json.ResolvedNodeJson.write(node)));
    }
    entries.put("manifest.json", PackageFixtures.text(manifest.replace(operation,
        operation + "," + operation.replace("device-area", "device-type"))));
    try (var material = fixture(T05PackageFixture.planningJar(entries, types));
         var session = planner(material.digest()).prepare(space, material, resolveContext(), "{}",
             Defaults.PRESERVE_MISSING, context())) {
      assertEquals("OK", session.discover(limit).code());
      assertEquals("ASYNC_OPERATION_SELECTION_REQUIRED", session.resolve(new InputContracts(Map.of()), limit).code());
    }
  }

  private ResolveContext resolveContext() {
    return new ResolveContext(new Identity("temperature"),new Revision("1"),Map.of(),Set.of("PORT_DISCOVERY_V1"));
  }

  private ValidationContext context() { return new ValidationContext(new Identity("planning-test"),root,() -> false); }

  private PreparedMaterial fixture() throws Exception {
    return fixture(T05PackageFixture.planning("0.1.0"));
  }

  private PreparedMaterial fixture(byte[] bytes) throws Exception {
    return new MaterialPreparer(profile).prepare(new PackageMaterial("planning-fixture",
        () -> new ByteArrayInputStream(bytes),PackageDigest.ofBytes(bytes)),context());
  }
}
