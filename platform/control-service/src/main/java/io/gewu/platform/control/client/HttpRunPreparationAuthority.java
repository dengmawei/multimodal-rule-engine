package io.gewu.platform.control.client;

import static io.gewu.platform.control.client.ControlJson.*;
import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.SamplingResources;
import io.gewu.platform.plan.SamplingAdmission;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

public final class HttpRunPreparationAuthority implements RunPreparationAuthority {
  private static final String[] REFERENCE_FIELDS = {"referenceId","requestId","spaceId","runId","runSpecFingerprint",
      "packageDigest","operatorType","catalogGeneration","catalogOperationId","sourceOperationId","validationAttemptId","state"};
  private final Supplier<URI> workbench;
  private final Supplier<URI> packages;
  private final String serviceActor;
  private final String workbenchBearer;
  private final String packageBearer;
  private final Duration timeout;
  private final boolean debug;
  private final FeignJsonTransport client;

  public HttpRunPreparationAuthority(String workbench, String packages, String serviceActor, String workbenchToken,
      String packageToken, Duration timeout) {
    this(() -> origin(workbench), () -> origin(packages), serviceActor, workbenchToken, packageToken, timeout);
    origin(workbench);
    origin(packages);
  }

  public HttpRunPreparationAuthority(Supplier<URI> workbench, Supplier<URI> packages, String serviceActor,
      String workbenchToken, String packageToken, Duration timeout) {
    this(workbench, packages, serviceActor, workbenchToken, packageToken, timeout, false);
  }

  public HttpRunPreparationAuthority(Supplier<URI> workbench, Supplier<URI> packages, String serviceActor,
      String workbenchToken, String packageToken, Duration timeout, boolean debug) {
    this.debug = debug;
    this.workbench = Objects.requireNonNull(workbench);
    this.packages = Objects.requireNonNull(packages);
    this.serviceActor = new Identity(serviceActor).value();
    this.workbenchBearer = credential("Bearer " + workbenchToken);
    this.packageBearer = credential("Bearer " + packageToken);
    if (timeout.toMillis()<100 || timeout.toMillis()>60_000) throw new IllegalArgumentException("CONTROL_TIMEOUT_RANGE");
    this.timeout = timeout;
    client = new FeignJsonTransport(timeout);
  }

  @Override
  public Actor authorize(String bearer, String spaceId) {
    var json=authorization(bearer,spaceId,debug ? "/authorizations/debug" : "/authorizations");
    return new Actor(text(json,"tenantId"), text(json,"orgId"), spaceId, text(json,"actorId"), serviceActor,
        expiry(json));
  }

  @Override
  public SampleObservation.Viewer authorizeObservation(String bearer,String spaceId) {
    var json=authorization(bearer,spaceId,"/authorizations/observation");
    return new SampleObservation.Viewer(text(json,"tenantId"),text(json,"orgId"),spaceId,text(json,"actorId"),serviceActor,
        expiry(json));
  }

  @Override
  public SampleResultPolicy.Reader authorizeSampleResults(String bearer,String spaceId) {
    var json=authorization(bearer,spaceId,"/authorizations/sample-results");
    return new SampleResultPolicy.Reader(text(json,"tenantId"),text(json,"orgId"),spaceId,text(json,"actorId"),serviceActor,
        expiry(json));
  }

  public Actor authorizeAcquisition(String bearer, String space, boolean write) {
    var json = authorization(bearer, space, "/authorizations/acquisition/" + (write ? "write" : "read"));
    return new Actor(text(json, "tenantId"), text(json, "orgId"), space, text(json, "actorId"),
        serviceActor, expiry(json));
  }

  public AssetManagement.Access authorizeAssets(String bearer, String space) {
    var result = read(packageCall("POST", path(space) + "/authorizations/assets",
        credential(bearer), "", 200), JsonNode.class);
    if (!result.isObject() || result.size() != 2 || !result.path("writable").isBoolean())
      throw new SecurityException();

    var actor = result.path("identity");
    expect(actor, "spaceId", space);
    expect(actor, "serviceActor", serviceActor);
    return new AssetManagement.Access(
        new Identity(space), result.get("writable").booleanValue(), expiry(actor));
  }

  private JsonNode authorization(String bearer,String spaceId,String endpoint) {
    var json=fields(packageCall("POST",path(spaceId)+endpoint,credential(bearer),"",200),
        "tenantId","orgId","spaceId","actorId","serviceActor","validUntilMillis");
    expect(json, "spaceId", spaceId);
    expect(json, "serviceActor", serviceActor);
    return json;
  }

