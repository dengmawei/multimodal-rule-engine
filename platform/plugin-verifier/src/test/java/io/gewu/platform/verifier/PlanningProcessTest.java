package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningWire;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.jar.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import plannerfixture.DesignPlanner;
import static org.junit.jupiter.api.Assertions.*;

class PlanningProcessTest {
  @TempDir Path root;
  private static final PackageDigest PACKAGE = PackageDigest.ofBytes(new byte[]{17});
  private static final Identity DICTIONARY = new Identity("unit-dictionary");
  private static final PackageDigest RESOURCE = PackageDigest.ofBytes(new byte[]{21});

  @Test void realChildDiscoversThenResolvesUsingFrozenBindingAndTypes() throws Exception {
    var process = PlanningProcess.currentExplodedOrPlainJars();
    var discovery = request("discover","normal",null);
    var a = run(process,discovery,Duration.ofSeconds(8));
    assertEquals("OK",a.code());
    assertEquals(List.of("in","out"),a.ports().ports().stream().map(PortContract::portId).toList());
    var resolve = discovery.resolve(new Identity("resolve"),a.ports(),inputs(new ValueType.DecimalType(20,4)));
    var b = run(process,resolve,Duration.ofSeconds(8));
    assertEquals("OK",b.code());
    assertEquals(PACKAGE,b.resolved().packageDigest());
    assertEquals(Map.of(DICTIONARY,RESOURCE),b.resolved().fixedDependencies());
    assertEquals(inputs(new ValueType.DecimalType(20,4)).byPort().get("in").get(0).contract(),
        b.resolved().outputContracts().get("out"));
    assertEquals(b,PlanningWire.response(PlanningWire.write(b)));
  }

  @Test void fixedPortsAndPortChangesAreCheckedDuringActualResolution() throws Exception {
    var process = PlanningProcess.currentExplodedOrPlainJars();
    var discovery = request("fixed","changed",DesignPlanner.shape("in"));
    var a = run(process,discovery,Duration.ofSeconds(8));
    assertEquals("OK",a.code());
    var moved = discovery.resolve(new Identity("changed-ports"),a.ports(),inputs(new ValueType.DecimalType(20,4)));
    assertEquals("PORT_SHAPE_UNSTABLE",run(process,moved,Duration.ofSeconds(8)).code());
    var incompatible = discovery.resolve(new Identity("incompatible-input"),a.ports(),inputs(ValueType.Primitive.STRING));
    assertEquals("INPUT_FIELD_TYPE_MISMATCH",run(process,incompatible,Duration.ofSeconds(8)).code());
  }

  @Test void timedOutChildCannotProvideAPlanningResult() throws Exception {
    var request = request("timeout","slow",null);
    var exception = assertThrows(IOException.class,() -> run(PlanningProcess.currentExplodedOrPlainJars(),request,
        Duration.ofSeconds(2)));
    assertEquals("PLANNING_TIMED_OUT",exception.getMessage());
    assertFalse(Files.exists(root.resolve("timeout/planning-response.json")));
  }

  @Test void resolvedOutputMustSatisfyItsDiscoveredPortRequirement() throws Exception {
    var process = PlanningProcess.currentExplodedOrPlainJars();
    var discovery = request("output-discovery","badoutput",null);
    var first = run(process,discovery,Duration.ofSeconds(8));
    assertEquals("OK",first.code());
    var result = run(process,discovery.resolve(new Identity("bad-output"),first.ports(),
        inputs(new ValueType.DecimalType(20,4))),Duration.ofSeconds(8));
    assertEquals("OUTPUT_EVENT_INCOMPATIBLE",result.code());
    assertNull(result.resolved());
  }

