package io.gewu.platform.packages.planning.api;

import io.gewu.platform.contracts.Diagnostic;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.planning.PackagePlanningService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** 内部接口只接受已验证用户及其委托服务，不能由插件资源或公共工作台路由代理。 */
@RestController
@RequestMapping("/internal/package-planning/spaces/{space}")
@ConditionalOnProperty(name = {"gewu.package-planning.enabled", "gewu.package-planning.rpc-enabled"}, havingValue = "true")
public final class PackagePlanningController {
  private final PackagePlanningService service;
  private final TestIdentityRealm identities;
  private final Clock clock;

  public PackagePlanningController(PackagePlanningService service, TestIdentityRealm identities, Clock clock) {
    this.service = service;
    this.identities = identities;
    this.clock = clock;
  }

  @PostMapping(value = "/nodes", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<String> plan(@PathVariable String space, HttpServletRequest request)
      throws IOException, InterruptedException {
    long startedAt = System.nanoTime();
    if (request.getQueryString() != null) throw new AdmissionException("INVALID_PLANNING_REQUEST", 400);
    var actor = identities.authenticate(request.getHeader("Authorization"),
        request.getHeader("X-Gewu-Service-Authorization"), clock.instant());
    service.authorize(actor, space);
    byte[] bytes = request.getInputStream().readNBytes(PackagePlanningWire.MAX_BYTES + 1);
    if (bytes.length > PackagePlanningWire.MAX_BYTES) throw new AdmissionException("PLANNING_REQUEST_LIMIT", 413);
    String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    var value = PackagePlanningWire.request(raw);
    var headers = java.util.Collections.list(request.getHeaders("X-Gewu-Sampling-Recheck"));
    if (headers.size() > 1 || (!headers.isEmpty() && !headers.get(0).matches("sha256:[a-f0-9]{64}")))
      throw new AdmissionException("INVALID_PLANNING_REQUEST", 400);
    var result = service.plan(actor, space, value, PlanningWire.digest(raw), startedAt,
        headers.isEmpty() ? null : new io.gewu.platform.contracts.PackageDigest(headers.get(0)));
    try { return response(200, PackagePlanningWire.write(result)); }
    catch (WireException limit) { throw new AdmissionException("PLANNING_RESPONSE_LIMIT", 503); }
  }

  @ExceptionHandler({AdmissionException.class, WireException.class, CharacterCodingException.class, IOException.class,
      InterruptedException.class})
  public ResponseEntity<String> failed(Exception error) {
    int status;
    String code;
    if (error instanceof AdmissionException failure) {
      status = failure.status(); code = failure.code();
    } else if (error instanceof WireException || error instanceof CharacterCodingException) {
      status = 400; code = "INVALID_PLANNING_REQUEST";
    } else {
      if (error instanceof InterruptedException) Thread.currentThread().interrupt();
      status = 503; code = "PLANNING_RPC_UNAVAILABLE";
    }
    var diagnostic = new Diagnostic(code, Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(null, null, null), "Planning request could not be completed", null, status >= 500, null);
    return response(status, new TransportJsonCodec().write(diagnostic));
  }

  private static ResponseEntity<String> response(int status, String body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
        .header("X-Content-Type-Options", "nosniff").body(body);
  }
}
