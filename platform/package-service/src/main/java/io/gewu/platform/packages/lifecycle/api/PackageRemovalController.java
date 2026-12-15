package io.gewu.platform.packages.lifecycle.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.lifecycle.application.PackageRemovalService;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/** HTTP 202 仅证明移除责任接纳；客户端通过原请求或操作查询排空、删除与墓碑。 */
@RestController
@RequestMapping("/api/t08/spaces/{space}")
@ConditionalOnProperty(name="gewu.package-removal.enabled",havingValue="true")
public final class PackageRemovalController {
  private final PackageRemovalService service;private final TestIdentityRealm identities;private final Clock clock;
  public PackageRemovalController(PackageRemovalService service,TestIdentityRealm identities,Clock clock){this.service=service;this.identities=identities;this.clock=clock;}
  private TestIdentityRealm.Authentication auth(HttpServletRequest request,HttpServletResponse response){
    headers(response);if(request.getQueryString()!=null)throw new IllegalArgumentException("query not allowed");
    return identities.authenticate(request.getHeader("Authorization"),request.getHeader("X-Gewu-Service-Authorization"),clock.instant());
  }
  @PostMapping("/catalog/{digest}/remove")
  public PackageRemovalService.Receipt remove(@PathVariable String space,@PathVariable String digest,HttpServletRequest request,HttpServletResponse response) throws IOException {
    var who=auth(request,response);var values=body(request);String generation=values.get("expectedGeneration");
    if(!generation.matches("0|[1-9][0-9]{0,18}"))throw new IllegalArgumentException("invalid generation");
    var result=service.accept(who,space,values.get("requestId"),new PackageDigest(digest),Long.parseLong(generation),values.get("reason"));
    response.setStatus(202);return result;
  }
  @GetMapping("/removal-requests/{requestId}")
  public PackageRemovalService.Receipt byRequest(@PathVariable String space,@PathVariable String requestId,HttpServletRequest request,HttpServletResponse response){
    return service.byRequest(auth(request,response),space,requestId);
  }
  @GetMapping("/removals/{operationId}")
  public PackageRemovalService.Receipt get(@PathVariable String space,@PathVariable String operationId,HttpServletRequest request,HttpServletResponse response){
    return service.get(auth(request,response),space,operationId);
  }
  private static Map<String,String> body(HttpServletRequest request) throws IOException {
    byte[] bytes=request.getInputStream().readNBytes(65537);if(bytes.length>65536)throw new AdmissionException("REQUEST_LIMIT",413);
    String json;try{json=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
    catch(CharacterCodingException invalid){throw new AdmissionException("INVALID_REQUEST",400);}
    var fields=new LinkedHashMap<String,ValueType.FieldSpec>();for(String key:List.of("requestId","expectedGeneration","reason"))fields.put(key,new ValueType.FieldSpec(ValueType.Primitive.STRING,true));
    var values=(PublicValue.ObjectValue)new PublicValueJsonCodec().decode(json,new ValueType.ObjectType(fields));
    var result=new LinkedHashMap<String,String>();values.values().forEach((key,value)->result.put(key,((PublicValue.TextValue)value).value()));return result;
  }
  private static void headers(HttpServletResponse response){response.setHeader("Cache-Control","no-store");response.setHeader("X-Content-Type-Options","nosniff");}
  @ExceptionHandler(Exception.class) public void failure(Exception error,HttpServletResponse response) throws IOException {
    if(response.isCommitted())throw new IOException("RESPONSE_INTERRUPTED");
    int status=503;String code="REMOVAL_RESULT_UNKNOWN";
    if(error instanceof AdmissionException rejected){status=rejected.status();code=rejected.code();}
    else if(error instanceof IllegalArgumentException||error instanceof WireException){status=400;code="INVALID_REQUEST";}
    headers(response);response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
    response.getWriter().write(new TransportJsonCodec().write(new Diagnostic(code,Diagnostic.Severity.ERROR,Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null,null,null),"Removal not completed; query original request for uncertain results",null,status==503,null)));
  }
}
