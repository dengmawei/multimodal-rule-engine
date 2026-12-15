package io.gewu.platform.workbench.preview.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.workbench.preview.application.PreviewSessionService;
import io.gewu.platform.workbench.preview.application.PreviewConfigCheck;
import io.gewu.platform.workbench.preview.domain.PreviewException;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workbench/spaces/{space}")
@ConditionalOnProperty(name="gewu.t06.workbench-enabled",havingValue="true")
public final class PreviewSessionController {
  private final PreviewSessionService service;
  private final WorkbenchPreviewOrigins origins;
  public PreviewSessionController(PreviewSessionService service, WorkbenchPreviewOrigins origins) { this.service=service; this.origins=origins; }
  private static void headers(HttpServletResponse response) {
    response.setHeader("Cache-Control","no-store"); response.setHeader("Referrer-Policy","no-referrer");
    response.setHeader("X-Content-Type-Options","nosniff");
  }
  private static String bearer(HttpServletRequest request,HttpServletResponse response) {
    headers(response);
    if (request.getQueryString()!=null) throw new PreviewException("INVALID_REQUEST",400);
    String value=request.getHeader("Authorization");
    if (value==null || !value.matches("Bearer [A-Za-z0-9_-]{32,256}")) throw new PreviewException("UNAUTHENTICATED",401);
    return value;
  }
  private static Map<String,String> body(HttpServletRequest request,String... names) throws IOException {
    byte[] bytes=request.getInputStream().readNBytes(65537);
    if (bytes.length>65536) throw new PreviewException("REQUEST_LIMIT",413);
    var fields=new LinkedHashMap<String,ValueType.FieldSpec>();
    for (String field:names) fields.put(field,new ValueType.FieldSpec(ValueType.Primitive.STRING,true));
    String json;
    try{json=StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();}
    catch(java.nio.charset.CharacterCodingException invalid){throw new PreviewException("INVALID_REQUEST",400);}
    var object=(PublicValue.ObjectValue)new PublicValueJsonCodec().decode(json,new ValueType.ObjectType(fields));
    var result=new LinkedHashMap<String,String>();
    object.values().forEach((key,value)->result.put(key,((PublicValue.TextValue)value).value())); return result;
  }
  private PreviewSessionResponse result(PreviewSessionService.View view,HttpServletResponse response,boolean mutation) {
    var result=PreviewSessionResponse.from(view,origins);
    if (mutation) response.setStatus(result.phase().equals("CLOSED") || result.resourceAccess().equals("READY") ? 200 : 202);
    return result;
  }
  @PostMapping("/preview-sessions")
  public PreviewSessionResponse create(@PathVariable String space,HttpServletRequest request,HttpServletResponse response) throws IOException {
    var auth=bearer(request,response); var input=body(request,"requestId","packageDigest","expectedGeneration");
    new Identity(input.get("requestId")); new PackageDigest(input.get("packageDigest"));
    long generation=Long.parseLong(new Revision(input.get("expectedGeneration")).value());
    return result(service.create(auth,space,input.get("requestId"),input.get("packageDigest"),generation),response,true);
  }
  @GetMapping("/preview-session-requests/{requestId}")
  public PreviewSessionResponse query(@PathVariable String space,@PathVariable String requestId,HttpServletRequest request,HttpServletResponse response) {
    return result(service.byRequest(bearer(request,response),space,requestId),response,false);
  }
  @GetMapping("/preview-sessions/{session}")
  public PreviewSessionResponse get(@PathVariable String space,@PathVariable String session,HttpServletRequest request,HttpServletResponse response) {
    return result(service.get(bearer(request,response),space,session),response,false);
  }
  @PostMapping("/preview-sessions/{session}/prepare")
  public PreviewSessionResponse prepare(@PathVariable String space,@PathVariable String session,HttpServletRequest request,HttpServletResponse response) {
    return result(service.prepare(bearer(request,response),space,session),response,true);
  }
  @PostMapping("/preview-sessions/{session}/close")
  public PreviewSessionResponse close(@PathVariable String space,@PathVariable String session,HttpServletRequest request,HttpServletResponse response) {
    return result(service.close(bearer(request,response),space,session),response,true);
  }
  @GetMapping("/preview-sessions/{session}/configuration-schema")
  public Map<String,String> schema(@PathVariable String space, @PathVariable String session,
      HttpServletRequest request, HttpServletResponse response) {
    return service.configurationSchema(bearer(request, response), space, new Identity(session).value());
  }

  @PostMapping("/preview-sessions/{session}/configuration-checks")
  public Map<String,String> validateConfiguration(@PathVariable String space,@PathVariable String session,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    var auth=bearer(request,response);
    var input=body(request,"requestId","pageInstanceId","nodeId","packageDigest","editRevision","contextRevision","configJson");
    return service.validateConfiguration(auth,space,session,new PreviewConfigCheck(input.get("requestId"),input.get("pageInstanceId"),
        input.get("nodeId"),input.get("packageDigest"),input.get("editRevision"),input.get("contextRevision"),input.get("configJson")));
  }
  @ExceptionHandler(Exception.class)
  public void failure(Exception error,HttpServletResponse response) throws IOException {
    if (response.isCommitted()) throw new IOException("RESPONSE_INTERRUPTED");
    int status=503; String code="PREVIEW_RESULT_UNKNOWN";
    if (error instanceof PreviewException known) { status=known.status(); code=known.code(); }
    else if (error instanceof IllegalArgumentException || error instanceof WireException) { status=400; code="INVALID_REQUEST"; }
    headers(response); response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
    response.getWriter().write(new TransportJsonCodec().write(new Diagnostic(code,Diagnostic.Severity.ERROR,Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null,null,null),"Preview request not completed; query original responsibility when outcome is unknown",null,status==503,null)));
  }
}