  private static long expiry(JsonNode json) {
    return Long.parseLong(new Revision(text(json,"validUntilMillis")).value());
  }
  @Override
  public ExecutionPlanCodec.Frozen plan(String bearer, Actor actor, Command command) {
    if (debug) throw new RunStartException("DEBUG_SESSION_PLAN_REQUIRED",409);
    return frozenPlan(bearer, actor, command, "");
  }

  @Override
  public ExecutionPlanCodec.Frozen debugPlan(String bearer, Actor actor, Command command, String sessionId) {
    return frozenPlan(bearer, actor, command, "/debug/" + new io.gewu.platform.contracts.Identity(sessionId).value());
  }

  public ExecutionPlanCodec.Frozen published(String bearer, Actor actor, Command command, boolean active) {
    if (debug) throw new RunStartException("DEBUG_SESSION_PLAN_REQUIRED",409);
    return frozenPlan(bearer, actor, command, active ? "/active" : "/published");
  }

  private ExecutionPlanCodec.Frozen frozenPlan(String bearer, Actor actor, Command command, String suffix) {
    return export(bearer, actor, command, suffix, false).frozen();
  }

  public record SamplingExport(ExecutionPlanCodec.Frozen frozen, SamplingResources resources, SamplingAdmission admission) {
    public SamplingExport(ExecutionPlanCodec.Frozen frozen, SamplingResources resources) {
      this(frozen, resources, null);
    }
  }

  public SamplingExport admission(String bearer, Actor actor, Command command) {
    if (debug) throw new RunStartException("DEBUG_SESSION_PLAN_REQUIRED", 409);
    return export(bearer, actor, command, "/sampling/admission", true);
  }

  public SamplingExport sampling(String bearer, Actor actor, Command command, boolean published) {
    if (debug) throw new RunStartException("DEBUG_SESSION_PLAN_REQUIRED", 409);
    return export(bearer, actor, command, published ? "/sampling/published" : "/sampling/current", true);
  }

  private SamplingExport export(String bearer, Actor actor, Command command, String suffix, boolean sampling) {
    String url = "/internal/workbench/spaces/" + actor.spaceId() + "/graphs/" + command.graphId() + "/run-preparation" + suffix;
    byte[] bytes = send(workbench, url, "POST", credential(bearer), "X-Gewu-Run-Preparation-Authorization", workbenchBearer,
        write(Map.of("graphRevision",command.graphRevision(),"planFingerprint",command.planFingerprint())), 200, RESPONSE_LIMIT);
    var names = new ArrayList<>(List.of("tenantId", "orgId", "spaceId", "graphId",
        "graphRevision", "planFingerprint", "payloadDigest", "payload"));
    if (sampling) names.add("resources");
    boolean capture = "/sampling/admission".equals(suffix);
    if (capture) names.add("admission");
    var json = fields(bytes, names.toArray(String[]::new));
    expect(json,"tenantId",actor.tenantId());
    expect(json,"orgId",actor.orgId());
    expect(json,"spaceId",actor.spaceId());
    expect(json,"graphId",command.graphId());
    expect(json,"graphRevision",command.graphRevision());
    expect(json,"planFingerprint",command.planFingerprint());
    var frozen = new ExecutionPlanCodec.Frozen(new PackageDigest(text(json,"payloadDigest")),text(json,"payload"));
    return new SamplingExport(frozen, sampling
        ? read(text(json, "resources").getBytes(StandardCharsets.UTF_8), SamplingResources.class) : null,
        capture ? read(text(json, "admission").getBytes(StandardCharsets.UTF_8), SamplingAdmission.class) : null);
  }

  @Override
  public boolean acquired(Row row, Reference reference) {
    byte[] response;
    try {
      response = packageCall("GET", refPath(row,reference), null, "", 200);
    } catch (RunStartException missing) {
      if (missing.status()==404 && missing.code().equals("RUN_REFERENCE_NOT_FOUND")) return false;
      throw missing;
    }
    validateReference(response,row,reference);
    return true;
  }

  @Override
  public void acquire(String bearer, Row row, Reference reference) {
    refPath(row,reference); // 先验证调用服务和已持久化的引用范围。
    var body = Map.of("referenceId",reference.referenceId(),"requestId",reference.requestId(),"runId",row.runId(),
        "runSpecFingerprint",row.runSpecFingerprint(),"packageDigest",reference.digest(),"operatorType",reference.operatorType(),
        "expectedGeneration",reference.catalogGeneration(),"expectedValidationAttemptId",reference.validationAttemptId());
    validateReference(packageCall("POST",path(row.spaceId()) + (debug ? "/debug-references" : "/references"),credential(bearer),write(body),201),row,reference);
  }

