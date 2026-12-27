package io.gewu.platform.verifier;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.sdk.OperatorPlanner;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.jar.*;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Only explicitly authored, reviewed local fixtures are executed, always in a child JVM. */
class VerifierProcessTest {
  @TempDir Path root;

  @Test
  void loadsPinnedPeriodicPackageOnCurrentSdkWithoutRebuildingIt() throws Exception {
    var path = Path.of("src/test/resources/compatibility/periodic-asset-2.0.0.zip");
    var digest = new PackageDigest("sha256:369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478");
    assertEquals(digest, PackageDigest.ofBytes(Files.readAllBytes(path)));
    try (var zip = new java.util.zip.ZipFile(path.toFile())) {
      var json = new String(zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(),
          java.nio.charset.StandardCharsets.UTF_8);
      var manifest = new ManifestJsonCodec().read(json);
      assertEquals(Set.of("SAMPLING_GROUP_V1", "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1", "EVENT_TIME_TIMER_V1"),
          manifest.requiredCapabilities());

      var backend = manifest.backend();
      var jar = zip.getInputStream(zip.getEntry(backend.entryJar().value())).readAllBytes();
      Files.write(root.resolve("plugin.jar"), jar);
      var request = new VerificationRequest(new Identity("legacy"), new Identity("test"), digest,
          HostFingerprint.sdk(), PackageDigest.ofBytes(new byte[]{1}), backend.plannerClass(), backend.factoryClass(),
          List.of(new VerificationRequest.Jar("plugin.jar", PackageDigest.ofBytes(jar), jar.length)),
          List.of(), VerificationRequest.SamplingBinding.from(manifest));
      var result = run(request);
      assertEquals("ENTRY_OK", result.code());
      assertEquals(digest, result.packageDigest());
      assertEquals(2, result.constructedEntries());
    }
  }

  @Test
  void constructorCanReadItsOwnBundledResourcesThroughThreadContextLoader() throws Exception {
    var result =
        run(
            fixture(
                "if (Thread.currentThread().getContextClassLoader().getResource(\"private-resource.txt\")"
                    + " == null) throw new IllegalStateException(\"missing own resource\");",
                true));
    assertEquals(VerificationResult.Status.PASS, result.status());
  }

  @Test
  void constructsRealEntriesWithoutCallingBusinessMethodsOrInheritingHostProperties()
      throws Exception {
    var request =
        fixture("if (System.getenv(\"GEWU_TEST_SECRET\") != null) throw new Error();", true);
    var result = run(request);
    assertEquals(VerificationResult.Status.PASS, result.status());
    assertEquals(2, result.constructedEntries());
    assertTrue(result.loaderClosed());
    assertTrue(result.unverified().contains("BUSINESS_CALLBACKS"));
    assertEquals(request.attemptId(), result.attemptId());
    assertNull(System.getProperty("gewu.t04.initialized"));
    assertEquals(0, result.remainingThreads());
  }

  @Test
  void wrongSpiIsRejectedBeforeStaticInitialization() throws Exception {
    var request = fixture("throw new Error(\"CONSTRUCTOR_RAN\");", false);
    var result = run(request);
    assertEquals("SPI_TYPE", result.code());
    assertEquals(0, result.constructedEntries());
  }

  @Test
  void constructorFailureIsNotAnInstallationOrSuccessfulLoad() throws Exception {
    var result = run(fixture("throw new IllegalStateException(\"fixture\");", true));
    assertEquals(VerificationResult.Status.FAIL, result.status());
    assertEquals("ENTRY_CONSTRUCTION", result.code());
    assertTrue(result.loaderClosed());
  }

  @Test
  void liveConstructorThreadIsFailureEvenThoughProcessWillTerminate() throws Exception {
    var result =
        run(
            fixture(
                "Thread t = new Thread(() -> { try { Thread.sleep(60000); } catch"
                    + " (InterruptedException e) {} }); t.start();",
                true));
    assertEquals("CONSTRUCTOR_RESOURCE_LEAK", result.code());
    assertTrue(result.remainingThreads() > 0);
  }

