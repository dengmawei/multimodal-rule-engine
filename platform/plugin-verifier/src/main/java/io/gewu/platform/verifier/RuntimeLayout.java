package io.gewu.platform.verifier;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.sdk.OperatorPlanner;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Host-selected Java and external runtime distribution. Never use a Boot application's whole
 * classpath.
 */
public record RuntimeLayout(Path javaExecutable, Path verifier, Path contracts, Path sdk) {
  public RuntimeLayout {
    javaExecutable = javaExecutable.toAbsolutePath().normalize();
    verifier = verifier.toAbsolutePath().normalize();
    contracts = contracts.toAbsolutePath().normalize();
    sdk = sdk.toAbsolutePath().normalize();
  }

  public void validate() throws IOException {
    if (!Files.isRegularFile(javaExecutable)) throw new IOException("JAVA_EXECUTABLE_UNAVAILABLE");
    for (Path path : List.of(verifier, contracts, sdk))
      if (!Files.isRegularFile(path) && !Files.isDirectory(path))
        throw new IOException("VERIFIER_RUNTIME_UNAVAILABLE");
  }

  public String classpath() {
    return String.join(
        File.pathSeparator, verifier.toString(), contracts.toString(), sdk.toString());
  }

  public PackageDigest sdkDigest() throws IOException {
    return HostFingerprint.sdk(contracts, sdk);
  }

  /** Development convenience only. Boot nested JAR URLs require explicit external RuntimeLayout. */
  public static RuntimeLayout currentExplodedOrPlainJars() throws IOException {
    try {
      Path java = Path.of(System.getProperty("java.home"), "bin", "java");
      if (!Files.isRegularFile(java))
        java = Path.of(System.getProperty("java.home"), "bin", "java.exe");
      var layout =
          new RuntimeLayout(
              java,
              location(VerifierMain.class),
              location(Identity.class),
              location(OperatorPlanner.class));
      layout.validate();
      return layout;
    } catch (java.net.URISyntaxException
        | IllegalArgumentException
        | FileSystemNotFoundException e) {
      throw new IOException("EXTERNAL_VERIFIER_RUNTIME_REQUIRED", e);
    }
  }

  private static Path location(Class<?> type) throws java.net.URISyntaxException {
    return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
  }
}
