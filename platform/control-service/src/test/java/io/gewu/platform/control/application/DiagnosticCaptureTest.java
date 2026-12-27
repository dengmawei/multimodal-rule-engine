package io.gewu.platform.control.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.control.application.DiagnosticCapture.*;
import io.gewu.platform.control.application.PointRunObservations.Scope;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.plan.SamplingTrial;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

class DiagnosticCaptureTest {
  private final Scope scope = new Scope("tenant", "org", "plant", "control");
  private final SampleObservation.Viewer viewer = new SampleObservation.Viewer(
      "tenant", "org", "plant", "user", "control", Long.MAX_VALUE);
  private final Target target = new Target("op", "graph", "op", "V1", "1", "group", "node", "event");
  private final AtomicLong time = new AtomicLong();
  private final AtomicBoolean revoked = new AtomicBoolean();
  private final DiagnosticCapture service = new DiagnosticCapture((token, space) ->
      new SampleResultPolicy.Reader("tenant", "org", space, "user", "control", revoked.get() ? 1 : Long.MAX_VALUE),
      SampleResultPolicy.parse("entityKey,eventTime,payload.inlet"), time::get);

  private Sample sample(int n) {
    return new Sample(Integer.toString(n), new SamplingTrial.Row("in", "P101", n, Map.of("inlet", 1d)));
  }

  private Reply poll(String id, int n) {
    return service.poll("token", viewer, scope, new Request(target, id, false), () -> sample(n));
  }

  @Test void repeatedPositionsAndConcurrentStartsDoNotIncreaseBudget() {
    var id = poll(null, 1).windowId();
    assertEquals(429, assertThrows(RunStartException.class, () -> poll(null, 2)).status());
    assertNull(poll(id, 1).sample());
    for (int i = 2; i < 8; i++) assertEquals("ACTIVE", poll(id, i).reason());
    assertEquals(new Reply(id, "LIMIT", sample(8)), poll(id, 8));
    assertNull(poll(id, 9).sample());
    assertNotEquals(id, poll(null, 1).windowId());
  }

  @Test void slowReadAtDeadlineAndLateRevocationDiscardValues() {
    var request = new Request(target, null, false);
    var expired = service.poll("token", viewer, scope, request, () -> {
      time.set(15_000_000_000L);
      return sample(1);
    });
    assertEquals("EXPIRED", expired.reason());
    assertNull(expired.sample());
    var denied = service.poll("token", viewer, scope, request, () -> {
      revoked.set(true);
      return sample(1);
    });
    assertEquals("REVOKED", denied.reason());
    assertNull(denied.sample());
    assertEquals("REVOKED", service.poll("token", viewer, scope, request, () -> fail("read denied")).reason());
  }

  @Test void lostObservationPermissionEndsSessionEvenIfLaterRestored() {
    var sampling = mock(SamplingLifecycle.class);
    when(sampling.capture(scope, target)).thenReturn(sample(1), sample(2));
    var denied = new AtomicBoolean();
    var runs = new PointRunObservations((bearer, space) -> {
      if (denied.get()) throw new RunStartException("SCOPE_DENIED", 403);
      return viewer;
    }, null, sampling, service);
    var first = runs.capture("token", "plant", new Request(target, null, false));
    assertEquals(sample(1), first.sample());
    var next = new Request(target, first.windowId(), false);
    assertEquals(404, assertThrows(RunStartException.class, () -> runs.capture("other", "plant", next)).status());

    denied.set(true);
    assertEquals(403, assertThrows(RunStartException.class, () -> runs.capture("token", "plant", next)).status());
    denied.set(false);
    var expired = runs.capture("token", "plant", next);
    assertEquals("EXPIRED", expired.reason());
    assertNull(expired.sample());
    verify(sampling, times(1)).capture(scope, target);
  }

  @Test void expiryAndRevocationStopBeforeAnotherReadAndNeverResume() {
    var request = new Request(target, poll(null, 1).windowId(), false);
    time.set(15_000_000_000L);
    assertEquals("EXPIRED", service.poll("token", viewer, scope, request, () -> fail("expired read")).reason());

    var next = new Request(target, poll(null, 1).windowId(), false);
    revoked.set(true);
    assertEquals("REVOKED", service.poll("token", viewer, scope, next, () -> fail("revoked read")).reason());
    revoked.set(false);
    assertEquals("EXPIRED", service.poll("token", viewer, scope, next, () -> fail("resumed read")).reason());
  }

  @Test void stopDuringReadDropsLateResultAndReleasesSlot() {
    var id = poll(null, 1).windowId();
    var reply = service.poll("token", viewer, scope, new Request(target, id, false), () -> {
      var stop = service.poll("token", viewer, scope, new Request(target, id, true), () -> fail("unexpected read"));
      assertEquals("STOPPED", stop.reason());
      return sample(2);
    });
    assertEquals(new Reply(id, "STOPPED", null), reply);
    assertEquals("ACTIVE", poll(null, 1).reason());
  }

  @Test void cannotBorrowAnotherWindowOrReturnUnlistedRoles() {
    var id = poll(null, 1).windowId();
    var other = new Target("op", "graph", "op", "V1", "2", "group", "node", "event");
    assertThrows(RunStartException.class, () -> service.poll("token", viewer, scope,
        new Request(other, id, false), () -> fail("wrong epoch")));
    assertEquals("STOPPED", service.poll("token", viewer, scope, new Request(target, id, true),
        () -> fail("stop never reads")).reason());
    assertNull(poll(id, 2).sample());
    var denied = service.poll("token", viewer, scope, new Request(target, null, false),
        () -> new Sample("1", new SamplingTrial.Row("in", "P101", 1, Map.of("outlet", 1d))));
    assertEquals("REVOKED", denied.reason());
    assertNull(denied.sample());
  }
}
