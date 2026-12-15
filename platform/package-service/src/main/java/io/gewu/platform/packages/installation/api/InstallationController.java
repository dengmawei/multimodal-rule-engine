package io.gewu.platform.packages.installation.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.installation.application.InstallationService;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/** Management requests only. All process/status mutation remains in the durable coordinator. */
@RestController
@RequestMapping("/api/t05/spaces/{space}")
@ConditionalOnProperty(name = "gewu.t05.enabled", havingValue = "true")
public final class InstallationController {
  private final InstallationService service;
  private final TestIdentityRealm identities;
  private final Clock clock;
  private final TransportJsonCodec codec = new TransportJsonCodec();

  public InstallationController(
      InstallationService service, TestIdentityRealm identities, Clock clock) {
    this.service = service;
    this.identities = identities;
    this.clock = clock;
  }

  private TestIdentityRealm.Authentication auth(
      HttpServletRequest r, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Content-Type-Options", "nosniff");
    return identities.authenticate(
        r.getHeader("Authorization"), r.getHeader("X-Gewu-Service-Authorization"), clock.instant());
  }

  @PostMapping(value = "/installations", produces = "application/json")
  public String install(
      @PathVariable String space, HttpServletRequest r, HttpServletResponse response)
      throws IOException {
    var auth = auth(r, response);
    var body = body(r, "requestId", "sourceOperationId", "packageDigest");
    var result =
        service.install(
            auth,
            space,
            body.get("requestId"),
            body.get("sourceOperationId"),
            new PackageDigest(body.get("packageDigest")));
    response.setStatus(202);
    return codec.write(result);
  }

  @GetMapping(value = "/installations/{operation}", produces = "application/json")
  public String query(
      @PathVariable String space,
      @PathVariable String operation,
      HttpServletRequest r,
      HttpServletResponse response) {
    return codec.write(service.query(auth(r, response), space, operation));
  }

  @GetMapping(value = "/requests/{request}", produces = "application/json")
  public String byRequest(
      @PathVariable String space,
      @PathVariable String request,
      HttpServletRequest r,
      HttpServletResponse response) {
    return codec.write(service.byRequest(auth(r, response), space, request));
  }

  @GetMapping(value = "/catalog/{digest}", produces = "application/json")
  public String catalog(
      @PathVariable String space,
      @PathVariable String digest,
      HttpServletRequest r,
      HttpServletResponse response) {
    return codec.write(service.catalog(auth(r, response), space, new PackageDigest(digest)));
  }

  @GetMapping("/operator-access")
  public InstallationService.Access access(@PathVariable String space,
      HttpServletRequest request, HttpServletResponse response) {
    return service.access(auth(request, response), space);
  }

  @GetMapping("/catalog")
  public InstallationService.Page<InstallationService.CatalogItem> catalogPage(
      @PathVariable String space, HttpServletRequest request, HttpServletResponse response) {
    var identity = auth(request, response);
    var page = page(request);
    return service.catalogPage(identity, space, page.after(), page.limit());
  }

  @GetMapping(value = "/catalog/{digest}/descriptor", produces = "application/json")
  public String descriptor(
      @PathVariable String space,
      @PathVariable String digest,
      HttpServletRequest request,
      HttpServletResponse response) {
    return new ManifestJsonCodec()
        .write(service.descriptor(auth(request, response), space, new PackageDigest(digest)));
  }

  @GetMapping("/installations/{operation}/attempts")
  public InstallationService.Page<
          io.gewu.platform.packages.installation.domain.InstallationStore.AttemptSummary>
      attempts(
          @PathVariable String space,
          @PathVariable String operation,
          HttpServletRequest request,
          HttpServletResponse response) {
    var identity = auth(request, response);
    var page = page(request);
    return service.attempts(identity, space, operation, page.after(), page.limit());
  }

  @GetMapping(
      value = "/installations/{operation}/attempts/{attempt}/report",
      produces = "application/json")
  public String historicalReport(
      @PathVariable String space,
      @PathVariable String operation,
      @PathVariable String attempt,
      HttpServletRequest request,
      HttpServletResponse response) {
    return codec.write(service.attemptReport(auth(request, response), space, operation, attempt));
  }

  private record PageArguments(String after, int limit) {}

  private static PageArguments page(HttpServletRequest request) {
    for (var entry : request.getParameterMap().entrySet()) {
      if (!Set.of("after", "limit").contains(entry.getKey()) || entry.getValue().length != 1)
        throw new IllegalArgumentException("unknown or repeated page argument");
    }
    String after = request.getParameter("after"), limitText = request.getParameter("limit");
    if (after != null) new Identity(after);
    if (limitText != null && !limitText.matches("[1-9][0-9]?"))
      throw new IllegalArgumentException("invalid page limit");
    int limit = limitText == null ? 20 : Integer.parseInt(limitText);
    if (limit > 50) throw new IllegalArgumentException("page limit exceeded");
    return new PageArguments(after, limit);
  }

