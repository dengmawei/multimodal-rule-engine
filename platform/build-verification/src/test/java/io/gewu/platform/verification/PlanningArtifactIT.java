package io.gewu.platform.verification;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.io.File;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.jar.*;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PlanningArtifactIT {
  @TempDir Path work;

  @Test void packagedPlanningRuntimeLoadsTheSdkAndWireLibrariesInAChild() throws Exception {
    Path dist = SourcePolicy.root().resolve("plugin-verifier/target/planning-runtime");
    var libs = dist.resolve("lib");
    var runtime = new RuntimeLayout(RuntimeLayout.currentExplodedOrPlainJars().javaExecutable(),
        dist.resolve("plugin-verifier-0.1.0-SNAPSHOT.jar"),libs.resolve("contracts-0.1.0-SNAPSHOT.jar"),
        libs.resolve("operator-sdk-0.1.0-SNAPSHOT.jar"));
    List<Path> wire;
    try (var paths = Files.list(libs)) {
      wire = paths.filter(p -> !p.equals(runtime.contracts()) && !p.equals(runtime.sdk())).sorted().toList();
    }
    assertEquals(4,wire.size());
    assertTrue(wire.stream().allMatch(p -> {
      String name = p.getFileName().toString();
      return name.startsWith("contract-json-") || name.startsWith("jackson-");
    }));
    var child = new PlanningProcess(runtime,wire);
    var classes = Files.createDirectory(work.resolve("classes"));
    var source = Files.writeString(work.resolve("Planner.java"),"""
        package artifact;
        import io.gewu.platform.sdk.*;
        import java.util.List;
        public class Planner implements OperatorPlanner, PortDescriber {
          public ValidationResult validateConfig(ConfigView c) { return new ValidationResult(List.of()); }
          public PortShape describePorts(ConfigView c) { return new PortShape(List.of()); }
          public ResolvedNode resolve(ResolveContext r, ConfigView c, InputContracts i) { throw new AssertionError(); }
        }
        """);
    assertEquals(0,ToolProvider.getSystemJavaCompiler().run(null,null,null,"--release","17","-classpath",
        runtime.contracts() + File.pathSeparator + runtime.sdk(),"-d",classes.toString(),source.toString()));
    Path jar = work.resolve("plugin.jar");
    try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
      out.putNextEntry(new JarEntry("artifact/Planner.class"));
      Files.copy(classes.resolve("artifact/Planner.class"),out);
      out.closeEntry();
    }
    var digest = PackageDigest.ofBytes(Files.readAllBytes(jar));
    var attempt = new Identity("release-discovery");
    var staging = new VerificationRequest(attempt,new Identity("release-fixture"),digest,runtime.sdkDigest(),digest,
        "artifact.Planner","artifact.UnusedFactory",List.of(new VerificationRequest.Jar("plugin.jar",digest,Files.size(jar))));
    var request = PlanningWire.Request.discover(attempt,digest,"artifact.discovery",
        new ConfigurationJsonCodec().canonicalize("{}"),
        new ResolveContext(new Identity("node"),new Revision("1"),Map.of(),Set.of("PORT_DISCOVERY_V1")),null);
    var response = child.run(work,staging,request,Duration.ofSeconds(8));
    assertEquals("OK",response.code());
    assertEquals(new PortShape(List.of()),response.ports());
  }
}
