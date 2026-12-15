package io.gewu.platform.workbench.graph.client;

import io.gewu.platform.plan.DebugRun;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import io.gewu.platform.workbench.graph.application.DebugControl;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

/** 专用控制入口每次同时传用户委托与服务身份。未知结果由持久命令查询，不在传输层重发。 */
public final class HttpDebugControl implements DebugControl {
  private final Supplier<URI> endpoint;
  private final String serviceBearer;
  private final Duration timeout;
  private final FeignJsonTransport transport;

  public HttpDebugControl(Supplier<URI> endpoint, String serviceBearer, Duration timeout) {
    this.endpoint = java.util.Objects.requireNonNull(endpoint);
    if (serviceBearer == null || !serviceBearer.matches("[A-Za-z0-9_-]{32,256}")) {
      throw new IllegalArgumentException("DEBUG_SERVICE_CREDENTIAL_REQUIRED");
    }
    if (timeout.toMillis() < 50 || timeout.toSeconds() > 120) throw new IllegalArgumentException("DEBUG_TIMEOUT_INVALID");
    this.serviceBearer = "Bearer " + serviceBearer;
    this.timeout = timeout;
    this.transport = new FeignJsonTransport(timeout);
  }

  public DebugRun.Status command(String bearer, DebugRun.Command command, boolean cancel) {
    return send(bearer, command.binding(), cancel ? "cancel" : "advance", command, DebugRun.Status.class);
  }

  public DebugRun.Status status(String bearer, DebugRun.Binding binding) {
    return send(bearer, binding, "status", null, DebugRun.Status.class);
  }

  public DebugRun.Observation report(String bearer, DebugRun.Binding binding) {
    return send(bearer, binding, "report", null, DebugRun.Observation.class);
  }

  public DebugRun.Status reconcile(DebugRun.Binding binding) {
    return send(null, binding, "reconcile-status", binding, DebugRun.Status.class);
  }

  private <T> T send(String bearer, DebugRun.Binding binding, String action, Object body, Class<T> type) {
    FeignJsonTransport.Reply reply;
    try {
      var uri = endpoint.get().resolve("/internal/debug/spaces/" + binding.spaceId() + "/sessions/"
          + binding.sessionId() + "/" + action);
      var headers = new java.util.HashMap<>(Map.of("Content-Type", "application/json", "Accept", "application/json",
          "X-Gewu-Service-Authorization", serviceBearer));
      if (bearer != null) headers.put("Authorization", bearer);
      reply = transport.send(body == null ? "GET" : "POST", uri, headers,
          body == null ? "" : WorkerPreparationCodec.write(body), timeout, WorkerPreparationCodec.MAX_BYTES);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GraphException("DEBUG_CONTROL_RESULT_UNKNOWN", 503);
    } catch (Exception unavailable) {
      throw new GraphException("DEBUG_CONTROL_RESULT_UNKNOWN", 503);
    }

    if (reply.statusCode() >= 400 && reply.statusCode() < 500) {
      try {
        var error = GraphDocuments.read(new String(reply.body(), java.nio.charset.StandardCharsets.UTF_8));
        String code = error.path("code").asText("");
        if (code.matches("[A-Z][A-Z0-9_]{0,95}")) throw new GraphException(code, reply.statusCode());
      } catch (GraphException rejection) { throw rejection; }
      catch (RuntimeException invalid) { /* 未识别的代理响应不具有业务含义。 */ }
    }
    if (reply.statusCode() != 200 || !reply.headers().firstValue("Content-Type").orElse("")
        .split(";", 2)[0].equalsIgnoreCase("application/json")) throw new GraphException("DEBUG_CONTROL_RESULT_UNKNOWN", 503);
    try {
      return WorkerPreparationCodec.read(reply.body(), type);
    } catch (RuntimeException malformed) {
      throw new GraphException("DEBUG_CONTROL_REPLY_INVALID", 502);
    }
  }
}
