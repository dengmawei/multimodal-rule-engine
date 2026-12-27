package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.sdk.ManagedFrame.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.contracts.RuntimeWindow.Domain.*;
import static io.gewu.platform.sdk.EntryClosureTest.*;
import static org.junit.jupiter.api.Assertions.*;

class ManagedFrameTest {
  private static final BusinessKey KEY = new BusinessKey(id("device"), id("pump"));
  private static final Owner OWNER = new Owner(id("plant"), id("run"), id("join"), id("n"), KEY);

  @Test void rejectsForeignOrOverLimitStateBeforeBinding() {
    var foreign = new Cell(state("other", "latest"), null);
    assertThrows(IllegalArgumentException.class, () ->
        new ManagedFrame(OWNER, Map.of(foreign, new Int64Value(0)), Map.of(), 0));
    var base = state("n", "latest");
    var map = new StateDescriptor(id("n"), "latest", StateDescriptor.Kind.MAP, base.keySemantics(),
        base.valueSchema(), ValueType.Primitive.STRING, null, base.codecId(), base.stateFormatVersion(),
        base.cleanupPolicy(), base.resourceLimit());
    var excess = new ListValue(List.of(new Int64Value(1), new Int64Value(2)));
    assertThrows(IllegalArgumentException.class, () ->
        new ManagedFrame(OWNER, Map.of(new Cell(map, null), excess), Map.of(), 0));
  }

  @Test void cannotMoveActionsBetweenDomainsOrRegressRegistrationSequence() {
    var action = new Action(id("n"), KEY, id("snapshot"), EVENT_TIME, 5000, 3);
    var registration = new Registration(action, null);
    assertThrows(IllegalArgumentException.class, () -> new ManagedFrame(OWNER, Map.of(),
        Map.of(new Slot(action.slot(), RUNTIME_CLOCK), registration), 3));
    assertThrows(IllegalArgumentException.class, () -> new ManagedFrame(OWNER, Map.of(),
        Map.of(new Slot(action.slot(), EVENT_TIME), registration), 2));
    assertThrows(IllegalArgumentException.class, () -> new ManagedCallbacks.Observation(5000, 5000L, 4999L));
  }

  @Test void windowIdentitySurvivesProgressAndFinalization() {
    var waiting = new RuntimeWindow(2, id("strict"), 0, 5000, RuntimeWindow.Policy.STRICT,
        RuntimeWindow.ProgressSource.VERIFIED_MARKER, null, null);
    var closed = new RuntimeWindow(2, waiting.branchId(), 0, 5000, waiting.policy(), waiting.progressSource(),
        new RuntimeWindow.Marker(1, 8000, null, 5000L), 8000L);
    waiting.requireSuccessor(closed);
    assertEquals(ManagedTime.namespace(waiting), ManagedTime.namespace(closed));
    var timely = new RuntimeWindow(2, id("timely"), 0, 5000, RuntimeWindow.Policy.TIMELY,
        RuntimeWindow.ProgressSource.NONE, null, null);
    assertNotEquals(ManagedTime.namespace(timely), ManagedTime.namespace(closed));
  }
}
