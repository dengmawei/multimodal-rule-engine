package io.gewu.platform.control.application;

import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static io.gewu.platform.control.domain.TransferChecks.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.control.domain.TransferChecks;
import java.util.*;
import org.junit.jupiter.api.*;

class ManagedRunLifecycleTest extends ManagedRunSample {
  ManagedRunLifecycleTest() throws Exception { super(); }

  private Prepared prepare(Command cmd, State state) {
    var e = evidence(cmd, state);
    return new Prepared(Plan.freeze(scope, cmd.version(), e.compiled(), sdk, codec, e.calendars()),
        e.reservation(), e.cuts(), e.restored(), e.restoreBytes());
  }

  private State apply(State state, Command cmd) {
    var decision = decide(actor, state, cmd, cmd.operation() == REVOKE ? null : prepare(cmd, state));
    assertEquals(decision, read(write(decision).getBytes(UTF_8), Decision.class));
    return decision.state();
  }

  private State start(int count) {
    return apply(State.empty(), cmd("start", 0, START, "v1", count));
  }

  private void refused(String reason, Runnable call) {
    assertEquals(reason, assertThrows(Refused.class, call::run).getMessage());
  }

  @Test void wholePartitionWithActiveWorkMovesWithoutChangingOtherGrants() {
    var before = start(2);
    alarm = window = delivery = true;
    var after = apply(before, cmd("move", 1, MOVE, "v1", 2));
    var grant = after.grants().get(0);
    assertEquals(second, grant.worker());
    assertEquals(2, grant.epoch());
    assertEquals(Set.of(id("A1")), grant.origin().alarms());
    assertEquals(Set.of(id("W1")), grant.origin().windows());
    assertEquals(digest("attempt1"), grant.origin().delivery());
    assertTrue(grant.origin().pendingDelivery());
    assertEquals(before.grants().get(1), after.grants().get(1));
    assertEquals(16, after.grants().stream().mapToInt(g -> g.origin().cells().size()).sum());
  }

  @Test void oldVersionRetainsResponsibilityUntilNaturalClosure() {
    var before = start(1);
    var change = cmd("switch", 1, SWITCH, "v2", 2);
    alarm = window = delivery = true;
    refused("OLD_VERSION_OWNS_ALARM", () -> apply(before, change));
    alarm = false;
    refused("OLD_VERSION_OWNS_WINDOW", () -> apply(before, change));
    window = false;
    refused("PREDECESSOR_OUTSTANDING", () -> apply(before, change));
    delivery = false;

    var after = apply(before, change);
    assertEquals(2, after.grants().size());
    assertEquals(16, after.grants().stream().mapToInt(g -> g.origin().cells().size()).sum());
    assertEquals(List.of(7L), after.grants().stream().flatMap(g -> g.origin().actions().stream())
        .map(a -> a.generation()).toList());
    refused("ROLLBACK_PLAN_MISMATCH", () -> apply(after, cmd("bad", 2, ROLLBACK, "v3", 2)));
    var rollback = apply(after, cmd("rollback", 2, ROLLBACK, "v3", 1));
    assertEquals(3, rollback.grants().get(0).epoch());
    assertEquals(10L, rollback.grants().get(0).origin().positions().get("in"));
    assertEquals(id("v3"), rollback.plan().version());
  }

  @Test void startupRejectsOmittedCalendarEvidenceBeforeGrantingWrites() {
    var version = cmd("start", 0, START, "v1", 1).version();
    var compiled = plans.get(1);
    refused("CALENDAR_BRANCH_MISSING", () -> Plan.freeze(scope, version, compiled, sdk, codec, List.of()));
    var branch = branches.get(0);
    var wrong = new Branch(node, digest("other"), branch.calendar(), branch.views());
    refused("CALENDAR_BINDING_MISMATCH", () -> Plan.freeze(scope, version, compiled, sdk, codec, List.of(wrong)));
    assertEquals(branches, Plan.freeze(scope, version, compiled, sdk, codec, branches).calendars());
  }

  @Test void calendarMustRespectAllViewsIncludingNaturalDay() {
    var old = start(1);
    var branch = branches.get(0);
    branches = List.of(new Branch(node, branch.resource(), branch.calendar(), Set.of(View.NATURAL_DAY)));
    refused("NO_COMMON_BOUNDARY/meter/NATURAL_DAY",
        () -> apply(old, cmd("switch", 1, SWITCH, "v2", 2)));
    branches = List.of();
    refused("CALENDAR_BRANCH_MISSING", () -> apply(old, cmd("miss", 1, SWITCH, "v2", 1)));
  }

  @Test void unresolvedOriginalStopsTransferAndRevocationNeedsNoCandidate() {
    var state = start(1);
    alarm = window = unknown = true;
    refused("QUERY_ORIGINAL_COMMIT", () -> apply(state, cmd("move", 1, MOVE, "v1", 1)));
    var stop = apply(state, cmd("stop", 1, REVOKE, null, 0));
    assertTrue(stop.interrupted());
    assertEquals(state.grants(), stop.grants());
    refused("RUN_INTERRUPTED", () -> apply(stop, cmd("retry", 2, MOVE, "v1", 1)));
  }

