package io.gewu.platform.worker;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.plan.InitialUnitPreparation.Unit;
import io.gewu.platform.plan.SampleState;
import org.junit.jupiter.api.Test;

class InitialUnitPreparationTest {
  @Test void logicalUnitSurvivesPlacementChangesButReplicaTracksActualSession() {
    var first = Unit.singleton("scope-a","run-a","measure","OPERATOR","worker-a","session-a");
    var moved = Unit.singleton("scope-a","run-b","measure","OPERATOR","worker-b","session-b");
    var different = Unit.singleton("scope-b","run-b","measure","OPERATOR","worker-b","session-b");
    assertEquals(first.unitId(),moved.unitId());
    assertNotEquals(first.replicaId(),moved.replicaId());
    assertNotEquals(first.unitId(),different.unitId());
    assertNotEquals(first.unitId(),Unit.singleton("scope-a","run-a","convert","OPERATOR","worker-a","session-a").unitId());
  }

  @Test void identicalDeviceKeysInDifferentRunScopesKeepSeparateStateUnits() {
    String deviceKey=SampleState.key("devices",new TextValue("D1"));
    var first=Unit.keyed("scope-a","run-a","measure","OPERATOR","worker-a","session-a","devices",deviceKey);
    var resumed=Unit.keyed("scope-a","run-b","measure","OPERATOR","worker-b","session-b","devices",deviceKey);
    var other=Unit.keyed("scope-b","run-c","measure","OPERATOR","worker-b","session-b","devices",deviceKey);
    assertEquals(first.unitId(),resumed.unitId());
    assertNotEquals(first.replicaId(),resumed.replicaId());
    assertNotEquals(first.unitId(),other.unitId());
  }
}