  @Test
  void alteredJarFailsBeforeAnyEntryRuns() throws Exception {
    var request = fixture("", true);
    Files.write(root.resolve("plugin.jar"), new byte[] {1}, StandardOpenOption.APPEND);
    assertEquals("JAR_INTEGRITY", run(request).code());
  }

  @Test
  void packageCannotAccessVerifierImplementationThroughParentLoader() throws Exception {
    var result =
        run(
            fixture(
                "try {"
                    + " getClass().getClassLoader().loadClass(\"io.gewu.platform.verifier.VerifierMain\");"
                    + " throw new Error(\"leak\"); } catch (ClassNotFoundException expected) {}",
                true));
    assertEquals(VerificationResult.Status.PASS, result.status());
  }

  VerificationRequest fixture(String constructor, boolean implementsSpi) throws Exception {
    Path source = Files.createDirectory(root.resolve("src")),
        classes = Files.createDirectory(root.resolve("classes"));
    String declaration = implementsSpi ? " implements OperatorPlanner" : "";
    Files.writeString(
        source.resolve("Planner.java"),
        """
package fixture;
import io.gewu.platform.sdk.*;
public class Planner%s {
  static { System.setProperty("gewu.t04.initialized", "yes"); }
  public Planner() { %s }
  public ValidationResult validateConfig(ConfigView c) { throw new AssertionError("MUST_NOT_CALL"); }
  public ResolvedNode resolve(ResolveContext c, ConfigView v, InputContracts i) { throw new AssertionError("MUST_NOT_CALL"); }
}
"""
            .formatted(declaration, constructor));
    Files.writeString(
        source.resolve("Factory.java"),
        """
package fixture;
import io.gewu.platform.sdk.*;
public class Factory implements OperatorFactory {
  public Factory() {}
  public Operator create(ResolvedNode n, OperatorContext c) { throw new AssertionError("MUST_NOT_CALL"); }
}
""");
    int compile =
        ToolProvider.getSystemJavaCompiler()
            .run(
                null,
                null,
                null,
                "--release",
                "17",
                "-classpath",
                classpath(),
                "-d",
                classes.toString(),
                source.resolve("Planner.java").toString(),
                source.resolve("Factory.java").toString());
    assertEquals(0, compile);
    Path jar = root.resolve("plugin.jar");
    try (var out = new JarOutputStream(Files.newOutputStream(jar));
        var files = Files.walk(classes)) {
      for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
        out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
        Files.copy(file, out);
        out.closeEntry();
      }
      out.putNextEntry(new JarEntry("private-resource.txt"));
      out.write(new byte[] {1});
      out.closeEntry();
    }
    return new VerificationRequest(
        new Identity("attempt-1"),
        new Identity("space-1"),
        PackageDigest.ofBytes(new byte[] {1}),
        HostFingerprint.sdk(),
        PackageDigest.ofBytes(
            "entry-component-fixture-profile".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        "fixture.Planner",
        "fixture.Factory",
        List.of(
            new VerificationRequest.Jar(
                "plugin.jar", PackageDigest.ofBytes(Files.readAllBytes(jar)), Files.size(jar))));
  }

  VerificationResult run(VerificationRequest request) throws Exception {
    Path input = root.resolve("request.bin"), output = root.resolve("result.bin");
    VerificationWire.writeRequest(input, request);
    var builder =
        new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xmx64m",
            "-cp",
            classpath(),
            "io.gewu.platform.verifier.VerifierMain",
            input.toString(),
            output.toString());
    String systemRoot = builder.environment().get("SystemRoot");
    builder.environment().clear();
    if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
    builder
        .directory(root.toFile())
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD);
    var process = builder.start();
    try {
      assertTrue(
          process.waitFor(15, TimeUnit.SECONDS), "child must terminate even with a leaked thread");
      var result = VerificationWire.readResult(output);
      assertEquals(result.status() == VerificationResult.Status.PASS ? 0 : 2, process.exitValue());
      return result;
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        assertTrue(process.waitFor(5, TimeUnit.SECONDS));
      }
    }
  }

  static String classpath() throws Exception {
    var paths = new ArrayList<String>();
    for (Class<?> type : List.of(VerifierMain.class, OperatorPlanner.class, Identity.class))
      paths.add(
          Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    return String.join(File.pathSeparator, paths);
  }
}