  @Override
  public boolean acquiredRecovered(Row row,Reference reference,SampleResume.PackageOrigin origin) {
    String path=recoveredPath(row,reference,origin);
    try {
      validateReference(packageCall("GET",path+"/"+reference.referenceId(),null,"",200),row,reference,origin.sourceOperationId());
      return true;
    } catch (RunStartException error) {
      if (error.status()==404 && "RUN_REFERENCE_NOT_FOUND".equals(error.code())) return false;
      throw error;
    }
  }

  @Override
  public void acquireRecovered(String bearer,Row row,Reference reference,SampleResume.PackageOrigin origin) {
    String path=recoveredPath(row,reference,origin);
    var input=Map.of("referenceId",reference.referenceId(),"requestId",reference.requestId(),"runId",row.runId(),
        "runSpecFingerprint",row.runSpecFingerprint(),"checkpointId",origin.checkpointId());
    validateReference(packageCall("POST",path,credential(bearer),write(input),201),row,reference,origin.sourceOperationId());
  }

  private String recoveredPath(Row row,Reference reference,SampleResume.PackageOrigin origin) {
    refPath(row,reference);
    return path(row.spaceId())+"/recovery-references/"+new Identity(origin.recoveryReferenceId()).value()+"/run-references";
  }

  @Override
  public void close(Row row, Reference reference) {
    var receipt = fields(packageCall("POST",refPath(row,reference) + "/close",null,"",200),"referenceId","state");
    expect(receipt,"referenceId",reference.referenceId());
    if (!Set.of("RELEASED","CLOSED_BEFORE_ACQUIRE").contains(text(receipt,"state"))) throw protocol();
  }

  @Override
  public SampleCheckpoint.PackageProof queryRecovery(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference) {
    String path=recoveryPath(row,checkpoint,reference);
    try {
      return recoveryProof(packageCall("GET",path,null,"",200),row,checkpoint,reference);
    } catch (RunStartException missing) {
      if (missing.status()==404 && "RECOVERY_REFERENCE_NOT_FOUND".equals(missing.code())) return null;
      throw missing;
    }
  }

  @Override
  public SampleCheckpoint.PackageProof protectRecovery(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference) {
    recoveryPath(row,checkpoint,reference);
    String parent=new Identity(reference.parentReferenceId()).value();
    var request=Map.of("referenceId",reference.referenceId(),"checkpointId",checkpoint.checkpointId(),"runId",row.runId(),
        "runSpecFingerprint",row.runSpecFingerprint());
    return recoveryProof(packageCall("POST",path(row.spaceId())+"/references/"+parent+"/recovery-references",null,
        write(request),201),row,checkpoint,reference);
  }

  @Override
  public SampleCheckpoint.PackageProof releaseRecovery(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference) {
    return recoveryProof(packageCall("POST",recoveryPath(row,checkpoint,reference)+"/release",null,"",200),row,checkpoint,reference);
  }

  private String recoveryPath(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference) {
    if (!serviceActor.equals(row.serviceActor()) || !row.operationId().equals(reference.operationId())
        || !row.runId().equals(checkpoint.runId()) || !row.runScope().equals(checkpoint.runScope())
        || !row.runSpecFingerprint().equals(checkpoint.runSpecFingerprint())) throw protocol();
    return path(row.spaceId())+"/recovery-references/"+new Identity(reference.referenceId()).value();
  }

  private static SampleCheckpoint.PackageProof recoveryProof(byte[] body,Row row,SampleCheckpoint.Progress checkpoint,
      SampleCheckpoint.Reference ref) {
    var json=fields(body,"referenceId","checkpointId","parentReferenceId","spaceId","runId","runSpecFingerprint",
        "packageDigest","operatorType","catalogGeneration","sourceOperationId","validationAttemptId","state");
    expect(json,"referenceId",ref.referenceId());
    expect(json,"checkpointId",checkpoint.checkpointId());
    expect(json,"parentReferenceId",ref.parentReferenceId());
    expect(json,"spaceId",row.spaceId());
    expect(json,"runId",row.runId());
    expect(json,"runSpecFingerprint",row.runSpecFingerprint());
    expect(json,"packageDigest",ref.digest());
    expect(json,"operatorType",ref.operatorType());
    expect(json,"catalogGeneration",ref.catalogGeneration());
    expect(json,"validationAttemptId",ref.validationAttemptId());
    String source=new Identity(text(json,"sourceOperationId")).value();
    if (ref.sourceOperationId()!=null && !ref.sourceOperationId().equals(source)) throw protocol();
    String state=text(json,"state");
    if (!Set.of("ACTIVE","RELEASED").contains(state)) throw protocol();
    return new SampleCheckpoint.PackageProof(source,state);
  }

