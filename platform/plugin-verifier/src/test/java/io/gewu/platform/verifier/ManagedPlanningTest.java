package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import plannerfixture.ManagedPlanner;
import static org.junit.jupiter.api.Assertions.*;

class ManagedPlanningTest {
  @TempDir Path root;
  private static final String TOKEN = "MANAGED_CALLBACKS_V2.EVENT.DUAL.VALUE.WINDOW.MAP";
  private static final Set<String> AVAILABLE = Set.of(TOKEN, "KEYED_STATE_V1");
  private static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{8});

  @Test void requiresExactProfileAndConcreteTimerCallbackInPlanningChild() throws Exception {
    assertEquals(TOKEN, ManagedPlanner.DUAL.capability());
    var accepted = resolve("ok", AVAILABLE, ManagedPlanner.class);
    assertEquals("OK", accepted.code());
    assertEquals(AVAILABLE, accepted.resolved().requiredCapabilities());
    assertNull(SamplingChecks.nodeMismatch(manifest(Set.of(TOKEN)), accepted.resolved(), AVAILABLE));
    assertEquals("MANAGED_DECLARATION_MISMATCH",
        SamplingChecks.nodeMismatch(manifest(Set.of()), accepted.resolved(), AVAILABLE));
    assertEquals("MANAGED_COMBINATION_MISSING",
        SamplingChecks.nodeMismatch(manifest(Set.of(TOKEN)), accepted.resolved(), Set.of("KEYED_STATE_V1")));

    var separate = Set.of("EVENT_TIME_TIMER_V1", "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1",
        "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.WINDOW.MAP",
        "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.WINDOW.MAP");
    assertEquals("MANAGED_COMBINATION_MISSING", resolve("split", separate, ManagedPlanner.class).code());
    assertEquals("MANAGED_CALLBACK_REQUIRED",
        resolve("wrong", AVAILABLE, ManagedPlanner.UnverifiedFactory.class).code());
  }

  @Test void rejectsIncompatibleStateBudgetAndAmbiguousSelection() throws Exception {
    for (var example : Map.of("large", "MANAGED_STATE_LIMIT", "list", "MANAGED_STATE_UNSUPPORTED",
        "mixed", "MANAGED_COMBINATION_UNSUPPORTED", "two", "MANAGED_COMBINATION_MISMATCH").entrySet()) {
      var result = resolve(example.getKey(), AVAILABLE, ManagedPlanner.class);
      assertEquals(example.getValue(), result.code());
      assertNull(result.resolved());
    }
  }

  private Manifest manifest(Set<String> provided) {
    return new Manifest("1.1-candidate", "example", "1", "test.managed",
        new PackagePath("definition.json"), new PackagePath("schema.json"),
        new Manifest.Compatibility(1, 1, 17, "wp01-candidate-1"), Set.of("KEYED_STATE_V1"), provided, Map.of(),
        new Manifest.Backend("java-plugin", new PackagePath("operator.jar"), null,
            ManagedPlanner.class.getName(), ManagedPlanner.class.getName()),
        new Manifest.Frontend("iframe", new PackagePath("index.html"), null, Set.of()),
        null, null, List.of(), Map.of());
  }

  private PlanningWire.Response resolve(String mode, Set<String> available, Class<?> factory) throws Exception {
    var directory = Files.createDirectory(root.resolve(mode));
    var jar = directory.resolve("plugin.jar");
    try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
      for (var type : List.of(ManagedPlanner.class, ManagedPlanner.UnverifiedFactory.class)) {
        var name = type.getName().replace('.', '/') + ".class";
        out.putNextEntry(new JarEntry(name));
        try (var file = type.getResourceAsStream("/" + name)) {
          Objects.requireNonNull(file).transferTo(out);
        }
        out.closeEntry();
      }
    }
    var staged = new VerificationRequest(new Identity(mode), new Identity("test"), DIGEST,
        HostFingerprint.sdk(), DIGEST, ManagedPlanner.class.getName(), factory.getName(),
        List.of(new VerificationRequest.Jar("plugin.jar", PackageDigest.ofBytes(Files.readAllBytes(jar)), Files.size(jar))));
    var config = new ConfigurationJsonCodec().canonicalize("{\"mode\":\"" + mode + "\"}");
    var context = new ResolveContext(new Identity("node"), new Revision("1"), Map.of(), available);
    var ports = new PortShape(List.of());
    var request = PlanningWire.Request.discover(new Identity("prepare"), DIGEST, "test.managed", config, context, ports)
        .resolve(staged.attemptId(), ports, new InputContracts(Map.of()));
    return PlanningProcess.currentExplodedOrPlainJars().run(directory, staged, request, Duration.ofSeconds(10));
  }
}
