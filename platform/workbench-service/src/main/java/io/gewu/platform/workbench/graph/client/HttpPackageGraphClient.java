package io.gewu.platform.workbench.graph.client;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.graph.application.PackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Duration;
import java.util.*;

/** 图用途 RPC 仅信任受控包服务的结构化结果。请求不跟随重定向，超时仍保留原责任。 */
public final class HttpPackageGraphClient implements PackageGraphClient {
  private static final int RESPONSE_LIMIT = 65536;
  private static final String[] RECEIPT_FIELDS = {"referenceId","spaceId","graphId","packageDigest",
      "operatorType","catalogGeneration","catalogOperationId","sourceOperationId","validationAttemptId","state"};
  private final PackageServiceLocator locator;
  private final String actor;
  private final String serviceBearer;
  private final Duration timeout;
  private final FeignJsonTransport client;
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();
  private final TransportJsonCodec diagnostics = new TransportJsonCodec();

  public HttpPackageGraphClient(PackageServiceLocator locator, String actor, String serviceBearer, Duration timeout) {
    this.locator = Objects.requireNonNull(locator);
    this.actor = new Identity(actor).value();
    if (serviceBearer == null || !serviceBearer.matches("[A-Za-z0-9_-]{32,256}"))
      throw new IllegalArgumentException("explicit service credential required");
    if (timeout.toMillis() < 50 || timeout.compareTo(Duration.ofSeconds(30)) > 0)
      throw new IllegalArgumentException("bounded request timeout required");
    this.serviceBearer = serviceBearer;
    this.timeout = timeout;
    client = new FeignJsonTransport(timeout);
  }

  public String serviceActor() { return actor; }

  public GraphActor authorize(String bearer, String space) {
    return authorization(bearer, space, "/graph-authorizations");
  }

  public GraphActor authorizeDebug(String bearer, String space, boolean samples) {
    return authorization(bearer, space, samples ? "/debug-authorizations/samples" : "/debug-authorizations/session");
  }

  private GraphActor authorization(String bearer, String space, String path) {
    requireUser(bearer);
    var result = decode(send("POST",spacePath(space) + path,bearer,"",200),
        "writable","tenantId","orgId","spaceId","actorId","serviceActor","validUntilMillis");
    var identity = parse(() -> new GraphActor(text(result,"tenantId"),text(result,"orgId"),text(result,"spaceId"),
        text(result,"actorId"),text(result,"serviceActor"),revision(result,"validUntilMillis"),
        ((PublicValue.BooleanValue)result.values().get("writable")).value()));
    if (!space.equals(identity.spaceId()) || !actor.equals(identity.serviceActor()))
      throw new GraphException("GRAPH_AUTHORITY_MISMATCH",502);
    return identity;
  }

  public GraphReferenceProof acquire(String bearer, GraphSaveIntent intent, GraphSaveReference reference) {
    requireUser(bearer);
    String path = referencePath(intent,reference);
    new Identity(reference.requestId());
    var body = new LinkedHashMap<String,PublicValue>();
    Map.of("referenceId",reference.referenceId(),"requestId",reference.requestId(),"graphId",intent.graphId(),
        "packageDigest",reference.digest(),"operatorType",reference.operatorType(),
        "expectedGeneration",Long.toString(reference.generation()))
        .forEach((name,value) -> body.put(name,new PublicValue.TextValue(value)));
    String collection = path.substring(0,path.lastIndexOf('/'));
    return receipt(send("POST",collection,bearer,values.encode(new PublicValue.ObjectValue(body),type(null,body.keySet().toArray(String[]::new))),201),
        intent,reference);
  }

  public GraphReferenceProof get(GraphSaveIntent intent, GraphSaveReference reference) {
    try {
      return receipt(send("GET",referencePath(intent,reference),null,"",200),intent,reference);
    } catch (GraphException response) {
      if (response.status() == 404 && response.code().equals("GRAPH_REFERENCE_NOT_FOUND")) return null;
      throw response;
    }
  }

  public CloseProof close(GraphSaveIntent intent, GraphSaveReference reference) {
    if (!"ABORTING".equals(intent.phase()) || !"NEW".equals(reference.ownership()))
      throw new GraphException("GRAPH_REFERENCE_NOT_OWNED",409);
    var result = decode(send("POST",referencePath(intent,reference) + "/close",null,"",200),null,"referenceId","state");
    var proof = parse(() -> new CloseProof(text(result,"referenceId"),text(result,"state")));
    if (!proof.referenceId().equals(reference.referenceId())) throw new GraphException("GRAPH_CLOSE_PROOF_MISMATCH",502);
    return proof;
  }