  private void validateReference(byte[] response, Row row, Reference reference) {
    validateReference(response,row,reference,null);
  }

  private void validateReference(byte[] response,Row row,Reference reference,String expectedSource) {
    var json = fields(response,REFERENCE_FIELDS);
    expect(json,"referenceId",reference.referenceId());
    expect(json,"requestId",reference.requestId());
    expect(json,"spaceId",row.spaceId());
    expect(json,"runId",row.runId());
    expect(json,"runSpecFingerprint",row.runSpecFingerprint());
    expect(json,"packageDigest",reference.digest());
    expect(json,"operatorType",reference.operatorType());
    expect(json,"catalogGeneration",reference.catalogGeneration());
    expect(json,"validationAttemptId",reference.validationAttemptId());
    new Identity(text(json,"catalogOperationId"));
    String source=new Identity(text(json,"sourceOperationId")).value();
    if (expectedSource!=null && !expectedSource.equals(source)) throw protocol();
    if (!"ACTIVE".equals(text(json,"state"))) throw new RunStartException("RUN_PACKAGE_REFERENCE_INACTIVE",409);
  }

  private String refPath(Row row, Reference reference) {
    if (!serviceActor.equals(row.serviceActor()) || !row.operationId().equals(reference.operationId())) throw protocol();
    return path(row.spaceId()) + "/references/" + new Identity(reference.referenceId()).value();
  }

  private static String path(String space) { return "/internal/package-runs/spaces/" + new Identity(space).value(); }

  private byte[] packageCall(String method, String path, String bearer, String body, int expected) {
    return send(packages,path,method,bearer,"X-Gewu-Service-Authorization",packageBearer,body,expected,65_536);
  }

  private byte[] send(Supplier<URI> endpoint, String path, String method, String bearer, String header, String serviceBearer, String body,
      int expected, int limit) {
    FeignJsonTransport.Reply result;
    try {
      var headers = new LinkedHashMap<String, String>();
      headers.put("Accept", "application/json");
      headers.put("Content-Type", "application/json");
      headers.put(header, serviceBearer);
      if (bearer != null) headers.put("Authorization", bearer);
      result = client.send(method, endpoint.get().resolve(path), headers, body, timeout, limit);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unknown();
    } catch (java.io.IOException | RuntimeException failure) {
      throw unknown();
    }
    if (!result.headers().firstValue("Content-Type").map(value -> value.split(";",2)[0].strip()
        .equalsIgnoreCase("application/json")).orElse(false)) throw unknown();
    if (result.statusCode()==expected) return result.body();
    if (result.statusCode()>=400 && result.statusCode()<500) {
      try {
        String code = text(read(result.body(),JsonNode.class),"code");
        if (code.matches("[A-Z][A-Z0-9_]{0,63}")) throw new RunStartException(code,result.statusCode());
      } catch (IllegalArgumentException ignored) {
        // 代理或格式异常不能证明远端拒绝了原请求。
      }
    }
    throw unknown();
  }

  private static void expect(JsonNode object, String field, String value) {
    if (!value.equals(text(object,field))) throw protocol();
  }

  private static URI origin(String value) {
    var uri = URI.create(value);
    if (!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null
        || uri.getRawQuery()!=null || uri.getRawFragment()!=null || !Set.of("","/").contains(uri.getRawPath()))
      throw new IllegalArgumentException("CONTROL_UPSTREAM_ORIGIN_REQUIRED");
    return uri;
  }

  private static String credential(String bearer) {
    if (bearer==null || !bearer.matches("Bearer [A-Za-z0-9_-]{32,256}")) throw new RunStartException("UNAUTHENTICATED",401);
    return bearer;
  }

  private static RunStartException unknown() { return new RunStartException("START_UPSTREAM_RESULT_UNKNOWN",503); }
  private static RunStartException protocol() { return new RunStartException("START_UPSTREAM_PROOF_MISMATCH",502); }
}
