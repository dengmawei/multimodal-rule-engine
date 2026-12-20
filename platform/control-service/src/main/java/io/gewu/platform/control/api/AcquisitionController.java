package io.gewu.platform.control.api;

import static io.gewu.platform.control.client.ControlJson.*;
import io.gewu.platform.asset.AssetCatalog.Grant;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.AcquisitionService;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.WireException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** 目录接口复用 v1 流和读数编码。只接收逻辑选择，连接参数和授权均由服务端持有。 */
@RestController
@RequestMapping("/api/control/spaces/{space}/acquisition")
@ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
public final class AcquisitionController {
  private final AcquisitionService service;
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  public AcquisitionController(AcquisitionService service) {
    this.service = service;
  }

  @GetMapping("/topics")
  public ResponseEntity<?> topics(@PathVariable String space, HttpServletRequest request) {
    var grant = access(request, space, false);
    return reply(200, Map.of("topics", service.topics(grant)));
  }

  @GetMapping("/source")
  public ResponseEntity<?> source(@PathVariable String space, @RequestParam String topic, HttpServletRequest request) {
    var grant = access(request, space, false);
    var origin = service.inspect(grant, topic);
    return reply(200, Map.of("topic", topic, "clusterId", origin.clusterId(), "topicId", origin.topicId(),
        "sourceInstanceId", origin.sourceInstanceId(), "partitions", origin.partitions()));
  }

  @PostMapping(value = "/preview", consumes = "application/json")
  public ResponseEntity<?> preview(@PathVariable String space, HttpServletRequest request) throws IOException {
    var grant = access(request, space, false);
    var body = body(request, "topic", "stream", "partition", "position", "limit");
    var stream = codec.readStream(write(body.get("stream")));
    long start = Long.parseLong(new Revision(text(body, "position")).value());

    var result = service.preview(grant, text(body, "topic"), stream, integer(body, "partition"),
        start, integer(body, "limit")).stream().map(row -> new Sample(row.partition(), row.position(),
            row.rawJson(), row.readings().stream().map(r -> json(codec.writeReading(r))).toList(), row.pointer()))
        .toList();

    var response = Map.of("stream", body.get("stream"), "samples", result);
    if (write(response).getBytes(StandardCharsets.UTF_8).length > 1_048_576)
      throw new RunStartException("SAMPLE_LIMIT", 413);
    return reply(200, response);
  }

  @PostMapping(value = "/registrations", consumes = "application/json")
  public ResponseEntity<?> register(@PathVariable String space, HttpServletRequest request) throws IOException {
    var grant = access(request, space, true);
    var body = body(request, "topic", "stream", "devices");
    var stream = codec.readStream(write(body.get("stream")));
    var batch = devices(body.get("devices"));

    service.register(grant, text(body, "topic"), stream, batch);

    return reply(200, Map.of("stream", body.get("stream"), "devices", body.get("devices")));
  }

  @GetMapping("/catalog")
  public ResponseEntity<?> directory(@PathVariable String space, @RequestParam String streamId,
      @RequestParam String streamRevision, @RequestParam String parserRevision,
      @RequestParam(required = false) String after, @RequestParam(defaultValue = "20") int limit,
      HttpServletRequest request) {
    var grant = access(request, space, false);
    var page = service.directory(grant, new Identity(streamId), new Revision(streamRevision),
        new Revision(parserRevision), after == null ? null : new Identity(after), limit);

    var points = page.points().stream()
        .map(p -> new Point(p.device().value(), p.path(), p.acquisitionPoint().value())).toList();
    return reply(200, new Directory(json(codec.writeStream(page.stream())), points, page.nextAfter()));
  }

  record Point(String deviceId, String fieldPath, String acquisitionPointId) {}
  record Directory(JsonNode stream, List<Point> points, String nextAfter) {}
  record Sample(int partition, String position, String rawJson, List<JsonNode> readings, String pointer) {}

  private Grant access(HttpServletRequest request, String space, boolean write) {
    var headers = Collections.list(request.getHeaders("Authorization"));
    if (headers.size() != 1 || !headers.get(0).matches("Bearer [A-Za-z0-9_-]{32,256}"))
      throw new RunStartException("UNAUTHENTICATED", 401);

    return service.access(headers.get(0), space, write);
  }

  private static Map<Identity, Map<String, Identity>> devices(JsonNode devices) {
    if (!devices.isArray()) throw invalid();
    var result = new HashMap<Identity, Map<String, Identity>>();
    for (var device : devices) {
      shape(device, "deviceId", "points");
      var id = new Identity(text(device, "deviceId"));
      var points = new HashMap<String, Identity>();
      if (!device.get("points").isArray() || result.put(id, points) != null) throw invalid();

      for (var point : device.get("points")) {
        shape(point, "fieldPath", "acquisitionPointId");
        if (points.put(text(point, "fieldPath"), new Identity(text(point, "acquisitionPointId"))) != null)
          throw invalid();
      }
    }
    return result;
  }

  private static JsonNode json(String value) {
    return read(value.getBytes(StandardCharsets.UTF_8), JsonNode.class);
  }

  private static JsonNode body(HttpServletRequest request, String... fields) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(524289);
    if (bytes.length > 524288) throw new RunStartException("REQUEST_LIMIT", 413);
    var node = read(bytes, JsonNode.class);
    shape(node, fields);
    return node;
  }

  private static void shape(JsonNode node, String... fields) {
    if (node == null || !node.isObject() || node.size() != fields.length) throw invalid();
    for (var field : fields) if (!node.hasNonNull(field)) throw invalid();
  }

  private static int integer(JsonNode node, String field) {
    var value = node.get(field);
    if (!value.isIntegralNumber() || !value.canConvertToInt()) throw invalid();
    return value.intValue();
  }

  private static RunStartException invalid() {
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
        case "STREAM_NOT_FOUND" -> reply(404, Map.of("code", "STREAM_NOT_FOUND"));
        case "ACQUISITION_POINT_CONFLICT", "STREAM_REVISION_CONFLICT" -> reply(409, Map.of("code", error.getMessage()));
        case "POINT_SET_MISMATCH" -> reply(400, Map.of("code", "POINT_SET_MISMATCH"));
        default -> reply(400, Map.of("code", "INVALID_REQUEST"));
      };
    }
    // 数据库断连时提交可能已经成功。客户端应查原修订，或以原批次重试。
    return reply(503, Map.of("code", "RESULT_UNKNOWN"));
  }

  private static ResponseEntity<?> reply(int status, Object value) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(value);
  }
}