  @Test void rejectsDifferentStagedJarBeforeInvokingPlanner() throws Exception {
    var request = request("integrity","slow",null);
    Path directory = Files.createDirectory(root.resolve("tampered"));
    var staged = stage(directory,request.attemptId());
    Files.write(directory.resolve("plugin.jar"),new byte[]{1},StandardOpenOption.APPEND);
    var answer = PlanningProcess.currentExplodedOrPlainJars().run(directory,staged,request,Duration.ofSeconds(8));
    assertEquals("PLANNING_JAR_INTEGRITY",answer.code());
  }

  @Test void preservesNestedCanonicalConfigurationThroughTaggedResponse() throws Exception {
    String raw = "{\"mode\":\"normal\",\"nested\":" + "{\"item\":".repeat(45) + "null" + "}".repeat(46);
    var baseline = request("nested","normal",null);
    var config = new ConfigurationJsonCodec().canonicalize(raw);
    var context = new ResolveContext(baseline.context().nodeId(),baseline.context().contextRevision(),
        baseline.context().resources(),baseline.context().availableCapabilities());
    var discover = PlanningWire.Request.discover(baseline.attemptId(),PACKAGE,"fixture.temperature",config,context,null);
    var process = PlanningProcess.currentExplodedOrPlainJars();
    var first = run(process,discover,Duration.ofSeconds(8));
    var next = discover.resolve(new Identity("nested-resolve"),first.ports(),inputs(new ValueType.DecimalType(20,4)));
    var result = run(process,next,Duration.ofSeconds(8));
    assertEquals("OK",result.code());
    assertEquals(config.value(),result.resolved().canonicalConfig().value());
  }

  private static PlanningWire.Request request(String attempt,String mode,PortShape fixed) {
    var document = new ConfigurationJsonCodec().canonicalize("{\"mode\":\"" + mode + "\"}");
    var description = new PublicValue.ObjectValue(Map.of("evidence",new PublicValue.BytesValue(new byte[]{0,1}),
        "last",new PublicValue.Int64Value(Long.MAX_VALUE)));
    var snapshot = new ResourceSnapshot(DICTIONARY,ResourceSnapshot.Kind.UNIT_DICTIONARY,RESOURCE,description,Set.of("read"));
    var context = new ResolveContext(new Identity("node"),new Revision("1"),Map.of(DICTIONARY,snapshot),
        Set.of("PORT_DISCOVERY_V1"));
    return PlanningWire.Request.discover(new Identity(attempt),PACKAGE,"fixture.temperature",document,context,fixed);
  }

  private static InputContracts inputs(ValueType type) {
    var event = new EventContract(new Identity("measurement-v1"),Set.of("measurement"),
        Map.of("value",new EventContract.Field(type,true,"K","temperature")),
        new EventContract.KeySemantics("measurement",List.of("entityKey"),new Identity("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1L,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),
        Set.of("ORIGINAL_VALID"));
    return new InputContracts(Map.of("in",List.of(new InputContracts.Binding(
        new Identity("edge"),new Identity("source"),"out",event))));
  }

  private PlanningWire.Response run(PlanningProcess process,PlanningWire.Request request,Duration limit) throws Exception {
    Path directory = Files.createDirectory(root.resolve(request.attemptId().value()));
    return process.run(directory,stage(directory,request.attemptId()),request,limit);
  }

  private static VerificationRequest stage(Path directory,Identity attempt) throws Exception {
    Path jar = directory.resolve("plugin.jar");
    try (var out = new JarOutputStream(Files.newOutputStream(jar));
        var compiled = DesignPlanner.class.getResourceAsStream("DesignPlanner.class")) {
      out.putNextEntry(new JarEntry("plannerfixture/DesignPlanner.class"));
      Objects.requireNonNull(compiled).transferTo(out);
      out.closeEntry();
    }
    return new VerificationRequest(attempt,new Identity("planning-test"),PACKAGE,HostFingerprint.sdk(),RESOURCE,
        DesignPlanner.class.getName(),"plannerfixture.MissingFactory",List.of(new VerificationRequest.Jar(
            "plugin.jar",PackageDigest.ofBytes(Files.readAllBytes(jar)),Files.size(jar))));
  }
}
