package io.gewu.platform.control.api;

import static io.gewu.platform.control.client.ControlJson.*;
import io.gewu.platform.asset.AssetCatalog.Grant;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.AcquisitionService;
import io.gewu.platform.control.application.SourceObservation;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.DataStreamJsonCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

/** 目录接口复用 v1 流和读数编码。只接收逻辑选择，连接参数和授权均由服务端持有。 */
@RestController
@RequestMapping("/api/control/spaces/{space}/acquisition")
@ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
public final class AcquisitionController extends CatalogController {
  private final AcquisitionService service;
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  private final SourceObservation observations;

  public AcquisitionController(AcquisitionService service, SourceObservation observations) {
    this.observations = observations;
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

    var observation = observations.read(space, origin.sourceInstanceId());
    grant.requireAccess(new Identity(space), false);

    var result = new LinkedHashMap<String, Object>();
    result.put("topic", topic);
    result.put("clusterId", origin.clusterId());
    result.put("topicId", origin.topicId());
    result.put("sourceInstanceId", origin.sourceInstanceId());
    result.put("partitions", origin.partitions());
    if (!observation.isEmpty()) result.put("observation", observation);
    return reply(200, result);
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
    return service.access(bearer(request), space, write);
  }

  static Map<Identity, Map<String, Identity>> devices(JsonNode devices) {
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
}
