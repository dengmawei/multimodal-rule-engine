package io.gewu.platform.packages.references.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.references.application.GraphReferenceService;
import io.gewu.platform.packages.references.domain.GraphReferenceStore;
import jakarta.servlet.http.*;
import java.io.*;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/packages/spaces/{space}")
@ConditionalOnProperty(name="gewu.graph-references.enabled", havingValue="true")
public final class GraphReferenceController {
  private final GraphReferenceService service;
  private final TestIdentityRealm identities;
  private final Clock clock;
  public GraphReferenceController(GraphReferenceService service, TestIdentityRealm identities, Clock clock) {
    this.service = service; this.identities = identities; this.clock = clock;
  }
  private static void headers(HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store"); response.setHeader("Referrer-Policy", "no-referrer");
    response.setHeader("X-Content-Type-Options", "nosniff");
  }
  private static void boundary(HttpServletRequest request, HttpServletResponse response) {
    headers(response);
    if (request.getQueryString() != null) throw new AdmissionException("INVALID_REQUEST", 400);
  }
  private TestIdentityRealm.Authentication auth(HttpServletRequest request, HttpServletResponse response) {
    boundary(request, response);
    return identities.authenticate(request.getHeader("Authorization"), request.getHeader("X-Gewu-Service-Authorization"), clock.instant());
  }
  private TestIdentityRealm.Account serviceAuth(HttpServletRequest request, HttpServletResponse response) throws IOException {
    boundary(request, response);
    if (request.getInputStream().read() != -1) throw new AdmissionException("INVALID_REQUEST", 400);
    return identities.authenticateService(request.getHeader("X-Gewu-Service-Authorization"), clock.instant());
  }
  @PostMapping("/graph-references")
  public GraphReferenceService.Receipt acquire(@PathVariable String space, HttpServletRequest request, HttpServletResponse response) throws IOException {
    var auth = auth(request, response);
    var input = ReferenceRequestBody.strings(request,"referenceId","requestId","graphId","packageDigest","operatorType","expectedGeneration");
    var row = service.acquire(auth, space, new GraphReferenceStore.Acquire(input.get("referenceId"), input.get("requestId"),
        input.get("graphId"), input.get("packageDigest"), input.get("operatorType"), Long.parseLong(new Revision(input.get("expectedGeneration")).value())));
    response.setStatus(201); return row;
  }
  /** ??????????????????????? ID ??????? graphId ??? */
  @PostMapping("/plan-references")
  public GraphReferenceService.Receipt acquirePlan(@PathVariable String space, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    var who = auth(request, response);
    var input = ReferenceRequestBody.strings(request, "referenceId", "requestId", "planId",
        "packageDigest", "operatorType", "expectedGeneration", "validationAttemptId");
    var command = new GraphReferenceStore.Acquire(input.get("referenceId"), input.get("requestId"),
        input.get("planId"), input.get("packageDigest"), input.get("operatorType"),
        Long.parseLong(new Revision(input.get("expectedGeneration")).value()), input.get("validationAttemptId"));

    var receipt = service.acquire(who, space, command);
    response.setStatus(201);
    return receipt;
  }

  @PostMapping("/graph-authorizations")
  public GraphReferenceService.Authorization authorize(@PathVariable String space, HttpServletRequest request, HttpServletResponse response) throws IOException {
    var auth = auth(request, response);
    if (request.getInputStream().read() != -1) throw new AdmissionException("INVALID_REQUEST", 400);
    return service.authorize(auth, space);
  }
  @GetMapping("/graph-reference-requests/{requestId}")
  public GraphReferenceService.Receipt query(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    return service.byRequest(auth(request, response), space, requestId);
  }

  @PostMapping("/debug-authorizations/{purpose}")
  public GraphReferenceService.Authorization authorizeDebug(@PathVariable String space, @PathVariable String purpose,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var actor = auth(request, response);
    if (request.getInputStream().read() != -1 || !java.util.Set.of("session", "samples").contains(purpose)) {
      throw new AdmissionException("INVALID_REQUEST", 400);
    }
    return service.authorizeDebug(actor, space, purpose.equals("samples"));
  }
  @GetMapping("/graph-references/{referenceId}")
  public GraphReferenceService.Receipt get(@PathVariable String space, @PathVariable String referenceId,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    return service.get(serviceAuth(request, response), space, referenceId);
  }
  @PostMapping("/graph-references/{referenceId}/close")
  public GraphReferenceStore.CloseReceipt close(@PathVariable String space, @PathVariable String referenceId,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    return service.close(serviceAuth(request, response), space, referenceId);
  }
  @ExceptionHandler(Exception.class)
  public void failure(Exception error, HttpServletResponse response) throws IOException {
    if (response.isCommitted()) throw new IOException("RESPONSE_INTERRUPTED");
    int status = 503; String code = "GRAPH_REFERENCE_RESULT_UNKNOWN";
    if (error instanceof AdmissionException known) { status = known.status(); code = known.code(); }
    else if (error instanceof IllegalArgumentException || error instanceof WireException) { status = 400; code = "INVALID_REQUEST"; }
    headers(response); response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
    response.getWriter().write(new TransportJsonCodec().write(new Diagnostic(code, Diagnostic.Severity.ERROR,
        Diagnostic.Phase.CONTRACT, new Diagnostic.Location(null,null,null),
        "Graph reference request not completed; query original responsibility if outcome is unknown", null, status == 503, null)));
  }
}
