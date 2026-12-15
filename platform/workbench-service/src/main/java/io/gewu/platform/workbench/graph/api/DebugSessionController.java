package io.gewu.platform.workbench.graph.api;

import io.gewu.platform.workbench.graph.application.DebugSessions;
import io.gewu.platform.workbench.graph.application.DebugReports;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.domain.GraphException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 浏览器可用原请求查回会话，只有单独的样本读取操作会返回原始输入。 */
@RestController
@RequestMapping(path="/api/workbench/spaces/{space}", produces="application/json")
@ConditionalOnProperty(name="gewu.debug-sessions.enabled", havingValue="true")
public final class DebugSessionController {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DebugSessionController.class);
  private final DebugSessions sessions;

  public DebugSessionController(DebugSessions sessions) { this.sessions = sessions; }

  @PostMapping(path="/debug-requests/{id}", consumes="application/json")
  public DebugSessions.View create(@PathVariable String space, @PathVariable String id,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var caller = GraphWorkbenchController.caller(space, request, response);
    var spec = GraphDocuments.decode(GraphWorkbenchController.body(request).toString(), DebugSessions.Spec.class);
    return sessions.create(caller, space, id, spec);
  }

  @GetMapping("/debug-requests/{id}")
  public DebugSessions.View query(@PathVariable String space, @PathVariable String id,
      HttpServletRequest request, HttpServletResponse response) {
    return sessions.get(GraphWorkbenchController.caller(space, request, response), space, id, true);
  }

  @GetMapping("/debug-sessions/{id}")
  public DebugSessions.View view(@PathVariable String space, @PathVariable String id,
      HttpServletRequest request, HttpServletResponse response) {
    return sessions.get(GraphWorkbenchController.caller(space, request, response), space, id, false);
  }

  @GetMapping("/debug-sessions/{id}/inputs")
  public DebugSessions.Spec inputs(@PathVariable String space, @PathVariable String id,
      HttpServletRequest request, HttpServletResponse response) {
    return sessions.inputs(GraphWorkbenchController.caller(space, request, response), space, id);
  }

  @PostMapping(path="/debug-sessions/{id}/{action:advance|cancel}", consumes="application/json")
  public DebugSessions.View act(@PathVariable String space, @PathVariable String id, @PathVariable String action,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var caller = GraphWorkbenchController.caller(space, request, response);
    var body = GraphWorkbenchController.body(request);
    GraphDocuments.exact(body, "commandId", "expectedVersion");
    if (!body.required("expectedVersion").isIntegralNumber()) throw new GraphException("DEBUG_VERSION_INVALID", 400);
    return sessions.command(caller, space, id, GraphDocuments.decode(body.toString(), DebugSessions.Action.class),
        action.equals("cancel"));
  }

  @GetMapping("/debug-sessions/{id}/report")
  public DebugReports.Report report(@PathVariable String space, @PathVariable String id,
      HttpServletRequest request, HttpServletResponse response) {
    return sessions.report(GraphWorkbenchController.caller(space, request, response), space, id);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String,String>> error(Exception failure) {
    if (failure instanceof GraphException e) return ResponseEntity.status(e.status()).body(Map.of("code", e.code()));
    if (failure instanceof IllegalArgumentException || failure instanceof tools.jackson.core.JacksonException) {
      return ResponseEntity.badRequest().body(Map.of("code", "DEBUG_FIXTURE_INVALID"));
    }
    Throwable root = failure;
    java.sql.SQLException database = null;
    for (int depth = 0; depth < 16; depth++) {
      if (root instanceof java.sql.SQLException sql) database = sql;
      if (root.getCause() == null) break;
      root = root.getCause();
    }
    var location = java.util.Arrays.stream(failure.getStackTrace())
        .filter(frame -> frame.getClassName().startsWith("io.gewu.platform.")).findFirst().orElse(null);
    // 异常消息可能含 SQL 参数、样本或连接资料；只记录类别、SQLState 与源码位置。
    LOG.warn("DEBUG_RESULT_UNKNOWN cause={} sqlState={} vendor={} location={}", root.getClass().getSimpleName(),
        database == null ? null : database.getSQLState(), database == null ? null : database.getErrorCode(), location);
    return ResponseEntity.status(503).body(Map.of("code", "DEBUG_RESULT_UNKNOWN"));
  }
}
