package io.gewu.platform.control.api;

import static io.gewu.platform.control.client.ControlJson.*;
import io.gewu.platform.contracts.PointContractException;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.WireException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** 目录与业务资产共用请求上限、凭据格式和错误脱敏规则，各自独立授权。 */
abstract class CatalogController {
  static String bearer(HttpServletRequest request) {
    var headers = Collections.list(request.getHeaders("Authorization"));
    if (headers.size() != 1 || !headers.get(0).matches("Bearer [A-Za-z0-9_-]{32,256}"))
      throw new RunStartException("UNAUTHENTICATED", 401);

    return headers.get(0);
  }

  static JsonNode json(String value) {
    return read(value.getBytes(StandardCharsets.UTF_8), JsonNode.class);
  }

  static JsonNode body(HttpServletRequest request, String... fields) throws IOException {
    var node = readBody(request);
    shape(node, fields);
    return node;
  }

  static JsonNode readBody(HttpServletRequest request) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(524289);
    if (bytes.length > 524288) throw new RunStartException("REQUEST_LIMIT", 413);
    return read(bytes, JsonNode.class);
  }

  static void shape(JsonNode node, String... fields) {
    if (node == null || !node.isObject() || node.size() != fields.length) throw invalid();
    for (var field : fields) if (!node.hasNonNull(field)) throw invalid();
  }

  static int integer(JsonNode node, String field) {
    var value = node.get(field);
    if (!value.isIntegralNumber() || !value.canConvertToInt()) throw invalid();
    return value.intValue();
  }

  static RunStartException invalid() {
    return new RunStartException("INVALID_REQUEST", 400);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception error) {
    if (error instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    if (error instanceof SecurityException) return reply(403, Map.of("code", "FORBIDDEN"));
    if (error instanceof WireException wire) return reply(400, wire.diagnostic());
    if (error instanceof PointContractException point)
      return reply(400, Map.of("code", point.code(), "pointer", point.pointer()));
    if (error instanceof IllegalArgumentException || error instanceof JacksonException
        || error instanceof org.springframework.web.bind.ServletRequestBindingException
        || error instanceof org.springframework.beans.TypeMismatchException) {
      return switch (String.valueOf(error.getMessage())) {
        case "STREAM_NOT_FOUND", "SNAPSHOT_UNAVAILABLE", "PREVIEW_NOT_FOUND" ->
            reply(404, Map.of("code", error.getMessage()));
        case "POINT_CODE_REUSED", "STALE_SNAPSHOT", "SNAPSHOT_CONFLICT", "SNAPSHOT_CHANGED", "FIELD_MISMATCH" ->
            reply(409, Map.of("code", error.getMessage()));
        case "DIRECTORY_LIMIT" -> reply(413, Map.of("code", "DIRECTORY_LIMIT"));
        case "ASSET_REVISION_CONFLICT", "SNAPSHOT_REVISION_CONFLICT" -> reply(409, Map.of("code", error.getMessage()));
        case "ACQUISITION_POINT_CONFLICT", "STREAM_REVISION_CONFLICT" -> reply(409, Map.of("code", error.getMessage()));
        case "POINT_SET_MISMATCH" -> reply(400, Map.of("code", "POINT_SET_MISMATCH"));
        default -> reply(400, Map.of("code", "INVALID_REQUEST"));
      };
    }
    // 数据库断连时提交可能已经成功。客户端应查原修订，或以原批次重试。
    return reply(503, Map.of("code", "RESULT_UNKNOWN"));
  }

  static ResponseEntity<?> reply(int status, Object value) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(value);
  }
}
