package io.gewu.platform.control.application;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.RunDiagnostics.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class SamplingObservationTest {
  private final PackageDigest digest = PackageDigest.ofBytes(new byte[]{1});
  private final Partition key = new Partition(id("plant"), id("scope"), id("V3"), id("stage"), id("p"));
  private final Permit permit = new Permit(key, 1, id("grant"));
  private final SamplingPlan.Node selected = new SamplingPlan.Node("mean", "stage", null, null, List.of(),
      null, null, List.of(), List.of(), 0, 0, List.of(),
      List.of(new SamplingPlan.Access("B", digest.value(), "http", "1")));
  private final Set<String> assets = new TreeSet<>();

  private static Identity id(String value) { return new Identity(value); }

  private Map<String,Object> project(State first, Long next, long now, List<ResultDelivery.Progress> deliveries) {
    var members = new ArrayList<Member>();
    for (int i = 61; i <= 100; i++) {
      String asset = "P" + i;
      assets.add(asset);
      if (i != 61 || first != State.MISSING)
        members.add(new Member(asset, i == 61 ? first : State.VALID, null,
            i == 61 && first == State.INVALIDATED ? "UPSTREAM" : null));
    }
    var frame = new Frame(permit, new Boundary(key, 1, 1, digest), "GB20", "event", "mean",
        1000, 5000, members, next, deliveries, true);
    return SamplingObservation.assemble(Map.of(), frame, now, false, assets, selected,
        new SamplingPlan.Description(List.of(selected), List.of()), Map.of("mean", "集合统计"));
  }

  @Test void expiryInvalidationAndRecoveryKeepFortyMembers() {
    for (var state : List.of(State.VALID, State.EXPIRED, State.INVALIDATED, State.MISSING, State.RECOVERED)) {
      var row = project(state, null, 2000, List.of());
      assertEquals(40, row.get("expectedMembers"));
      assertEquals(40, ((List<?>) row.get("members")).size());
      var count = ((List<?>) row.get("members")).stream().map(Member.class::cast)
          .filter(m -> m.state() == State.VALID || m.state() == State.RECOVERED).count();
      assertEquals(state == State.VALID || state == State.RECOVERED ? 40 : 39, count);
      assertEquals(count == 40 ? "NORMAL" : "WAITING", row.get("calculation"));
      assertFalse(row.toString().contains("captureAvailable"));
    }
  }

  @Test void periodHasNoAttemptAndUnknownHasTheOriginalOne() {
    var period = project(State.VALID, 3000L, 2000, List.of());
    assertTrue(period.get("nodes").toString().contains("WAITING_PERIOD"));
    assertEquals("NONE", period.get("delivery"));
    assertEquals(true, project(State.VALID, 3000L, 3000, List.of()).get("eventExpired"));
    assertEquals("STALE", project(State.VALID, null, 5000, List.of()).get("calculation"));
    var trigger = new ResultDelivery.Trigger(id("in"), 1, 0, id("mean"), id("GB20"));
    var result = new ResultDelivery.Result(key.spaceId(), key.runScope(), id("mean"), trigger, id("out"), 0);
    var delivery = new ResultDelivery(result, new ResultDelivery.Target(id("B"), new Revision("1")), digest);
    var progress = new ResultDelivery.Progress(delivery, 1, ResultDelivery.State.UNKNOWN, null);
    var row = project(State.VALID, null, 3000, List.of(progress));
    assertEquals("UNKNOWN", row.get("cause"));
    assertTrue(row.get("deliveries").toString().contains(progress.attempt().attemptId().value()));
  }
}
