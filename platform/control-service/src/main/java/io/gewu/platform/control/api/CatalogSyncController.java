package io.gewu.platform.control.api;

import static io.gewu.platform.control.client.ControlJson.*;
import io.gewu.platform.asset.CatalogSync.*;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.application.CatalogSynchronization;
import io.gewu.platform.json.DataStreamJsonCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/control/spaces/{space}/acquisition/catalog-sync")
@ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
public final class CatalogSyncController extends CatalogController {
  private final CatalogSynchronization service;
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  public CatalogSyncController(CatalogSynchronization service) {
    this.service = service;
  }

  @PostMapping("/pull")
  public ResponseEntity<?> pull(@PathVariable String space, @RequestParam String topic,
                                HttpServletRequest request) {
    var action = service.new Request(bearer(request), space, topic, true);
    return result(topic, action.pull());
  }

  @PostMapping(value = "/file", consumes = "application/octet-stream")
  public ResponseEntity<?> file(@PathVariable String space, @RequestParam String topic,
                                @RequestParam Method format, HttpServletRequest request) throws IOException {
    var action = service.new Request(bearer(request), space, topic, true);
    return result(topic, action.file(format, request.getInputStream()));
  }

  @PostMapping(value = "/discover", consumes = "application/json")
  public ResponseEntity<?> discover(@PathVariable String space, @RequestParam String topic,
                                    HttpServletRequest request) throws IOException {
    var action = service.new Request(bearer(request), space, topic, true);
    var body = body(request, "snapshotVersion", "partition", "position", "limit");
    var version = new Revision(text(body, "snapshotVersion"));
    long position = Long.parseLong(new Revision(text(body, "position")).value());

    return result(topic, action.discover(version, integer(body, "partition"), position, integer(body, "limit")));
  }

  @GetMapping("/preview")
  public ResponseEntity<?> current(@PathVariable String space, @RequestParam String topic,
                                   HttpServletRequest request) {
    var action = service.new Request(bearer(request), space, topic, false);
    return result(topic, action.current());
  }

  @PostMapping(value = "/confirm", consumes = "application/json")
  public ResponseEntity<?> confirm(@PathVariable String space, @RequestParam String topic,
                                   HttpServletRequest request) throws IOException {
    var action = service.new Request(bearer(request), space, topic, true);
    var body = body(request, "stream", "snapshotVersion", "devices");
    if (!codec.readStream(write(body.get("stream"))).equals(service.route(topic).stream()))
      throw new IllegalArgumentException("STREAM_REVISION_CONFLICT");
    var devices = AcquisitionController.devices(body.get("devices"));

    return result(topic, action.confirm(new Revision(text(body, "snapshotVersion")), devices));
  }

  private ResponseEntity<?> result(String topic, Review review) {
    return reply(200, Map.of("stream", json(codec.writeStream(service.route(topic).stream())), "review", review));
  }
}