  @GetMapping(value = "/installations/{operation}/report", produces = "application/json")
  public String report(
      @PathVariable String space,
      @PathVariable String operation,
      HttpServletRequest r,
      HttpServletResponse response) {
    return codec.write(service.report(auth(r, response), space, operation));
  }

  @GetMapping("/installations/{operation}/resources")
  public InstallationService.ResourceStatus resources(
      @PathVariable String space,
      @PathVariable String operation,
      HttpServletRequest r,
      HttpServletResponse response) {
    return service.resources(auth(r, response), space, operation);
  }

  @PostMapping("/installations/{operation}/cancel")
  public InstallationService.ControlReceipt cancel(
      @PathVariable String space,
      @PathVariable String operation,
      HttpServletRequest r,
      HttpServletResponse response)
      throws IOException {
    var auth = auth(r, response);
    var body = body(r, "requestId", "expectedGeneration", "reason");
    var result =
        service.cancel(
            auth,
            space,
            operation,
            body.get("requestId"),
            generation(body.get("expectedGeneration")),
            body.get("reason"));
    response.setStatus(202);
    return result;
  }

  @PostMapping("/installations/{operation}/revalidate")
  public InstallationService.ControlReceipt revalidate(
      @PathVariable String space,
      @PathVariable String operation,
      HttpServletRequest r,
      HttpServletResponse response)
      throws IOException {
    var auth = auth(r, response);
    var body = body(r, "requestId", "previousAttemptId", "expectedGeneration", "reason");
    var result =
        service.revalidate(
            auth,
            space,
            operation,
            body.get("requestId"),
            body.get("previousAttemptId"),
            generation(body.get("expectedGeneration")),
            body.get("reason"));
    response.setStatus(202);
    return result;
  }

  @GetMapping("/cancel-requests/{request}")
  public InstallationService.ControlReceipt cancelQuery(
      @PathVariable String space,
      @PathVariable String request,
      HttpServletRequest r,
      HttpServletResponse response) {
    return service.cancelQuery(auth(r, response), space, request);
  }

  @GetMapping("/revalidation-requests/{request}")
  public InstallationService.ControlReceipt revalidationQuery(
      @PathVariable String space,
      @PathVariable String request,
      HttpServletRequest r,
      HttpServletResponse response) {
    return service.revalidationQuery(auth(r, response), space, request);
  }

  private static long generation(String text) {
    return Long.parseLong(new Revision(text).value());
  }

  private static Map<String, String> body(HttpServletRequest r, String... fields)
      throws IOException {
    byte[] bytes = r.getInputStream().readNBytes(65537);
    if (bytes.length > 65536) throw new AdmissionException("REQUEST_LIMIT", 413);
    var declaration = new LinkedHashMap<String, ValueType.FieldSpec>();
    for (String field : fields)
      declaration.put(field, new ValueType.FieldSpec(ValueType.Primitive.STRING, true));
    var value =
        (PublicValue.ObjectValue)
            new PublicValueJsonCodec()
                .decode(
                    new String(bytes, StandardCharsets.UTF_8),
                    new ValueType.ObjectType(declaration));
    var result = new LinkedHashMap<String, String>();
    value.values().forEach((k, v) -> result.put(k, ((PublicValue.TextValue) v).value()));
    return result;
  }

  @ExceptionHandler(Exception.class)
  public void failure(Exception e, HttpServletResponse response) throws IOException {
    if (response.isCommitted()) throw new IOException("RESPONSE_INTERRUPTED");
    int status = 503;
    String code = "PERSISTENCE_RESULT_UNKNOWN";
    if (e instanceof AdmissionException a) {
      status = a.status();
      code = a.code();
    } else if (e instanceof IllegalArgumentException || e instanceof WireException) {
      status = 400;
      code = "INVALID_REQUEST";
    }
    response.setStatus(status);
    response.setContentType("application/json");
    response.setCharacterEncoding("UTF-8");
    response.setHeader("Cache-Control", "no-store");
    response
        .getWriter()
        .write(
            codec.write(
                new Diagnostic(
                    code,
                    Diagnostic.Severity.ERROR,
                    Diagnostic.Phase.CONTRACT,
                    new Diagnostic.Location(null, null, null),
                    "Request not completed; query the original request when outcome is unknown",
                    null,
                    status == 503,
                    null)));
  }
}
