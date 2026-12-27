package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.PointRule.Action;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.Control;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.control.client.ControlJson.write;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedSamplingObservationsTest extends ManagedRunSample {
  private final RunTransferMapper mapper = mock(RunTransferMapper.class);
  private final Viewer viewer = new Viewer("tenant", "org", "plant", "operator", "service", Long.MAX_VALUE);
  private final ManagedRunHost.Policy[] grants = {policy("run1"), policy("run2")};
  private final ManagedSamplingObservations observations = new ManagedSamplingObservations(
      new ManagedRunHost(() -> grants, Clock.systemUTC()), mapper);

  ManagedSamplingObservationsTest() throws Exception { super(); }

  private static ManagedRunHost.Policy policy(String run) {
    return new ManagedRunHost.Policy("tenant", "org", "plant", "service", "operator", "pump", run,
        Long.MAX_VALUE, Set.of());
  }

  private String control(boolean interrupted) {
    var plan = Plan.freeze(scope, id("v1"), plans.get(2), sdk, codec, branches);
    return write(new State(interrupted ? 2 : 1, plan, null, List.of(), interrupted));
  }

  private static Map<String,Object> parent(String run, String version, List<Action> actions) {
    return Map.of("operationId", run, "instance", "RUNNING", "version", version, "actions", actions,
        "controlRevision", "8", "cause", "WAITING_INPUT", "calculation", "WAITING");
  }

  @Test void oneBatchRetainsOnlyExistingStopAndDropsOldFrames() {
    var batch = observations.batch(viewer);
    batch.include(id("pump"), parent("run1", "v1", List.of(Action.PAUSE, Action.STOP)), "4", "p");
    batch.include(id("pump"), parent("run2", "v1", List.of()), "5", "q");
    var rows = new ArrayList<Map<String,Object>>();
    rows.add(Map.of("operationId", "run1", "eventId", "old"));
    rows.add(Map.of("operationId", "run1", "eventId", "other"));
    rows.add(parent("other", "v1", List.of(Action.PAUSE)));
    when(mapper.controls(anyList())).thenReturn(List.of(new Control("plant", "pump", "run1", control(true)),
        new Control("plant", "pump", "run2", control(true))));

    batch.apply(rows);

    org.mockito.Mockito.verify(mapper).controls(argThat(keys -> keys.size() == 2 && keys.contains(scope)));
    verifyNoMoreInteractions(mapper);
    assertEquals(3, rows.size());
    assertEquals("WAITING_INPUT", rows.get(0).get("cause"));
    for (var row : rows.subList(1, 3)) {
      assertEquals("RUNNING", row.get("instance"));
      assertEquals("8", row.get("controlRevision"));
      assertEquals("2", row.get("managedRevision"));
      assertEquals("INTERRUPTED", row.get("calculation"));
      assertEquals("MANAGED_INTERRUPTED", row.get("cause"));
      assertEquals("run1".equals(row.get("operationId")) ? List.of(Action.STOP) : List.of(), row.get("actions"));
      assertFalse(row.containsKey("eventId"));
    }
  }

  @Test void unrelatedAndUninterruptedRecordsDoNotOverrideParent() {
    var stop = control(true);
    var parent = parent("run1", "v1", List.of(Action.PAUSE, Action.STOP));
    var rows = new ArrayList<>(List.of(parent));
    var batch = observations.batch(viewer);
    batch.include(id("pump"), parent, "4", "p");
    when(mapper.controls(anyList())).thenReturn(List.of(new Control("other", "pump", "run1", stop),
        new Control("plant", "other", "run1", stop), new Control("plant", "pump", "other", stop),
        new Control("plant", "pump", "run1", control(false))));
    batch.apply(rows);
    assertSame(parent, rows.get(0));

    var next = parent("run1", "v2", List.of(Action.STOP));
    batch = observations.batch(viewer);
    batch.include(id("pump"), next, "4", "p");
    when(mapper.controls(anyList())).thenReturn(List.of(new Control("plant", "pump", "run1", stop)));
    rows = new ArrayList<>(List.of(next));
    batch.apply(rows);
    assertSame(next, rows.get(0));
  }

  @Test void noManagedGrantOrOtherPrincipalCannotReadControl() {
    for (var user : List.of(new Viewer("else", "org", "plant", "operator", "service", Long.MAX_VALUE),
        new Viewer("tenant", "other", "plant", "operator", "service", Long.MAX_VALUE),
        new Viewer("tenant", "org", "next", "operator", "service", Long.MAX_VALUE),
        new Viewer("tenant", "org", "plant", "operator", "other", Long.MAX_VALUE),
        new Viewer("tenant", "org", "plant", "other", "service", Long.MAX_VALUE))) {
      var batch = observations.batch(user);
      batch.include(id("pump"), parent("run1", "v1", List.of()), "4", "p");
      batch.apply(new ArrayList<>());
    }
    verifyNoInteractions(mapper);
  }

  @Test void grantRemovedDuringReadHidesDecision() {
    var batch = observations.batch(viewer);
    var parent = parent("run1", "v1", List.of());
    batch.include(id("pump"), parent, "4", "p");
    var rows = new ArrayList<>(List.of(parent));
    when(mapper.controls(anyList())).thenAnswer(call -> {
      grants[0] = policy("other");
      return List.of(new Control("plant", "pump", "run1", control(true)));
    });
    batch.apply(rows);
    assertSame(parent, rows.get(0));
  }
}
