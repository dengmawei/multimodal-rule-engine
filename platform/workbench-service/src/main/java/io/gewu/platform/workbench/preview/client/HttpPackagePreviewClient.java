package io.gewu.platform.workbench.preview.client;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.preview.application.PackagePreviewClient;
import io.gewu.platform.workbench.preview.application.PreviewConfigCheck;
import io.gewu.platform.workbench.preview.domain.*;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** One bounded HTTP attempt. No redirects, credential persistence, hidden retries or authority cache. */
public final class HttpPackagePreviewClient implements PackagePreviewClient {
  private static final int RESPONSE_LIMIT=65536;
  private final PackageServiceLocator locator;
  private final String actor, serviceBearer;
  private final FeignJsonTransport client;
  private final Duration timeout;
  public HttpPackagePreviewClient(PackageServiceLocator locator, String actor, String serviceBearer, Duration timeout) {
    this.locator=Objects.requireNonNull(locator); this.actor=new Identity(actor).value();
    if (serviceBearer==null || !serviceBearer.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("explicit service credential required");
    if (timeout.toMillis()<50 || timeout.compareTo(Duration.ofSeconds(30))>0) throw new IllegalArgumentException("bounded request timeout required");
    this.serviceBearer=serviceBearer; this.timeout=timeout;
    client=new FeignJsonTransport(timeout);
  }
  public String serviceActor() { return actor; }
  private static String path(String space) { return "/api/t06/spaces/"+new Identity(space).value(); }
  public PreviewIdentity authorize(String bearer, String space) {
    var value=decode(send("POST",path(space)+"/preview-authorizations",bearer,"",Set.of(200)),
        new String[]{"tenantId","orgId","spaceId","actorId","serviceActor","validUntilMillis"},new String[]{"readOnly"},false);
    try {
      var identity=new PreviewIdentity(text(value,"tenantId"),text(value,"orgId"),text(value,"spaceId"),text(value,"actorId"),
          text(value,"serviceActor"),number(value,"validUntilMillis"),bool(value,"readOnly"));
      if (!identity.spaceId().equals(space) || !identity.serviceActor().equals(actor)) throw protocol();
      return identity;
    } catch (IllegalArgumentException invalid) { throw protocol(); }
  }
  public Grant open(String bearer, PreviewSession session) {
    var body=new LinkedHashMap<String,String>();
    body.put("grantId",session.grantId()); body.put("requestId",session.sessionId());
    body.put("sessionId",session.sessionId()); body.put("pageInstanceId",session.pageInstanceId());
    body.put("packageDigest",session.digest()); body.put("expectedGeneration",Long.toString(session.catalogGeneration()));
    return grant(send("POST",path(session.spaceId())+"/previews",bearer,encode(body),Set.of(200,201)),session);
  }
  public Grant query(String bearer, PreviewSession session) {
    return grant(send("GET",path(session.spaceId())+"/preview-requests/"+session.sessionId(),bearer,"",Set.of(200)),session);
  }
  public PreviewSessionStore.CloseProof close(PreviewSession session) {
    if (!session.serviceActor().equals(actor)) throw new PreviewException("SESSION_HOLDER_MISMATCH",403);
    var value=decode(send("POST",path(session.spaceId())+"/previews/"+session.grantId()+"/close",null,"",Set.of(200,202)),
        new String[]{"grantId","state"},new String[]{"resourceReadsPending"},false);
    String grant=text(value,"grantId"), state=text(value,"state"); boolean pending=bool(value,"resourceReadsPending");
    if (!grant.equals(session.grantId()) || !(pending ? state.equals("REVOKED") : Set.of("RELEASED","CLOSED_BEFORE_OPEN").contains(state))) throw protocol();
    return new PreviewSessionStore.CloseProof(grant,state,pending);
  }
  @Override
  public Map<String,String> configurationSchema(String bearer, PreviewSession session) {
    var response = send("GET", "/api/t07/spaces/" + new Identity(session.spaceId()).value()
        + "/previews/" + session.grantId() + "/configuration-schema", bearer, "", Set.of(200));
    var fields = new String[]{"sessionId", "pageInstanceId", "packageDigest", "schemaJson"};
    var value = decode(response, fields, new String[]{}, false);
    if (!session.sessionId().equals(text(value, "sessionId"))
        || !session.pageInstanceId().equals(text(value, "pageInstanceId"))
        || !session.digest().equals(text(value, "packageDigest"))) throw protocol();
    return Map.of("sessionId", session.sessionId(), "pageInstanceId", session.pageInstanceId(),
        "packageDigest", session.digest(), "schemaJson", text(value, "schemaJson"));
  }

  public Map<String,String> validateConfiguration(String bearer,PreviewSession session,PreviewConfigCheck request) {
    var expected=request.packageRequest(session);
    var names=new String[]{"requestId","sessionId","pageInstanceId","packageDigest","editRevision","contextRevision",
        "configDigest","profile","status","keyword","instancePointer","schemaPointer"};
    var value=decode(send("POST","/api/t07/spaces/"+new Identity(session.spaceId()).value()+"/previews/"+session.grantId()+"/configuration-checks",
        bearer,encode(expected),Set.of(200)),names,new String[]{},false);
    var result=new LinkedHashMap<String,String>();for(String name:names) result.put(name,text(value,name));
    for(var entry:expected.entrySet()) if(!entry.getKey().equals("configJson")&&!entry.getValue().equals(result.get(entry.getKey()))) throw protocol();
    if(!request.configDigest().equals(result.get("configDigest"))||!result.get("profile").equals("wp01-preview-schema-1")
        ||!Set.of("VALID","INVALID").contains(result.get("status"))) throw protocol();
    try {
      new Diagnostic.Location(null,result.get("instancePointer"),null);new Diagnostic.Location(null,result.get("schemaPointer"),null);
      if(result.get("status").equals("VALID")) {
        if(!result.get("keyword").isEmpty()||!result.get("instancePointer").isEmpty()||!result.get("schemaPointer").isEmpty()) throw protocol();
      } else if(!result.get("keyword").matches("[A-Za-z][A-Za-z0-9]{0,63}")) throw protocol();
    }catch(IllegalArgumentException invalid){throw protocol();}
    return Map.copyOf(result);
  }
  private Grant grant(String response, PreviewSession session) {
    var value=decode(response,new String[]{"grantId","spaceId","sessionId","pageInstanceId","packageDigest","expiresAtMillis","state","resourceAccess"},
        new String[]{"readOnly"},true);
    try {
      PublicValue credential=value.values().get("resourceCredential");
      var result=new Grant(text(value,"grantId"),text(value,"spaceId"),text(value,"sessionId"),text(value,"pageInstanceId"),
          text(value,"packageDigest"),number(value,"expiresAtMillis"),bool(value,"readOnly"),text(value,"state"),text(value,"resourceAccess"),
          credential instanceof PublicValue.NullValue ? null : ((PublicValue.TextValue)credential).value());
      result.acceptance(session); return result;
    } catch (IllegalArgumentException invalid) { throw protocol(); }
  }
  private String send(String method, String path, String userBearer, String body, Set<Integer> success) {
    if (userBearer!=null && !userBearer.matches("Bearer [A-Za-z0-9_-]{32,256}")) throw new PreviewException("UNAUTHENTICATED",401);
    try {
      var headers = new LinkedHashMap<String, String>();
      headers.put("Accept", "application/json");
      headers.put("Content-Type", "application/json");
      headers.put("X-Gewu-Service-Authorization", "Bearer " + serviceBearer);
      if (userBearer != null) headers.put("Authorization", userBearer);
      var response = client.send(method, locator.origin().resolve(path), headers, body, timeout, RESPONSE_LIMIT);
      String text=new String(response.body(),StandardCharsets.UTF_8);
      if (success.contains(response.statusCode())) return text;
      if (response.statusCode()>=400 && response.statusCode()<500) {
        String code="PACKAGE_HTTP_REJECTED";
        try {
          var diagnostic=new TransportJsonCodec().read(text,Diagnostic.class);
          if (diagnostic.code().matches("[A-Z][A-Z0-9_]{0,63}")) code=diagnostic.code();
        } catch (RuntimeException ignored) { /* no upstream message or HTML crosses the boundary */ }
        throw new PreviewException(code,response.statusCode());
      }
      throw new PreviewException("PACKAGE_RESULT_UNKNOWN",503);
    } catch (PreviewException known) { throw known; }
    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new PreviewException("PACKAGE_RESULT_UNKNOWN",503); }
    catch (Exception unknown) { throw new PreviewException("PACKAGE_RESULT_UNKNOWN",503); }
  }
  private static PublicValue.ObjectValue decode(String raw, String[] strings, String[] booleans, boolean credential) {
    var fields=new LinkedHashMap<String,ValueType.FieldSpec>();
    for (String name : strings) fields.put(name,new ValueType.FieldSpec(ValueType.Primitive.STRING,true));
    for (String name : booleans) fields.put(name,new ValueType.FieldSpec(ValueType.Primitive.BOOLEAN,true));
    if (credential) fields.put("resourceCredential",new ValueType.FieldSpec(new ValueType.NullableType(ValueType.Primitive.STRING),true));
    try { return (PublicValue.ObjectValue)new PublicValueJsonCodec().decode(raw,new ValueType.ObjectType(fields)); }
    catch (RuntimeException invalid) { throw protocol(); }
  }
  private static String encode(Map<String,String> values) {
    var fields=new LinkedHashMap<String,ValueType.FieldSpec>(); var data=new LinkedHashMap<String,PublicValue>();
    values.forEach((key,value) -> { fields.put(key,new ValueType.FieldSpec(ValueType.Primitive.STRING,true)); data.put(key,new PublicValue.TextValue(value)); });
    return new PublicValueJsonCodec().encode(new PublicValue.ObjectValue(data),new ValueType.ObjectType(fields));
  }
  private static String text(PublicValue.ObjectValue value,String key) { return ((PublicValue.TextValue)value.values().get(key)).value(); }
  private static boolean bool(PublicValue.ObjectValue value,String key) { return ((PublicValue.BooleanValue)value.values().get(key)).value(); }
  private static long number(PublicValue.ObjectValue value,String key) { return Long.parseLong(new Revision(text(value,key)).value()); }
  private static PreviewException protocol() { return new PreviewException("PACKAGE_PROTOCOL_INVALID",502); }

}
