package io.gewu.platform.packages.preview.api;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.preview.application.*;
import io.gewu.platform.packages.preview.domain.PreviewGrantStore;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/t06/spaces/{space}")
@ConditionalOnProperty(name="gewu.t06.enabled", havingValue="true")
public final class PreviewController extends PreviewHttpBoundary {
  private final PreviewGrantService service;
  private final PreviewAccessService access;
  private final TestIdentityRealm identities;
  private final Clock clock;
  public PreviewController(PreviewGrantService service, PreviewAccessService access, TestIdentityRealm identities, Clock clock) {
    this.service = service; this.access = access; this.identities = identities; this.clock = clock;
  }
  private TestIdentityRealm.Authentication auth(HttpServletRequest request, HttpServletResponse response) {
    headers(response);
    return identities.authenticate(request.getHeader("Authorization"), request.getHeader("X-Gewu-Service-Authorization"), clock.instant());
  }
  @PostMapping("/previews")
  public PreviewGrantService.Receipt open(@PathVariable String space, HttpServletRequest request, HttpServletResponse response) throws IOException {
    var auth = auth(request, response);
    var body = body(request, "grantId", "requestId", "sessionId", "pageInstanceId", "packageDigest", "expectedGeneration");
    var result = service.open(auth, space, new PreviewGrantStore.Open(body.get("grantId"), body.get("requestId"),
        body.get("sessionId"), body.get("pageInstanceId"), body.get("packageDigest"), Long.parseLong(new Revision(body.get("expectedGeneration")).value())));
    response.setStatus(201); return result;
  }
  @PostMapping("/preview-authorizations")
  public PreviewGrantService.Authorization authorize(@PathVariable String space, HttpServletRequest request, HttpServletResponse response) {
    return service.authorize(auth(request, response), space);
  }
  @GetMapping("/preview-requests/{requestId}")
  public PreviewGrantService.Receipt query(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    return service.query(auth(request, response), space, requestId);
  }
  @PostMapping("/previews/{grant}/close")
  public PreviewAccessService.CloseReceipt close(@PathVariable String space, @PathVariable String grant,
      HttpServletRequest request, HttpServletResponse response) {
    headers(response);
    var service = identities.authenticateService(request.getHeader("X-Gewu-Service-Authorization"), clock.instant());
    var result = access.close(service, space, grant);
    response.setStatus(result.resourceReadsPending() ? 202 : 200); return result;
  }
}
