package io.gewu.platform.control.api;

import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.application.TimeRunObservationService;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.control.domain.TimeRunObservation;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 组织空间内的读取按操作 ID 定位。执行控制继续使用原请求和写入权限。 */
@RestController
@RequestMapping(path="/api/control/spaces/{space}/sample-starts", produces="application/json")
@ConditionalOnProperty(name={"gewu.run-start.enabled", "gewu.time-input.enabled", "gewu.time-execution.enabled"},
    havingValue="true")
public final class TimeRunObservationController {
  private final TimeRunObservationService service;
  private final RunStartCoordinator coordinator;

  public TimeRunObservationController(TimeRunObservationService service, RunStartCoordinator coordinator) {
    this.service = service;
    this.coordinator = coordinator;
  }

  @GetMapping("/observations/{operationId}/time")
  public ResponseEntity<TimeRunObservation.View> observe(@PathVariable String space, @PathVariable String operationId,
      HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, service.read(bearer, space, RunStartController.identity(operationId)));
  }

  @GetMapping("/results/{operationId}/time/{limit}")
  public ResponseEntity<TimeExecution.Results> results(@PathVariable String space, @PathVariable String operationId,
      @PathVariable int limit, HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return reply(200, coordinator.readScopedTimeResults(bearer, space, RunStartController.identity(operationId), limit));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, String>> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    return reply(503, Map.of("code", "TIME_OBSERVATION_UNKNOWN"));
  }

  private static <T> ResponseEntity<T> reply(int status, T body) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(body);
  }
}
