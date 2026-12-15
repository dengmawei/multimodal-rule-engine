package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.jar.*;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerifierArtifactIT {
  @TempDir Path temporary;

  @Test
  void verifierAndPlannerDistributionsUseTheSelectedPublicLibraries() throws IOException {
    Path root = SourcePolicy.root();
    Path distributions = root.resolve("plugin-verifier/target");
    for (String module : List.of("operator-sdk", "contracts")) {
      String file = module + "-0.1.0-SNAPSHOT.jar";
      var expected = PackageDigest.ofBytes(Files.readAllBytes(root.resolve(module + "/target/" + file)));
      for (String name : List.of("runtime", "planning-runtime")) {
        Path embedded = distributions.resolve(name).resolve("lib").resolve(file);
        assertEquals(expected, PackageDigest.ofBytes(Files.readAllBytes(embedded)), name + " " + module);
      }
    }
  }

  @Test
  void plainRuntimeDistributionActuallyLoadsPluginWithoutServiceDependencies() throws Exception {
    Path distribution = SourcePolicy.root().resolve("plugin-verifier/target/runtime");
    Path javaExecutable = RuntimeLayout.currentExplodedOrPlainJars().javaExecutable();
    var runtime =
        new RuntimeLayout(
            javaExecutable,
            distribution.resolve("plugin-verifier-0.1.0-SNAPSHOT.jar"),
            distribution.resolve("lib/contracts-0.1.0-SNAPSHOT.jar"),
            distribution.resolve("lib/operator-sdk-0.1.0-SNAPSHOT.jar"));
    runtime.validate();
    try (var files = Files.walk(distribution)) {
      assertEquals(3, files.filter(Files::isRegularFile).count());
    }
    Path classes = Files.createDirectory(temporary.resolve("classes"));
    Path source = temporary.resolve("Entry.java");
    Files.writeString(
        source,
        """
package artifact;
import io.gewu.platform.sdk.*;
public class Entry implements OperatorPlanner, OperatorFactory {
  public Entry() {}
  public ValidationResult validateConfig(ConfigView c) { throw new AssertionError(); }
  public ResolvedNode resolve(ResolveContext r, ConfigView c, InputContracts i) { throw new AssertionError(); }
  public Operator create(ResolvedNode n, OperatorContext c) { throw new AssertionError(); }
}
""");
    assertEquals(
        0,
        ToolProvider.getSystemJavaCompiler()
            .run(
                null,
                null,
                null,
                "--release",
                "17",
                "-classpath",
                runtime.contracts() + File.pathSeparator + runtime.sdk(),
                "-d",
                classes.toString(),
                source.toString()));
    Path jar = temporary.resolve("plugin.jar");
    try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
      output.putNextEntry(new JarEntry("artifact/Entry.class"));
      Files.copy(classes.resolve("artifact/Entry.class"), output);
      output.closeEntry();
    }
    var request =
        new VerificationRequest(
            new Identity("artifact-attempt"),
            new Identity("artifact-space"),
            PackageDigest.ofBytes(new byte[] {1}),
            runtime.sdkDigest(),
            PackageDigest.ofBytes(
                "entry-artifact-fixture-profile".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            "artifact.Entry",
            "artifact.Entry",
            List.of(
                new VerificationRequest.Jar(
                    "plugin.jar",
                    PackageDigest.ofBytes(Files.readAllBytes(jar)),
                    Files.size(jar))));
    var supervisor = new ProcessSupervisor(runtime);
    supervisor.start(temporary, request, Duration.ofSeconds(10));
    try {
      long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
      ProcessSupervisor.Observation observed;
      do {
        observed = supervisor.query(temporary);
        if (observed.terminationProven()) break;
        Thread.sleep(25);
      } while (System.nanoTime() < until);
      assertTrue(observed.successful(), observed.toString());
      assertEquals(runtime.sdkDigest(), observed.result().sdkDigest());
    } finally {
      var observation = supervisor.cancel(temporary);
      if (!observation.terminationProven()) {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!supervisor.query(temporary).terminationProven() && System.nanoTime() < until)
          Thread.sleep(25);
        assertTrue(supervisor.query(temporary).terminationProven());
      }
    }
  }
}
