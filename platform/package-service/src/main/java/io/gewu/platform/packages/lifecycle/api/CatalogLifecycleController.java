package io.gewu.platform.packages.lifecycle.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.installation.domain.VersionDecision;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.lifecycle.application.CatalogLifecycleService;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/t08/spaces/{space}")
@ConditionalOnProperty(name="gewu.t08.enabled",havingValue="true")
public final class CatalogLifecycleController {
  private final CatalogLifecycleService service;
  private final TestIdentityRealm identities;
  private final Clock clock;
  public CatalogLifecycleController(CatalogLifecycleService service,TestIdentityRealm identities,Clock clock){this.service=service;this.identities=identities;this.clock=clock;}
  private TestIdentityRealm.Authentication auth(HttpServletRequest request,HttpServletResponse response){
    headers(response);if(request.getQueryString()!=null)throw new IllegalArgumentException("query not allowed");
    return identities.authenticate(request.getHeader("Authorization"),request.getHeader("X-Gewu-Service-Authorization"),clock.instant());
  }
  @PostMapping("/catalog/{digest}/versions/{action}")
  public CatalogLifecycleService.VersionReceipt decide(@PathVariable String space, @PathVariable String digest, @PathVariable String action,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var who = auth(request, response);
    var values = body(request);
    var generation = new Revision(values.get("expectedGeneration"));

    return service.decide(who, space, values.get("requestId"), new PackageDigest(digest),
        Long.parseLong(generation.value()), VersionDecision.Action.valueOf(action), values.get("reason"));
  }

  @PostMapping("/catalog/{digest}/disable")
  public CatalogLifecycleService.Receipt disable(@PathVariable String space,@PathVariable String digest,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    var who=auth(request,response);var values=body(request);
    String generation=values.get("expectedGeneration");
    if(!generation.matches("0|[1-9][0-9]{0,18}"))throw new IllegalArgumentException("invalid generation");
    return service.disable(who,space,values.get("requestId"),new PackageDigest(digest),Long.parseLong(generation),values.get("reason"));
  }
  @GetMapping("/action-requests/{requestId}")
  public CatalogLifecycleService.Receipt query(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request,HttpServletResponse response){return service.byRequest(auth(request,response),space,requestId);}
  private static Map<String,String> body(HttpServletRequest request) throws IOException {
    byte[] bytes=request.getInputStream().readNBytes(65537);if(bytes.length>65536)throw new AdmissionException("REQUEST_LIMIT",413);
    String json;
    try {json=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
    catch(CharacterCodingException invalid){throw new AdmissionException("INVALID_REQUEST",400);}
    var fields=new LinkedHashMap<String,ValueType.FieldSpec>();
    for(String name:List.of("requestId","expectedGeneration","reason"))fields.put(name,new ValueType.FieldSpec(ValueType.Primitive.STRING,true));
    var value=(PublicValue.ObjectValue)new PublicValueJsonCodec().decode(json,new ValueType.ObjectType(fields));
    var result=new LinkedHashMap<String,String>();value.values().forEach((key,item)->result.put(key,((PublicValue.TextValue)item).value()));return result;
  }
  private static void headers(HttpServletResponse response){response.setHeader("Cache-Control","no-store");response.setHeader("X-Content-Type-Options","nosniff");}
  @ExceptionHandler(Exception.class)
  public void failure(Exception error,HttpServletResponse response) throws IOException {
    if(response.isCommitted())throw new IOException("RESPONSE_INTERRUPTED");
    int status=503;String code="CATALOG_ACTION_RESULT_UNKNOWN";
    if(error instanceof AdmissionException rejected){status=rejected.status();code=rejected.code();}
    else if(error instanceof IllegalArgumentException||error instanceof WireException){status=400;code="INVALID_REQUEST";}
    headers(response);response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
    response.getWriter().write(new TransportJsonCodec().write(new Diagnostic(code,Diagnostic.Severity.ERROR,Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null,null,null),"Catalog action not completed; query original request when outcome is unknown",null,status==503,null)));
  }
}
