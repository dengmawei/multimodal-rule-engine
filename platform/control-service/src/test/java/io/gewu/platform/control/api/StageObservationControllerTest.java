package io.gewu.platform.control.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.StageProgress.*;
import io.gewu.platform.json.WorkbenchJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.SamplingTrial;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StageObservationControllerTest {
  private static final String TOKEN = "Bearer " + "a".repeat(36);
  private static final String BASE = "/api/control/spaces/demo/runs";
  private static final String EVENT = "/run-1/events/t5/windows/0/COMPLETE";
  private static final String ATTEMPT = "/run-1/targets/B/bindings/2/effects/effect-B/attempts/B-1";
  private final WorkbenchJsonCodec codec = new WorkbenchJsonCodec();
  private final PointRunObservations.Scope scope = new PointRunObservations.Scope("tenant", "org", "demo", "service");
  private final StageObservations.Archive archive = mock(StageObservations.Archive.class);
  private boolean revoked;
  private String tenant = "tenant";
  private String actor = "reader";
  private final DiagnosticCapture capture = new DiagnosticCapture((token, space) ->
      new SampleResultPolicy.Reader("tenant", "org", space, "reader", "service", revoked ? 1 : Long.MAX_VALUE),
      SampleResultPolicy.parse("entityKey,eventTime,payload.temperature,payload.mean"), System::nanoTime);
  private final PointRunObservations runs = new PointRunObservations((token, space) ->
      new Viewer(tenant, "org", space, actor, "service", Long.MAX_VALUE), null, null, capture);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new StageObservationController(runs),
      new PointRunObservationController(runs)).build();
  private final WorkbenchObservation original = (WorkbenchObservation) fixture("diagnostic");
  private final StageObservations.Registration host = runs.stages().track(scope, original.context().graph(),
      "run-1", "v1", Set.of("temperature", "mean"), archive);

  private Object fixture(String name) {
    try {
      return codec.read(Files.readString(Path.of("../contract-json/src/test/resources/workbench/v2/" + name + ".json"))).data();
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  private WorkbenchJsonCodec.Message message(String path, int code) throws Exception {
    var response = mvc.perform(get(BASE + path).header("Authorization", TOKEN))
        .andExpect(status().is(code)).andExpect(header().string("Cache-Control", "no-store"))
        .andReturn().getResponse();
    return codec.read(response.getContentAsString(StandardCharsets.UTF_8));
  }

  private static StageProgress progress(Window window) {
    var ctx = window.context();
    var stream = new DataStreamContract.StreamRef(new Identity("demo"), new Identity("source-1"),
        new Identity("temperature"), new Revision("8"), new Revision("3"));
    var branch = new IngressBranch(stream, new Identity("strict"), new Identity("U01"), RuntimeWindow.Policy.STRICT,
        RuntimeWindow.ProgressSource.VERIFIED_MARKER, 0, 15000, List.of("D1", "D2").stream().map(device ->
        new IngressBranch.Input(new IngressBranch.Lane(0, new Identity(device)), List.of(new Identity("T")))).toList());
    var source = Source.from(branch, List.of(new Lane(0, "D1", 13, 9000L, 10000L, false, false),
        new Lane(0, "D2", 13, 1L, null, false, true)), new Lag(54, null, 200L));
    var compute = new Compute("demo", ctx.runId(), "v1", "temperature", "p0", "8", 42, null,
        new Lag(6446, 65536L, 1340L), 100L, 200L, 300L);
    var backup = new Backup(new BackupObservation(new BackupObservation.Query("worker", "demo", "source-1"),
        BackupObservation.State.RETRYING, 9000, 8000L), new Lag(5, 500L, 50L));

    return new StageProgress(window, source, compute, new Timers(2, 1, 10000L, 15000L),
        new Projection(41L, 40L, 41L), List.of(new Destination("A", "1", new Lag(0, 0L, null), 0, 0, 5000),
            new Destination("B", "2", new Lag(490, 49000L, 3500L), 1, 1, 4510)), backup);
  }

  @Test void scopedProgressPreservesIndependentQueueUnitsAndNeverReadsSamples() throws Exception {
    var point = progress(Window.of(original));
    host.record(point);
    host.record(point);
    mvc.perform(get(BASE + "/run-1/progress").header("Authorization", TOKEN))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].progress.source.lag.items").value(54))
        .andExpect(jsonPath("$.items[0].progress.compute.queue.items").value(6446))
        .andExpect(jsonPath("$.items[0].progress.timers.due").value(1))
        .andExpect(jsonPath("$.items[0].progress.projection.applied").value(41))
        .andExpect(jsonPath("$.items[0].progress.targets[0].confirmed").value(5000))
        .andExpect(jsonPath("$.items[0].progress.targets[1].unknown").value(1))
        .andExpect(jsonPath("$.items[0].progress.backup.observation.state").value("RETRYING"))
        .andExpect(jsonPath("$.items[0].progress.window.samples").doesNotExist());
    assertEquals(Set.of(Signal.SOURCE_LAG, Signal.COMPUTE_LAG, Signal.TIMER_DUE, Signal.PROJECTION_LAG,
        Signal.UNSCANNED, Signal.DELIVERY_LAG, Signal.DELIVERY_UNKNOWN, Signal.BACKUP_LAG), point.signals());
    assertEquals(original.context(), ((Home) message("/alerts", 200).data()).context());
    for (var suffix : List.of("?limit=0", "?limit=17", "?after=1&after=2", "?role=admin"))
      mvc.perform(get(BASE + "/run-1/progress" + suffix).header("Authorization", TOKEN)).andExpect(status().isBadRequest());
    mvc.perform(get(BASE + "/run-1/progress")).andExpect(status().isUnauthorized());
    tenant = "other";
    mvc.perform(get(BASE + "/run-1/progress").header("Authorization", TOKEN)).andExpect(status().isNotFound());
    verifyNoInteractions(archive);
  }

  @Test void originalTimeAndAttemptArePinnedAcrossConvergence() throws Exception {
    var earlier = (WorkbenchObservation) fixture("complete-12");
    host.record(progress(Window.of(earlier)));
    host.record(progress(Window.of(original)));
    when(archive.window(earlier.context(), Branch.COMPLETE)).thenReturn(earlier);
    when(archive.window(original.context(), Branch.COMPLETE)).thenReturn(original);

    mvc.perform(get(BASE + EVENT).header("Authorization", TOKEN)).andExpect(status().isConflict());
    assertEquals(earlier, message(EVENT + "/at/12000", 200).data());
    assertEquals(original, message(EVENT + "/at/13000", 200).data());
    var confirmed = (Target) fixture("attempt-confirmed");
    when(archive.attempt(confirmed.original())).thenReturn(confirmed);
    assertEquals(confirmed, message(ATTEMPT, 200).data());
    assertEquals(original, message(EVENT + "/at/13000", 200).data());
    for (var path : List.of(ATTEMPT.replace("B-1", "B-2"), ATTEMPT.replace("/2/", "/3/"), EVENT + "/at/14000"))
      mvc.perform(get(BASE + path).header("Authorization", TOKEN)).andExpect(status().isNotFound());
    verify(archive, times(1)).attempt(confirmed.original());
    when(archive.attempt(confirmed.original())).thenReturn(original.targets().get(0));
    mvc.perform(get(BASE + ATTEMPT).header("Authorization", TOKEN)).andExpect(status().isServiceUnavailable());
  }

  @Test void failedReauthorizationAndHostReplacementDropSlowReplies() throws Exception {
    host.record(progress(Window.of(original)));
    when(archive.window(any(), any())).thenAnswer(call -> {
      revoked = true;
      return original;
    });
    var error = new Problem(Code.ACCESS_DENIED, "无权访问，请重新申请权限。", null, "REQUEST_ACCESS", null);
    assertEquals(error, message(EVENT, 403).data());
    assertEquals(error, message(EVENT, 403).data());
    verify(archive).window(original.context(), Branch.COMPLETE);
    revoked = false;

    when(archive.attempt(any())).thenAnswer(call -> {
      actor = "other";
      return fixture("attempt-confirmed");
    });
    assertEquals(error, message(ATTEMPT, 403).data());
    actor = "reader";
    doAnswer(call -> {
      host.close();
      runs.stages().track(scope, original.context().graph(), "run-1", "v1", Set.of("temperature"), archive);
      return original;
    }).when(archive).window(any(), any());
    mvc.perform(get(BASE + EVENT).header("Authorization", TOKEN)).andExpect(status().isNotFound());
    assertThrows(RunStartException.class, () -> host.record(progress(Window.of(original))));
  }

  @Test void aLateUnknownCannotReopenAConfirmedAttemptOrHideAnotherObject() throws Exception {
    var ctx = original.context();
    var confirmed = (Target) fixture("attempt-confirmed");
    var later = new Context(ctx.graph(), ctx.runId(), ctx.objectId(), ctx.sourceId(), ctx.nodeId(),
        ctx.eventId(), 0, 10000, 14000);
    var resolved = new Window(later, Branch.COMPLETE, State.FINAL, null, 10000L, Commit.COMMITTED,
        List.of(original.targets().get(0), confirmed));
    // 新截面计算也已排空。仅确认 B 不会清空原有的 6446 条计算积压。
    var compute = new Compute("demo", ctx.runId(), "v1", "temperature", "p0", "8", 42, null,
        new Lag(0, 0L, null), 100L, 200L, 300L);
    host.record(new StageProgress(resolved, null, compute, null, null, List.of(), null));
    host.record(progress(Window.of(original)));
    assertEquals(confirmed, message(ATTEMPT, 200).data());
    mvc.perform(get(BASE + "/alerts").header("Authorization", TOKEN)).andExpect(status().isNotFound());

    var other = new Context(ctx.graph(), ctx.runId(), "U02", ctx.sourceId(), ctx.nodeId(),
        "another-event", 0, 10000, 13500);
    host.record(new StageProgress(new Window(other, Branch.COMPLETE, State.WAITING, null, null,
        Commit.NOT_OBSERVED, List.of()), null, compute, null, null, List.of(), null));
    assertEquals(other, ((Home) message("/alerts", 200).data()).context());
    verifyNoInteractions(archive);
  }

  @Test void missingFieldAuthorizationOrWrongOriginalCannotExposeValues() throws Exception {
    host.record(progress(Window.of(original)));
    when(archive.window(any(), any())).thenReturn((WorkbenchObservation) fixture("complete-12"));
    mvc.perform(get(BASE + EVENT).header("Authorization", TOKEN)).andExpect(status().isNotFound());
    host.close();
    var denied = runs.stages().track(scope, original.context().graph(), "run-1", "v1", Set.of("secret"), archive);
    denied.record(progress(Window.of(original)));
    assertEquals("error", message(EVENT, 403).kind());
    verify(archive, times(1)).window(any(), any());
  }

  @Test void boundedPagesExposeEvictionAndKeepOriginalSequence() {
    var ctx = original.context();
    for (int i = 1; i <= 130; i++) {
      var context = new Context(ctx.graph(), ctx.runId(), ctx.objectId(), ctx.sourceId(), ctx.nodeId(),
          "event-" + i, 0, 10000, 13000 + i);
      host.record(progress(new Window(context, Branch.COMPLETE, State.WAITING, null, null, Commit.NOT_OBSERVED, List.of())));
    }

    var first = runs.stages().progress(TOKEN, "demo", "run-1", 0, 2);
    assertTrue(first.truncated());
    assertTrue(first.hasMore());
    assertEquals("4", first.nextAfter());
    var last = runs.stages().progress(TOKEN, "demo", "run-1", 128, 2);
    assertFalse(last.hasMore());
    assertFalse(last.truncated());
    assertEquals("event-130", last.items().get(1).progress().window().context().eventId());
  }

  @Test void onlyExplicitCaptureReadsOneAuthorizedEventAndCloseFencesTheWindow() throws Exception {
    host.close();
    var sampler = mock(StageObservations.Sampler.class);
    var live = runs.stages().track(scope, original.context().graph(), "run-1", "v1",
        Set.of("temperature"), archive, sampler);
    var window = Window.of(original);
    live.record(progress(window));
    var row = new SamplingTrial.Row("input", "D1", 5000, Map.of("temperature", 20d));
    when(sampler.sample(window)).thenReturn(new StageObservations.Captured(window,
        new DiagnosticCapture.Sample("42", row)));
    var target = new DiagnosticCapture.Target("run-1", "temperature", "run-1", "v1", "8", "U01", "window", "t5");
    mvc.perform(get(BASE + "/run-1/progress").header("Authorization", TOKEN)).andExpect(status().isOk());
    var wrong = new DiagnosticCapture.Target("run-1", "temperature", "run-1", "v1", "7", "U01", "window", "t5");
    assertEquals("CHANGED", runs.capture(TOKEN, "demo", new DiagnosticCapture.Request(wrong, null, false)).reason());
    verifyNoInteractions(sampler);

    var body = WorkerPreparationCodec.write(new DiagnosticCapture.Request(target, null, false));
    var bytes = mvc.perform(post(BASE + "/run-1/captures").contentType("application/json")
        .content(body).header("Authorization", TOKEN)).andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsByteArray();
    var reply = WorkerPreparationCodec.read(bytes, DiagnosticCapture.Reply.class);
    assertEquals(row, reply.sample().row());
    live.close();
    var next = new DiagnosticCapture.Request(target, reply.windowId(), false);
    assertEquals("EXPIRED", runs.capture(TOKEN, "demo", next).reason());
    verify(sampler).sample(window);
  }
}