  @Test void emergencyStopRetainsActiveEpisodeAndNeverCreatesRecovery() throws Exception {
    var state = start(1);
    alarm = true;
    var move = cmd("move", 1, MOVE, "v1", 1);
    var p = prepare(move, state);
    var image = p.restored().get(p0);
    var events = java.nio.file.Files.readAllLines(java.nio.file.Path.of(
        "../operator-examples/sustained-alarm/package/events.csv"));
    var trigger = events.get(1).split(",");
    var recovery = events.get(2).split(",");
    assertEquals("TRIGGERED", trigger[0]);
    assertEquals("RECOVERED", recovery[0]);
    assertEquals(trigger[6], recovery[6]);
    var active = new Image(image.head(), image.positions(), image.format(), image.checkpoint(), image.inbox(),
        image.delivery(), image.cells(), image.actions(), Set.of(id(trigger[6])), Set.of(), true, false);
    var old = p.sources().get(p0);
    var cut = new Cut(old.owner(), old.authority(), active, null);
    var moved = decide(actor, state, move,
        new Prepared(p.plan(), p.reservation(), Map.of(p0, cut), Map.of(p0, active), p.restoreBytes()));
    var stop = apply(moved.state(), cmd("stop", 2, REVOKE, null, 0));
    assertEquals(active, stop.grants().get(0).origin());
    assertFalse(write(stop).contains(recovery[7]));
  }

  @Test void conversionRequiresCompatibleStateAndAnUnambiguousChannelFrontier() {
    var state = start(2);
    var change = cmd("switch", 1, SWITCH, "v2", 1);
    var prepared = prepare(change, state);
    var plan = prepared.plan();
    var changed = new Plan(plan.version(), plan.fingerprint(), sdk, codec, digest("new schema"),
        plan.packages(), plan.slices(), plan.calendars());
    refused("INCOMPATIBLE_STATE_FORMAT", () -> decide(actor, state, change, new Prepared(changed,
        prepared.reservation(), prepared.sources(), prepared.restored(), prepared.restoreBytes())));
    var images = prepared.sources().values().stream().map(Cut::image).toList();
    var seed = repartition(plan, images).get(p0);
    assertEquals(2, seed.originals().size());
    assertEquals(16, seed.cells().size());
    var i = images.get(0);
    var lag = new Image(i.head(), Map.of("in", 9L), codec, i.checkpoint(), i.inbox(), i.delivery(),
        i.cells(), i.actions(), Set.of(), Set.of(), false, false);
    refused("INPUT_FRONTIER_CONFLICT", () -> repartition(plan, List.of(lag, images.get(1))));
  }

  @Test void confirmationPackageCapacityAndLayoutAreIndependentGates() {
    var state = start(1);
    var move = cmd("move", 1, MOVE, "v1", 1);
    refused("OPERATOR_CONFIRMATION_REQUIRED", () -> apply(state, new Command(scope, move.request(), 1,
        MOVE, move.version(), move.fingerprint(), second, p0, null, false)));
    refused("MOVE_CHANGES_PLAN", () -> apply(state, cmd("move", 1, MOVE, "v1", 2)));
    var p = prepare(move, state);
    var wrong = new Reservation(second, move.fingerprint(), Map.of("meter", digest("other")), 1, 1024, 32, 4096);
    refused("EXACT_PACKAGE_MISMATCH", () -> decide(actor, state, move,
        new Prepared(p.plan(), wrong, p.sources(), p.restored(), p.restoreBytes())));
    slots = 0;
    refused("RUN_CAPACITY_EXCEEDED", () -> apply(state, move));
  }

  @Test void rejectsPartialRestoreWrongTimerAndSemanticOrPositionChanges() {
    var state = start(2);
    var change = cmd("switch", 1, SWITCH, "v2", 1);
    var p = prepare(change, state);
    var image = p.restored().get(p0);
    for (var reason : List.of("INCOMPLETE_PARTITION", "CONVERTED_STATE_MISMATCH",
        "CONVERTED_TIMER_MISMATCH", "CONVERTED_PROGRESS_MISMATCH")) {
      var cells = new ArrayList<>(image.cells());
      if (reason.equals("INCOMPLETE_PARTITION")) cells.remove(0);
      if (reason.equals("CONVERTED_STATE_MISMATCH")) cells.set(0, new Cell(cells.get(0).key(), digest("other")));
      var changed = new Image(image.head(), reason.equals("CONVERTED_PROGRESS_MISMATCH")
          ? Map.of("in", 9L) : image.positions(), codec, image.checkpoint(), image.inbox(), image.delivery(),
          cells, reason.equals("CONVERTED_TIMER_MISMATCH") ? List.of() : image.actions(),
          Set.of(), Set.of(), false, false);
      refused(reason, () -> TransferChecks.decide(actor, state, change,
          new Prepared(p.plan(), p.reservation(), p.sources(), Map.of(p0, changed), p.restoreBytes())));
    }
  }
}
