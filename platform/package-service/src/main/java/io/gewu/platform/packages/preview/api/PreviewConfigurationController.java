package io.gewu.platform.packages.preview.api;

import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.preview.application.PreviewConfigurationService;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/t07/spaces/{space}/previews/{grant}")
@ConditionalOnProperty(name="gewu.t06.enabled",havingValue="true")
public final class PreviewConfigurationController extends PreviewHttpBoundary {
  private final PreviewConfigurationService service;
  private final TestIdentityRealm identities;
  private final Clock clock;
  public PreviewConfigurationController(PreviewConfigurationService service,TestIdentityRealm identities,Clock clock) {
    this.service=service;this.identities=identities;this.clock=clock;
  }
  @GetMapping("/configuration-schema")
  public java.util.Map<String,String> schema(@PathVariable String space, @PathVariable String grant,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    headers(response);
    var auth = identities.authenticate(request.getHeader("Authorization"),
        request.getHeader("X-Gewu-Service-Authorization"), clock.instant());
    return service.schema(auth, space, grant);
  }

  @PostMapping("/configuration-checks")
  public PreviewConfigurationService.Result validate(@PathVariable String space,@PathVariable String grant,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    headers(response);
    var auth=identities.authenticate(request.getHeader("Authorization"),request.getHeader("X-Gewu-Service-Authorization"),clock.instant());
    if(request.getQueryString()!=null) throw new io.gewu.platform.packages.admission.AdmissionException("INVALID_REQUEST",400);
    var body=body(request,"requestId","sessionId","pageInstanceId","packageDigest","editRevision","contextRevision","configJson");
    return service.validate(auth,space,grant,new PreviewConfigurationService.Request(body.get("requestId"),body.get("sessionId"),
        body.get("pageInstanceId"),body.get("packageDigest"),body.get("editRevision"),body.get("contextRevision"),body.get("configJson")));
  }
}