  private String referencePath(GraphSaveIntent intent, GraphSaveReference reference) {
    if (!actor.equals(intent.serviceActor()) || !intent.operationId().equals(reference.operationId()))
      throw new GraphException("GRAPH_SAVE_HOLDER_MISMATCH",403);
    return spacePath(intent.spaceId()) + "/graph-references/" + new Identity(reference.referenceId()).value();
  }

  private static String spacePath(String space) {
    return "/api/packages/spaces/" + new Identity(space).value();
  }

  private GraphReferenceProof receipt(String body, GraphSaveIntent intent, GraphSaveReference reference) {
    var result = decode(body,null,RECEIPT_FIELDS);
    var proof = parse(() -> new GraphReferenceProof(text(result,"referenceId"),text(result,"spaceId"),
        text(result,"graphId"),text(result,"packageDigest"),text(result,"operatorType"),revision(result,"catalogGeneration"),
        text(result,"catalogOperationId"),text(result,"sourceOperationId"),text(result,"validationAttemptId"),text(result,"state")));
    proof.matches(intent,reference);
    return proof;
  }

  private String send(String method, String path, String bearer, String body, int expected) {
    FeignJsonTransport.Reply response;
    try {
      var headers = new LinkedHashMap<String, String>();
      headers.put("Accept", "application/json");
      headers.put("Content-Type", "application/json");
      headers.put("X-Gewu-Service-Authorization", "Bearer " + serviceBearer);
      if (bearer != null) headers.put("Authorization", bearer);
      response = client.send(method, locator.origin().resolve(path), headers, body, timeout, RESPONSE_LIMIT);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unknown();
    } catch (Exception failure) {
      throw unknown();
    }

    int status = response.statusCode();
    boolean json = response.headers().firstValue("Content-Type")
        .map(type -> type.split(";",2)[0].strip().equalsIgnoreCase("application/json")).orElse(false);
    if (status == expected) {
      if (!json) throw protocol();
      return utf8(response.body());
    }
    if (json && status >= 400 && status < 500) throw rejection(response.body(),status);
    throw unknown();
  }

  private GraphException rejection(byte[] body, int status) {
    // 代理错误、不可解析诊断以及可重试拒绝都不能证明原获取没有发生。
    try {
      var diagnostic = diagnostics.read(utf8(body),Diagnostic.class);
      if (!diagnostic.retryable() && diagnostic.severity() == Diagnostic.Severity.ERROR
          && diagnostic.phase() == Diagnostic.Phase.CONTRACT && diagnostic.code().matches("[A-Z][A-Z0-9_]{0,63}"))
        return new GraphException(diagnostic.code(),status);
    } catch (RuntimeException ignored) { /* 只对外返回稳定错误码。 */ }
    return unknown();
  }

  private static void requireUser(String bearer) {
    if (bearer == null || !bearer.matches("Bearer [A-Za-z0-9_-]{32,256}"))
      throw new GraphException("UNAUTHENTICATED",401);
  }

  private static String utf8(byte[] body) {
    try { return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString(); }
    catch (CharacterCodingException invalid) { throw protocol(); }
  }

  private static ValueType.ObjectType type(String bool, String... names) {
    var fields = new LinkedHashMap<String,ValueType.FieldSpec>();
    for (String name : names) fields.put(name,new ValueType.FieldSpec(ValueType.Primitive.STRING,true));
    if (bool != null) fields.put(bool,new ValueType.FieldSpec(ValueType.Primitive.BOOLEAN,true));
    return new ValueType.ObjectType(fields);
  }
  private PublicValue.ObjectValue decode(String body, String bool, String... names) {
    return parse(() -> (PublicValue.ObjectValue)values.decode(body,type(bool,names)));
  }
  private static String text(PublicValue.ObjectValue value, String field) {
    return ((PublicValue.TextValue)value.values().get(field)).value();
  }
  private static long revision(PublicValue.ObjectValue value, String field) {
    return Long.parseLong(new Revision(text(value,field)).value());
  }
  private static <T> T parse(java.util.function.Supplier<T> parse) {
    try { return parse.get(); }
    catch (RuntimeException invalid) { throw protocol(); }
  }
  private static GraphException unknown() { return new GraphException("PACKAGE_RESULT_UNKNOWN",503); }
  private static GraphException protocol() { return new GraphException("PACKAGE_PROTOCOL_INVALID",502); }
}
