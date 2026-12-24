package io.gewu.platform.control.api;

import static io.gewu.platform.control.api.RunStartController.*;
import static io.gewu.platform.control.client.ControlJson.*;
import io.gewu.platform.control.application.PointLifecycle;
import io.gewu.platform.control.domain.PointRule.*;
import io.gewu.platform.control.domain.RunStartException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;

@RestController
@RequestMapping(path="/api/control/spaces/{space}", produces="application/json")
@ConditionalOnProperty(name="gewu.run-start.point-execution-owner", havingValue="control")
@ConditionalOnProperty(name="gewu.run-start.point-lifecycle-enabled", havingValue="true")
public final class PointLifecycleController {
  private final PointLifecycle lifecycle;

  public PointLifecycleController(PointLifecycle lifecycle) { this.lifecycle = lifecycle; }

  @GetMapping("/point-rules/{graph}")
  public ResponseEntity<?> versions(@PathVariable String space, @PathVariable String graph,
                                    HttpServletRequest request) throws IOException {
    String bearer = caller(space, request);
    empty(request);
    return reply(200, lifecycle.versions(bearer, space, identity(graph)));
  }

  @PostMapping(path={"/point-rules/{graph}/commands", "/runs/{operation}/commands"}, consumes="application/json")
  public ResponseEntity<?> submit(@PathVariable String space, @PathVariable(required=false) String graph,
      @PathVariable(required=false) String operation, HttpServletRequest request) throws IOException {
    String bearer = caller(space, request);
    var body = request.getInputStream().readNBytes(4097);
    if (body.length > 4096) throw new RunStartException("COMMAND_LIMIT", 413);

    Intent intent;
    if (graph != null) {
      var data = fields(body, "action", "requestId", "graphId", "graphRevision", "planFingerprint", "controlRevision");
      var action = Action.valueOf(text(data, "action"));
      if (!Set.of(Action.PUBLISH, Action.START).contains(action) || !identity(graph).equals(text(data, "graphId"))) {
        throw new IllegalArgumentException();
      }
      intent = new Intent(text(data,"requestId"), action, text(data,"controlRevision"), graph,
          text(data,"graphRevision"), text(data,"planFingerprint"), null, null, null, null);
    } else {
      var data = fields(body, "action", "requestId", "operationId", "runScope", "version", "ownerEpoch", "controlRevision");
      var action = Action.valueOf(text(data,"action"));
      if (!Set.of(Action.PAUSE, Action.RESUME, Action.STOP, Action.ACTIVATE, Action.ROLLBACK).contains(action)
          || !identity(operation).equals(text(data,"operationId"))) throw new IllegalArgumentException();
      intent = new Intent(text(data,"requestId"), action, text(data,"controlRevision"), null, null, null,
          operation, text(data,"runScope"), text(data,"version"), text(data,"ownerEpoch"));
    }

    return receipt(lifecycle.submit(bearer, space, intent));
  }

  @GetMapping({"/point-rules/{graph}/commands/{id}", "/runs/{operation}/commands/{id}"})
  public ResponseEntity<?> query(@PathVariable String space, @PathVariable(required=false) String graph,
      @PathVariable(required=false) String operation, @PathVariable String id, HttpServletRequest request) throws IOException {
    String bearer = caller(space, request);
    empty(request);
    return receipt(lifecycle.query(bearer, space, identity(id), operation, graph));
  }

  private static ResponseEntity<?> receipt(PointLifecycle.Receipt result) {
    var row = new LinkedHashMap<String,Object>();
    var intent = result.intent();
    row.put("requestId", intent.requestId());
    row.put("action", intent.action());
    row.put("controlRevision", intent.controlRevision());
    if (intent.graphId() != null) {
      row.put("graphId", intent.graphId());
      row.put("graphRevision", intent.graphRevision());
      row.put("planFingerprint", intent.planFingerprint());
    } else {
      row.put("operationId", intent.operationId());
      row.put("runScope", intent.runScope());
      row.put("version", intent.version());
      row.put("ownerEpoch", intent.ownerEpoch());
    }
    if (intent.action().transfer()) {
      row.put("effectiveVersion", result.effectiveVersion());
      row.put("nextPosition", result.nextPosition());
    }
    row.put("phase", result.phase());
    row.put("reason", result.reason());
    row.put("instance", result.instance());
    row.put("revision", result.revision());
    row.put("effectiveOperation", result.effectiveOperation());
    return reply(result.phase().equals("PENDING") ? 202 : 200, row);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    if (failure instanceof SecurityException) return reply(403, Map.of("code", "SCOPE_DENIED"));
    if (failure instanceof IllegalArgumentException || failure instanceof JacksonException) {
      return reply(400, Map.of("code", "INVALID_POINT_COMMAND"));
    }
    return reply(503, Map.of("code", "POINT_COMMAND_UNKNOWN"));
  }

  private static ResponseEntity<?> reply(int status, Object body) {
    return ResponseEntity.status(status).header("Cache-Control","no-store")
        .header("X-Content-Type-Options","nosniff").body(body);
  }
}
