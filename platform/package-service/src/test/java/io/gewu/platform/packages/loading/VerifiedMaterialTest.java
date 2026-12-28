package io.gewu.platform.packages.loading;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.ResolveContext;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedMaterialTest {
  private PackageDigest stamp(String attempt, List<String> capabilities, String sdk, String config) {
    var context = new ResolveContext(new Identity("source"), new Revision("1"), Map.of(),
        new LinkedHashSet<>(capabilities));
    var request = PlanningWire.Request.discover(new Identity(attempt), PlanningWire.digest("package"),
        "asset.input", new ConfigurationJsonCodec().canonicalize(config), context, null);
    return PackageNodePlanner.fingerprint(request, PlanningWire.digest(sdk), PlanningWire.digest("profile"));
  }

  @Test void ignoresOnlyAttemptAndSetOrder() {
    var initial = stamp("first", List.of("A", "B"), "sdk", "{}");
    assertEquals(initial, stamp("second", List.of("B", "A"), "sdk", "{}"));
    assertNotEquals(initial, stamp("first", List.of("A"), "sdk", "{}"));
    assertNotEquals(initial, stamp("first", List.of("A", "B"), "updated", "{}"));
    assertNotEquals(initial, stamp("first", List.of("A", "B"), "sdk", "{\"quantity\":1}"));
  }
}
