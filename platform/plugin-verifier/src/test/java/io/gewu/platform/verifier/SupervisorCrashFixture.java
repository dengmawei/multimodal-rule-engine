package io.gewu.platform.verifier;

import java.nio.file.Path;
import java.time.Duration;

/** Actual coordinator JVM failure fixture; no simulated ACK or forged receipt. */
public final class SupervisorCrashFixture {
  public static void main(String[] args) throws Exception {
    var request = VerificationWire.readRequest(Path.of(args[0]));
    new ProcessSupervisor().start(Path.of(args[1]), request, Duration.ofSeconds(10));
    Runtime.getRuntime().halt(0);
  }
}
