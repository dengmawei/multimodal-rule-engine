package io.gewu.platform.control.api;

import io.gewu.platform.control.application.TimeDeliveryCoordinator;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.TimeDelivery.State;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 按原运行及原效果读取外部责任，变更入口单独验证运行控制身份。 */
@RestController
@RequestMapping(path = "/api/control/spaces/{space}/sample-starts", produces = "application/json")
@ConditionalOnProperty(name = {"gewu.run-start.enabled", "gewu.time-execution.enabled"}, havingValue = "true")
public final class TimeDeliveryController {
  private final TimeDeliveryCoordinator delivery;

  public TimeDeliveryController(TimeDeliveryCoordinator delivery) { this.delivery = delivery; }

  @GetMapping("/{requestId}/time-input/execution/delivery")
  public ResponseEntity<?> summary(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    return reply(200, delivery.summary(caller(space, request), space, RunStartController.identity(requestId), false));
  }

  @GetMapping("/results/{operationId}/time/delivery")
  public ResponseEntity<?> scopedSummary(@PathVariable String space, @PathVariable String operationId,
      HttpServletRequest request) throws IOException {
    return reply(200, delivery.summary(caller(space, request), space, RunStartController.identity(operationId), true));
  }

  @GetMapping("/{requestId}/time-input/execution/delivery/{effectId}")
  public ResponseEntity<?> effect(@PathVariable String space, @PathVariable String requestId,
      @PathVariable String effectId, HttpServletRequest request) throws IOException {
    return reply(200, delivery.read(caller(space, request), space, RunStartController.identity(requestId), false,
        RunStartController.identity(effectId)));
  }

  @GetMapping("/results/{operationId}/time/delivery/{effectId}")
  public ResponseEntity<?> scopedEffect(@PathVariable String space, @PathVariable String operationId,
      @PathVariable String effectId, HttpServletRequest request) throws IOException {
    return reply(200, delivery.read(caller(space, request), space, RunStartController.identity(operationId), true,
        RunStartController.identity(effectId)));
  }

  @PostMapping("/{requestId}/time-input/execution/delivery/{effectId}/advance")
  public ResponseEntity<?> advance(@PathVariable String space, @PathVariable String requestId,
      @PathVariable String effectId, HttpServletRequest request) throws IOException {
    var progress = delivery.advance(caller(space, request), space, RunStartController.identity(requestId),
        RunStartController.identity(effectId));
    return reply(progress.state() == State.ACKNOWLEDGED ? 200 : 202, progress);
  }

  private static String caller(String space, HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);
    return bearer;
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    return reply(503, Map.of("code", "TIME_DELIVERY_RESULT_UNKNOWN"));
  }

  private static ResponseEntity<?> reply(int status, Object value) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(value);
  }
}
