package io.gewu.platform.asset;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.asset.persistence.CatalogMapper.Production;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.json.WireException;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PointProductionTest {
  private static final Input INPUT = new Input(new Key("P1", "P1.in"), Kind.TRIGGER, "inlet");
  private static final Write OUTPUT = new Write(new Key("P1", "P1.dp"), "dp", "FLOAT64", "MPa",
      true, "publish", "delta", "3", List.of(INPUT));
  private static final Plan PLAN = new Plan("pressure", "7", "9", List.of(OUTPUT));
  private static final Publication OWNER = new Publication("plant", "publish-7", PLAN);

  @Test void creationHoldsBothIdentitiesAndExtensionPermission() {
    var pending = new PointReservations();
    pending.retain(OUTPUT);
    assertTrue(pending.conflicts("P2", "P1.dp", "other"));
    assertTrue(pending.conflicts("P1", "another", "dp"));
    assertFalse(pending.conflicts("P2", "P2.dp", "dp"));
    assertThrows(WireException.class, () -> pending.checkUpgrade("P1", false));
    pending.checkUpgrade("P2", false);
    pending.checkUpgrade("P1", true);
  }

  @Test void existingTargetDoesNotDependOnExtensionPermission() {
    var pending = new PointReservations();
    pending.retain(new Write(OUTPUT.point(), "dp", "FLOAT64", "MPa", false,
        "publish", "delta", "3", List.of(INPUT)));
    pending.checkUpgrade("P1", false);
  }

  @Test void ownerRequiresOriginalRequestAndEntireFrozenBody() {
    var body = JsonMapper.builder().build().writeValueAsString(PLAN);
    var row = new Production("publish-7", "RESERVED", body, null, null);
    assertEquals("RESERVED", OWNER.phase(row));
    assertThrows(WireException.class, () -> OWNER.phase(null));
    assertThrows(WireException.class, () -> OWNER.phase(new Production("publish-8", "RESERVED", body, null, null)));
    var changed = new Publication("plant", "publish-7", new Plan("pressure", "8", "9", List.of(OUTPUT)));
    assertThrows(WireException.class, () -> changed.phase(row));
  }

  @Test void authorizationPrecedesAnyLookupOrDecision() {
    var registry = new PointProduction(null);
    for (var denied : List.of(new Access(new Identity("other"), true, Long.MAX_VALUE),
        new Access(new Identity("plant"), false, Long.MAX_VALUE), new Access(new Identity("plant"), true, 0))) {
      assertThrows(SecurityException.class, () -> registry.reserve(denied, OWNER));
      assertThrows(SecurityException.class, () -> registry.query(denied, OWNER));
      assertThrows(SecurityException.class, () -> registry.boundWrites(denied, OWNER));
      for (var decision : Decision.values())
        assertThrows(SecurityException.class, () -> registry.decide(denied, OWNER, decision));
    }
  }
}
