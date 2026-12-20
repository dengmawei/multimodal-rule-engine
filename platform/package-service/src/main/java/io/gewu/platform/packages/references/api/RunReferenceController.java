package io.gewu.platform.packages.references.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.json.WireException;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.references.application.RunReferenceService;
import io.gewu.platform.packages.references.domain.RunReferenceStore;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/package-runs/spaces/{space}")
@ConditionalOnProperty(name="gewu.run-references.enabled",havingValue="true")
public final class RunReferenceController {
  private final RunReferenceService service;
  private final TestIdentityRealm identities;
  private final Clock clock;
  private final TransportJsonCodec codec=new TransportJsonCodec();

  public RunReferenceController(RunReferenceService service,TestIdentityRealm identities,Clock clock) {
    this.service=service; this.identities=identities; this.clock=clock;
  }

  @PostMapping("/authorizations")
  public RunReferenceService.Authorization authorize(@PathVariable String space,HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    noBody(request);
    return service.authorize(user(request,response),space);
  }

  @PostMapping("/authorizations/debug")
  public RunReferenceService.Authorization authorizeDebug(@PathVariable String space, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    noBody(request);
    return service.authorizeDebug(user(request,response), space);
  }

  @PostMapping("/authorizations/observation")
  public RunReferenceService.Authorization authorizeObservation(@PathVariable String space,HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    noBody(request);
    return service.authorizeObservation(user(request,response),space);
  }

  @PostMapping("/authorizations/sample-results")
  public RunReferenceService.Authorization authorizeSampleResults(@PathVariable String space,HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    noBody(request);
    return service.authorizeSampleResults(user(request,response),space);
  }

  @PostMapping("/authorizations/acquisition/{action:read|write}")
  public RunReferenceService.Authorization acquisition(
      @PathVariable String space, @PathVariable String action,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    noBody(request);
    return service.authorizeAcquisition(user(request, response), space, "write".equals(action));
  }

  @PostMapping("/authorizations/assets")
  public RunReferenceService.AssetAuthorization assets(
      @PathVariable String space, HttpServletRequest request, HttpServletResponse response) throws IOException {
    noBody(request);
    return service.authorizeAssets(user(request, response), space);
  }

  @PostMapping("/references")
  public RunReferenceService.Receipt acquire(@PathVariable String space,HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    return acquire(space, request, response, false);
  }

  @PostMapping("/debug-references")
  public RunReferenceService.Receipt acquireDebug(@PathVariable String space,HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    return acquire(space, request, response, true);
  }

  private RunReferenceService.Receipt acquire(String space, HttpServletRequest request,
      HttpServletResponse response, boolean debug) throws IOException {
    var actor=user(request,response);
    var input=ReferenceRequestBody.strings(request,"referenceId","requestId","runId","runSpecFingerprint",
        "packageDigest","operatorType","expectedGeneration","expectedValidationAttemptId");
    var command=new RunReferenceStore.Acquire(input.get("referenceId"),input.get("requestId"),input.get("runId"),
        input.get("runSpecFingerprint"),input.get("packageDigest"),input.get("operatorType"),
        Long.parseLong(new Revision(input.get("expectedGeneration")).value()),input.get("expectedValidationAttemptId"));
    var result=debug ? service.acquireDebug(actor,space,command) : service.acquire(actor,space,command);
    response.setStatus(201);
    return result;
  }

  @GetMapping("/requests/{requestId}")
  public RunReferenceService.Receipt query(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    noBody(request);
    return service.query(user(request,response),space,requestId);
  }

  @GetMapping("/references/{referenceId}")
  public RunReferenceService.Receipt get(@PathVariable String space,@PathVariable String referenceId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    return service.get(controller(request,response),space,referenceId);
  }

  @PostMapping("/references/{referenceId}/close")
  public RunReferenceStore.CloseReceipt close(@PathVariable String space,@PathVariable String referenceId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    return service.close(controller(request,response),space,referenceId);
  }

