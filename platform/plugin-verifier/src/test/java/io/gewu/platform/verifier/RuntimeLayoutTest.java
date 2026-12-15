package io.gewu.platform.verifier;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.sdk.OperatorPlanner;
import java.nio.file.*;
import org.junit.jupiter.api.Test;

class RuntimeLayoutTest {
  @Test
  void explicitRuntimeUsesOnlyVerifierAndPublicSdkLocations() throws Exception {
    var layout = RuntimeLayout.currentExplodedOrPlainJars();
    assertEquals(
        3,
        layout.classpath().split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)).length);
    assertEquals(HostFingerprint.sdk(), layout.sdkDigest());
    assertEquals(
        Path.of(Identity.class.getProtectionDomain().getCodeSource().getLocation().toURI()),
        layout.contracts());
    assertEquals(
        Path.of(OperatorPlanner.class.getProtectionDomain().getCodeSource().getLocation().toURI()),
        layout.sdk());
  }

  @Test
  void missingRuntimeIsRejectedBeforeCreatingAnyProcessResponsibility() {
    assertThrows(
        java.io.IOException.class,
        () ->
            new ProcessSupervisor(
                new RuntimeLayout(
                    Path.of("missing-java"),
                    Path.of("missing-worker"),
                    Path.of("missing-contracts"),
                    Path.of("missing-sdk"))));
  }
}
