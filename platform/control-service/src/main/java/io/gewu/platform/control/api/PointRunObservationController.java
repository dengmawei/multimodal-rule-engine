package io.gewu.platform.control.api;

import io.gewu.platform.control.application.PointRunObservations;
import io.gewu.platform.control.application.DiagnosticCapture;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.control.domain.RunStartException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 复用控制服务的调用者校验和组织观测授权。没有浏览器登记、重试或补发入口。 */
@RestController
@RequestMapping(path = "/api/control/spaces/{space}/runs", produces = "application/json")
@ConditionalOnProperty(name = "gewu.run-start.enabled", havingValue = "true")
public final class PointRunObservationController {
  private final PointRunObservations service;

  public PointRunObservationController(PointRunObservations service) { this.service = service; }

  @GetMapping
  public ResponseEntity<?> read(@PathVariable String space, HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    RunStartController.empty(request);

    return reply(200, service.read(bearer, space));
  }

  @GetMapping("/{operationId}/{kind:deliveries|frames}")
  public ResponseEntity<?> inspect(@PathVariable String space, @PathVariable String operationId, @PathVariable String kind,
      HttpServletRequest request) throws IOException {
    var bearer = RunStartController.bearer(space, request);
    RunStartController.empty(request);

    var query = new HashMap<String, String>();
    request.getParameterMap().forEach((key, values) -> {
      if (values.length != 1) throw new RunStartException("INVALID_OBSERVATION_QUERY", 400);
      query.put(key, values[0]);
    });
    var operation = RunStartController.identity(operationId);
    return reply(200, kind.equals("frames")
        ? service.inspectFrame(bearer, space, operation, query)
        : service.inspect(bearer, space, operation, query));
  }

  @PostMapping(path = "/{operationId}/captures", consumes = "application/json")
  public ResponseEntity<?> capture(@PathVariable String space, @PathVariable String operationId,
                                    HttpServletRequest request) throws IOException {
    var bearer = RunStartController.caller(space, request);
    var bytes = request.getInputStream().readNBytes(4097);
    if (bytes.length > 4096) throw new RunStartException("CAPTURE_REQUEST_LIMIT", 413);
    DiagnosticCapture.Request body;
    try {
      body = WorkerPreparationCodec.read(bytes, DiagnosticCapture.Request.class);
      if (body == null || body.target() == null || !operationId.equals(body.target().operationId()))
        throw new IllegalArgumentException();
    } catch (RuntimeException invalid) {
      throw new RunStartException("INVALID_CAPTURE", 400);
    }
    return reply(200, service.capture(bearer, space, body));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    return reply(503, Map.of("code", "POINT_OBSERVATION_UNKNOWN"));
  }

  private static ResponseEntity<?> reply(int status, Object body) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(body);
  }
}