  @PostMapping("/references/{referenceId}/recovery-references")
  public RunReferenceService.RecoveryReceipt protectRecovery(@PathVariable String space,@PathVariable String referenceId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    var actor=controllerIdentity(request,response);
    var fields=ReferenceRequestBody.strings(request,"referenceId","checkpointId","runId","runSpecFingerprint");
    var proof=service.protectRecovery(actor,space,referenceId,new RunReferenceStore.ProtectRecovery(fields.get("referenceId"),
        fields.get("checkpointId"),fields.get("runId"),fields.get("runSpecFingerprint")));
    response.setStatus(201);
    return proof;
  }

  @GetMapping("/recovery-references/{referenceId}")
  public RunReferenceService.RecoveryReceipt getRecovery(@PathVariable String space,@PathVariable String referenceId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    return service.getRecovery(controller(request,response),space,referenceId);
  }

  @PostMapping("/recovery-references/{referenceId}/release")
  public RunReferenceService.RecoveryReceipt releaseRecovery(@PathVariable String space,@PathVariable String referenceId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    return service.releaseRecovery(controller(request,response),space,referenceId);
  }

  @PostMapping("/recovery-references/{recoveryId}/run-references")
  public RunReferenceService.Receipt acquireRecovered(@PathVariable String space,@PathVariable String recoveryId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    var actor=user(request,response);
    var input=ReferenceRequestBody.strings(request,"referenceId","requestId","runId","checkpointId","runSpecFingerprint");
    var command=new RunReferenceStore.AcquireRecovered(input.get("referenceId"),input.get("requestId"),input.get("runId"),
        input.get("checkpointId"),input.get("runSpecFingerprint"));
    var result=service.acquireRecovered(actor,space,recoveryId,command);
    response.setStatus(201);
    return result;
  }

  @GetMapping("/recovery-references/{recoveryId}/run-references/{referenceId}")
  public RunReferenceService.Receipt getRecovered(@PathVariable String space,@PathVariable String recoveryId,
      @PathVariable String referenceId,HttpServletRequest request,HttpServletResponse response) throws IOException {
    return service.getRecovered(controller(request,response),space,recoveryId,referenceId);
  }

  private TestIdentityRealm.Authentication user(HttpServletRequest request,HttpServletResponse response) {
    boundary(request,response);
    return identities.authenticate(request.getHeader("Authorization"),request.getHeader("X-Gewu-Service-Authorization"),clock.instant());
  }

  private TestIdentityRealm.Account controller(HttpServletRequest request,HttpServletResponse response) throws IOException {
    noBody(request);
    return controllerIdentity(request,response);
  }

  private TestIdentityRealm.Account controllerIdentity(HttpServletRequest request,HttpServletResponse response) {
    boundary(request,response);
    if (request.getHeader("Authorization")!=null) throw new AdmissionException("INVALID_REQUEST",400);
    return identities.authenticateService(request.getHeader("X-Gewu-Service-Authorization"),clock.instant());
  }

  private static void noBody(HttpServletRequest request) throws IOException {
    if (request.getInputStream().read()!=-1) throw new AdmissionException("INVALID_REQUEST",400);
  }

  private static void boundary(HttpServletRequest request,HttpServletResponse response) {
    headers(response);
    if (request.getQueryString()!=null) throw new AdmissionException("INVALID_REQUEST",400);
  }

  private static void headers(HttpServletResponse response) {
    response.setHeader("Cache-Control","no-store");
    response.setHeader("Referrer-Policy","no-referrer");
    response.setHeader("X-Content-Type-Options","nosniff");
  }

  @ExceptionHandler(Exception.class)
  public void failure(Exception error,HttpServletResponse response) throws IOException {
    if (response.isCommitted()) throw new IOException("RESPONSE_INTERRUPTED");
    int status=503; String code="RUN_REFERENCE_RESULT_UNKNOWN";
    if (error instanceof AdmissionException known) { status=known.status(); code=known.code(); }
    else if (error instanceof IllegalArgumentException || error instanceof WireException) { status=400; code="INVALID_REQUEST"; }
    headers(response);
    response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
    response.getWriter().write(codec.write(new Diagnostic(code,Diagnostic.Severity.ERROR,Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null,null,null),"Run reference request not completed; query the original responsibility",
        null,status==503,null)));
  }
}
