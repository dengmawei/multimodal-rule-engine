package io.gewu.platform.control.api;

import io.gewu.platform.control.application.PointRunObservations;
import io.gewu.platform.control.application.StageObservations;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.WorkbenchJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.Code;
import io.gewu.platform.json.WorkbenchMessages.Problem;
import io.gewu.platform.json.WorkbenchObservation.AttemptRef;
import io.gewu.platform.json.WorkbenchObservation.Branch;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static io.gewu.platform.control.api.RunStartController.*;

/** 组织范围只读。阶段曲线独立分页，原事件和回执使用工作台 v2 的严格信封。 */
@RestController
@RequestMapping(path = "/api/control/spaces/{space}/runs", produces = "application/json")
@ConditionalOnProperty(name = "gewu.run-start.enabled", havingValue = "true")
public final class StageObservationController {
  private final StageObservations stages;
  private final WorkbenchJsonCodec codec = new WorkbenchJsonCodec();

  public StageObservationController(PointRunObservations observations) { stages = observations.stages(); }

  @GetMapping("/{run}/progress")
  public ResponseEntity<?> progress(@PathVariable String space, @PathVariable String run,
                                    HttpServletRequest request) throws IOException {
    var page = pagedCaller(space, request);
    empty(request);

    return reply(200, stages.progress(page.bearer(), space, publicRunId(identity(run)), page.after(), page.limit()));
  }

  @GetMapping("/alerts")
  public ResponseEntity<?> alert(@PathVariable String space, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);

    return message(200, "home", stages.alert(bearer, space));
  }

  @GetMapping({"/{run}/events/{event}/windows/{start}/{branch}",
      "/{run}/events/{event}/windows/{start}/{branch}/at/{observed}"})
  public ResponseEntity<?> window(@PathVariable String space, @PathVariable String run, @PathVariable String event,
      @PathVariable String start, @PathVariable String branch, @PathVariable(required = false) String observed,
      HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    Branch policy;
    long startMillis;
    Long observedAt;
    try {
      policy = Branch.valueOf(branch);
      startMillis = Long.parseLong(start);
      observedAt = observed == null ? null : Long.valueOf(observed);
    } catch (IllegalArgumentException invalid) {
      throw new RunStartException("INVALID_OBSERVATION_QUERY", 400);
    }

    return message(200, "observation", stages.window(bearer, space, publicRunId(identity(run)),
        identity(event), startMillis, policy, observedAt));
  }

  @GetMapping("/{run}/targets/{target}/bindings/{revision}/effects/{effect}/attempts/{attempt}")
  public ResponseEntity<?> attempt(@PathVariable String space, @PathVariable String run, @PathVariable String target,
      @PathVariable String revision, @PathVariable String effect, @PathVariable String attempt,
      HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    AttemptRef original;
    try {
      original = new AttemptRef(space, publicRunId(run), target, revision, effect, attempt);
    } catch (IllegalArgumentException invalid) {
      throw new RunStartException("INVALID_OBSERVATION_QUERY", 400);
    }

    return message(200, "attemptReceipt", stages.attempt(bearer, original));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception error) {
    if (error instanceof SecurityException || error instanceof RunStartException known && known.status() == 403)
      return message(403, "error", new Problem(Code.ACCESS_DENIED, "无权访问，请重新申请权限。", null, "REQUEST_ACCESS", null));
    if (error instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    return reply(503, Map.of("code", "STAGE_OBSERVATION_UNKNOWN"));
  }

  private ResponseEntity<?> message(int status, String kind, Object data) {
    var bytes = codec.write(new WorkbenchJsonCodec.Message(kind, data)).getBytes(StandardCharsets.UTF_8);
    if (bytes.length > 1_048_576) throw new RunStartException("OBSERVATION_LIMIT", 503);
    return reply(status, bytes);
  }

  private static ResponseEntity<?> reply(int status, Object body) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").header("Content-Type", "application/json").body(body);
  }
}
