package io.gewu.platform.control.api;

import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.plan.SampleRound;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;

/** 时间业务数据和有序控制记录使用同一接管入口，持续来源按原分段查询与重放。 */
@RestController
@RequestMapping(path="/api/control/spaces/{space}/sample-starts/{requestId}/time-input", produces="application/json")
@ConditionalOnProperty(name={"gewu.run-start.enabled", "gewu.time-input.enabled"}, havingValue="true")
public final class TimeInputController {
  private final RunStartCoordinator coordinator;

  public TimeInputController(RunStartCoordinator coordinator) {
    this.coordinator = coordinator;
  }

  @PostMapping(consumes="application/json")
  public ResponseEntity<InputProgress.View> register(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    var registration = body(request, InputProgress.RegistrationRequest.class, 16_384);
    return reply(200, coordinator.registerTimeInput(bearer, space, RunStartController.identity(requestId), registration));
  }

  @GetMapping
  public ResponseEntity<InputProgress.View> view(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.readTimeInput(bearer, space, RunStartController.identity(requestId)));
  }

  @PostMapping(path="/records", consumes="application/json")
  public ResponseEntity<InputProgress.Receipt> admit(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    // 事件在信封中以 JSON 文本传入，转义可能放大请求，但事件原文仍受自身额度限制。
    var record = body(request, InputProgress.Request.class, 6 * SampleRound.MAX_EVENT_BYTES + 4_096);
    return reply(200, coordinator.admitTimeInput(bearer, space, RunStartController.identity(requestId), record));
  }

  @GetMapping("/records/{deliveryId}")
  public ResponseEntity<InputProgress.Receipt> receipt(@PathVariable String space, @PathVariable String requestId,
      @PathVariable String deliveryId, HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.readTimeInputReceipt(bearer, space, RunStartController.identity(requestId),
        RunStartController.identity(deliveryId)));
  }

  @GetMapping("/lanes/{laneId}/segments")
  public ResponseEntity<InputProgress.SegmentPage> segments(@PathVariable String space, @PathVariable String requestId,
      @PathVariable String laneId, HttpServletRequest request) throws IOException {
    var caller = RunStartController.pagedCaller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.timeSegments(caller.bearer(), space, RunStartController.identity(requestId),
        RunStartController.identity(laneId), caller.after(), caller.limit()));
  }

  @GetMapping("/lanes/{laneId}/segments/{segment}/records")
  public ResponseEntity<InputProgress.ReplayPage> replay(@PathVariable String space, @PathVariable String requestId,
      @PathVariable String laneId, @PathVariable long segment, HttpServletRequest request) throws IOException {
    var caller = RunStartController.pagedCaller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.replayTimeSegment(caller.bearer(), space, RunStartController.identity(requestId),
        RunStartController.identity(laneId), segment, caller.after(), caller.limit()));
  }

  @GetMapping("/execution/retention")
  public ResponseEntity<TimeExecution.Retention> retention(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.timeRetention(bearer, space, RunStartController.identity(requestId)));
  }

  @PostMapping(path="/execution/retention/compact", consumes="application/json")
  public ResponseEntity<TimeExecution.Compaction> compact(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    var compact = body(request, TimeExecution.CompactRequest.class, 4096);
    return reply(200, coordinator.compactTimeRetention(bearer, space, RunStartController.identity(requestId), compact));
  }

  @PostMapping("/execution/retention/outputs/release")
  public ResponseEntity<TimeExecution.Retention> releaseCaptures(@PathVariable String space,
      @PathVariable String requestId, HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.releaseTimeCaptures(bearer, space, RunStartController.identity(requestId)));
  }

  @PostMapping("/execution/activate")
  public ResponseEntity<Snapshot> activate(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.activateTime(bearer, space, RunStartController.identity(requestId)));
  }

  @PostMapping("/execution/next")
  public ResponseEntity<TimeExecution.Advance> next(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.advanceTime(bearer, space, RunStartController.identity(requestId)));
  }

  @PostMapping(path = "/execution/recoveries", consumes = "application/json")
  public ResponseEntity<io.gewu.platform.control.domain.TimeRecovery.Reply> beginRecovery(@PathVariable String space,
      @PathVariable String requestId, HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    var command = body(request, io.gewu.platform.control.domain.TimeRecovery.Request.class, 4096);
    return reply(200, coordinator.beginTimeRecovery(bearer, space, RunStartController.identity(requestId), command));
  }

  @GetMapping("/execution/recoveries/{recoveryId}")
  public ResponseEntity<io.gewu.platform.control.domain.TimeRecovery.Reply> readRecovery(@PathVariable String space,
      @PathVariable String requestId, @PathVariable String recoveryId, HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.readTimeRecovery(bearer, space, RunStartController.identity(requestId),
        RunStartController.identity(recoveryId)));
  }

  @PostMapping("/execution/recoveries/{recoveryId}/advance")
  public ResponseEntity<io.gewu.platform.control.domain.TimeRecovery.Reply> advanceRecovery(@PathVariable String space,
      @PathVariable String requestId, @PathVariable String recoveryId, HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.advanceTimeRecovery(bearer, space, RunStartController.identity(requestId),
        RunStartController.identity(recoveryId)));
  }

  public record PauseRequest(long expectedGateRevision, String runSpecFingerprint) {
    public PauseRequest {
      new io.gewu.platform.contracts.PackageDigest(runSpecFingerprint);
      if (expectedGateRevision < 1) throw new IllegalArgumentException("TIME_PAUSE_REVISION_INVALID");
    }
  }

  @PostMapping(path = "/execution/pause", consumes = "application/json")
  public ResponseEntity<Snapshot> pause(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    return pauseOrResume(space, requestId, request, true);
  }

  @PostMapping(path = "/execution/resume", consumes = "application/json")
  public ResponseEntity<Snapshot> resume(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    return pauseOrResume(space, requestId, request, false);
  }

  private ResponseEntity<Snapshot> pauseOrResume(String space, String requestId, HttpServletRequest request, boolean pause)
      throws IOException {
    var bearer = RunStartController.caller(space, request);
    var command = body(request, PauseRequest.class, 4096);
    return reply(200, coordinator.changeTimePause(bearer, space, RunStartController.identity(requestId),
        command.expectedGateRevision(), command.runSpecFingerprint(), pause));
  }

  @PostMapping(path = "/execution/stop", consumes = "application/json")
  public ResponseEntity<?> stopTime(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    var command = body(request, PauseRequest.class, 4096);
    var row = coordinator.stopTime(bearer, space, RunStartController.identity(requestId),
        command.expectedGateRevision(), command.runSpecFingerprint());
    return reply(200, exitStatus(row));
  }

  @PostMapping(path = "/execution/confirm", consumes = "application/json")
  public ResponseEntity<TimeExecution.Receipt> confirm(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    var confirmation = body(request, TimeExecution.Confirmation.class, 16_384);
    return reply(200, coordinator.confirmTime(bearer, space, RunStartController.identity(requestId), confirmation));
  }

  @PostMapping(path = "/execution/capture", consumes = "application/json")
  public ResponseEntity<TimeExecution.CaptureReceipt> capture(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    var confirmation = body(request, TimeExecution.Confirmation.class, 16_384);
    return reply(200, coordinator.captureTime(bearer, space, RunStartController.identity(requestId), confirmation));
  }

  @PostMapping("/execution/finish")
  public ResponseEntity<?> finish(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    var row = coordinator.finishTime(bearer, space, RunStartController.identity(requestId));
    return reply(200, exitStatus(row));
  }

  static Map<String, Object> exitStatus(io.gewu.platform.control.domain.RunStart.Row row) {
    var status = new java.util.LinkedHashMap<String, Object>();
    status.put("runId", row.runId());
    status.put("runScope", row.runScope());
    status.put("phase", row.phase());
    if (row.reason() != null) status.put("reason", row.reason());
    return status;
  }

  @GetMapping("/execution/results/{limit}")
  public ResponseEntity<TimeExecution.Results> results(@PathVariable String space, @PathVariable String requestId,
      @PathVariable int limit, HttpServletRequest request) throws IOException {
    String bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.readTimeResults(bearer, space, RunStartController.identity(requestId), limit));
  }

  static <T> T body(HttpServletRequest request, Class<T> type, int limit) throws IOException {
    var body = request.getInputStream().readNBytes(limit + 1);
    if (body.length > limit) throw new RunStartException("TIME_INPUT_REQUEST_LIMIT", 413);
    try {
      var value = ControlJson.read(body, type);
      if (value == null) throw new IllegalArgumentException("missing input");
      return value;
    } catch (JacksonException | IllegalArgumentException invalid) {
      throw new RunStartException("INVALID_TIME_INPUT_REQUEST", 400);
    }
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, String>> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    UnknownControlResult.log("TIME_INPUT_RESULT_UNKNOWN", failure);
    return reply(503, Map.of("code", "TIME_INPUT_RESULT_UNKNOWN"));
  }

  static <T> ResponseEntity<T> reply(int status, T value) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(value);
  }
}
