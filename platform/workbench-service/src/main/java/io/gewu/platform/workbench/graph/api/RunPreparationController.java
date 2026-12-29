package io.gewu.platform.workbench.graph.api;

import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.EventPlan;
import io.gewu.platform.plan.AlarmPlan;
import io.gewu.platform.plan.MeterPlan;
import io.gewu.platform.plan.PowerPlan;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.application.GraphRunPreparation;
import io.gewu.platform.workbench.graph.application.DebugSessions;
import io.gewu.platform.workbench.graph.application.PackageGraphClient;
import io.gewu.platform.workbench.graph.domain.GraphException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;

/** 受控内部读取冻结材料，使用工作台原有图用途访问权限读取计划。 */
@RestController
@RequestMapping(path="/internal/workbench/spaces/{space}/graphs/{graph}/run-preparation", produces="application/json")
@ConditionalOnProperty(name="gewu.run-preparation.enabled", havingValue="true")
public final class RunPreparationController {
  private final GraphRunPreparation preparation;
  private final PackageGraphClient packages;
  private final byte[] controlToken;
  private final ObjectProvider<DebugSessions> debug;
  private final ObjectProvider<GraphWorkbenchService> workbench;

  public RunPreparationController(GraphRunPreparation preparation, PackageGraphClient packages, Environment environment,
      ObjectProvider<DebugSessions> debug,
      ObjectProvider<GraphWorkbenchService> workbench) {
    this.workbench = workbench;
    String token = environment.getRequiredProperty("gewu.run-preparation.control-token");
    if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("RUN_PREPARATION_TOKEN_REQUIRED");
    this.controlToken = token.getBytes(StandardCharsets.UTF_8);
    this.preparation = preparation;
    this.packages = packages;
    this.debug = debug;
  }

  @PostMapping(consumes="application/json")
  public ResponseEntity<Map<String,String>> export(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request) throws IOException {
    return export(space,graph,null,Mode.CURRENT,request);
  }

  @PostMapping(path="/published", consumes="application/json")
  public ResponseEntity<Map<String,String>> published(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request) throws IOException {
    return export(space,graph,null,Mode.PUBLISHED,request);
  }

  private enum Mode { CURRENT, PUBLISHED, ACTIVE, SAMPLING, PINNED_SAMPLING, ADMISSION }

  @PostMapping(path="/sampling/{phase}", consumes="application/json")
  public ResponseEntity<Map<String,String>> sampling(@PathVariable String space, @PathVariable String graph,
      @PathVariable String phase, HttpServletRequest request) throws IOException {
    var mode = switch (phase) {
      case "current" -> Mode.SAMPLING;
      case "published" -> Mode.PINNED_SAMPLING;
      case "admission" -> Mode.ADMISSION;
      default -> throw new IllegalArgumentException();
    };
    return export(space, graph, null, mode, request);
  }

  @PostMapping(path="/active", consumes="application/json")
  public ResponseEntity<Map<String,String>> active(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request) throws IOException {
    return export(space,graph,null,Mode.ACTIVE,request);
  }

  @PostMapping(path="/debug/{id}", consumes="application/json")
  public ResponseEntity<Map<String,String>> exportDebug(@PathVariable String space, @PathVariable String graph,
      @PathVariable String id, HttpServletRequest request) throws IOException {
    new Identity(id);
    return export(space,graph,id,Mode.CURRENT,request);
  }

  private ResponseEntity<Map<String,String>> export(String space,String graph,String session, Mode mode,
      HttpServletRequest request) throws IOException {
    var service = Collections.list(request.getHeaders("X-Gewu-Run-Preparation-Authorization"));
    if (service.size() != 1 || !service.get(0).matches("Bearer [A-Za-z0-9_-]{32,256}")
        || !MessageDigest.isEqual(controlToken, service.get(0).substring(7).getBytes(StandardCharsets.UTF_8)))
      throw new GraphException("RUN_PREPARATION_CALLER_FORBIDDEN",403);
    new Identity(space);
    new Identity(graph);
    if (request.getQueryString() != null) throw new IllegalArgumentException("INVALID_RUN_PREPARATION_REQUEST");
    byte[] body = request.getInputStream().readNBytes(2049);
    if (body.length>2048) throw new GraphException("RUN_PREPARATION_REQUEST_LIMIT",413);
    var input = GraphDocuments.read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
    GraphDocuments.exact(input,"graphRevision","planFingerprint");
    var user = Collections.list(request.getHeaders("Authorization"));
    if (user.size()!=1) throw new GraphException("UNAUTHENTICATED",401);
    var revision = new Revision(GraphDocuments.string(input,"graphRevision"));
    var fingerprint = new PackageDigest(GraphDocuments.string(input,"planFingerprint"));
    String resources = null;
    String admission = null;
    GraphRunPreparation.Prepared value;
    GraphRunPreparation.Verified active = null;
    if (session == null) {
      var actor = packages.authorize(user.get(0),space);
      boolean published = mode != Mode.CURRENT && mode != Mode.SAMPLING;
      if (mode == Mode.ACTIVE) active = preparation.active(actor,graph,revision,fingerprint);
      boolean withResources = mode == Mode.SAMPLING || mode == Mode.PINNED_SAMPLING || mode == Mode.ADMISSION;
      try {
        value = active != null ? active.prepared() : published ? preparation.pinned(actor,graph,revision,fingerprint)
            : preparation.forRun(actor,graph,revision,fingerprint);
      } catch (GraphException missing) {
        // 仅场景发布专用通道允许独立编译原修订。普通启动、调试和非场景草稿保持原拒绝结果。
        if (!withResources || !"GRAPH_PLAN_NOT_VALID".equals(missing.code())) throw missing;
        var planner = workbench.getIfAvailable();
        if (planner == null) throw missing;
        var candidate = planner.publication(user.get(0), actor, graph, revision, published);
        value = candidate.graph();
        if (!value.plan().planFingerprint().equals(fingerprint)) throw new GraphException("GRAPH_PLAN_CHANGED", 409);
        resources = GraphDocuments.write(candidate.resources());
        if (mode == Mode.ADMISSION) admission = GraphDocuments.write(candidate.admission());
      }
      if (mode == Mode.ADMISSION && admission == null) throw new GraphException("PACKAGE_PROOF_REQUIRED", 409);
      boolean sampling = SamplingPlan.uses(value.plan());
      boolean event = withResources && resources != null
          && (EventPlan.uses(value.plan()) || AlarmPlan.uses(value.plan()) || MeterPlan.uses(value.plan())
              || PowerPlan.uses(value.plan()));
      if (withResources && !sampling && !event) throw new GraphException("POINT_PLAN_REQUIRED", 409);
      if (published && !PointAdmission.uses(value.plan()) && !sampling && !event)
        throw new GraphException("PLAN_MISMATCH",409);
      if (resources == null && (PointAdmission.uses(value.plan()) || sampling)) {
        var planner = workbench.getIfAvailable();
        if (planner == null) throw new GraphException("GRAPH_ANALYSIS_UNAVAILABLE", 503);
        // 采样图必须复核完整冻结计划，避免旧目标修订或已撤回的成员授权随准备材料流出。
        if (withResources) resources = GraphDocuments.write(
            planner.samplingResources(user.get(0), actor, graph, revision, value.plan(), published));
        else if (active != null && !sampling) planner.recheckPointAccess(user.get(0), actor, active.graph());
        else if (published) planner.recheckPublishedPointPlan(user.get(0), actor, graph, revision, value.plan());
        else planner.recheckPointPlan(user.get(0), actor, graph, revision, value.plan());
      }
    } else {
      var sessions = debug.getIfAvailable();
      if (sessions == null) throw new GraphException("DEBUG_DISABLED",404);
      value = sessions.preparation(user.get(0),space,session,graph,revision,fingerprint,preparation);
    }
    var frozen = active == null ? ExecutionPlanCodec.freeze(value.plan()) : active.frozen();
    var result = new LinkedHashMap<>(Map.of("tenantId",value.tenantId(),"orgId",value.orgId(),"spaceId",value.spaceId(),
        "graphId",value.graphId(),"graphRevision",value.revision().value(),"planFingerprint",value.plan().planFingerprint().value(),
        "payloadDigest",frozen.digest().value(),"payload",frozen.payload()));
    if (resources != null) result.put("resources", resources);
    if (admission != null) result.put("admission", admission);
    return reply(200, result);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String,String>> failure(Exception error) {
    if (error instanceof GraphException known) return reply(known.status(),Map.of("code",known.code()));
    if (error instanceof IllegalArgumentException || error instanceof JacksonException
        || error instanceof java.nio.charset.CharacterCodingException)
      return reply(400,Map.of("code","INVALID_RUN_PREPARATION_REQUEST"));
    return reply(503,Map.of("code","RUN_PREPARATION_RESULT_UNKNOWN"));
  }

  private static ResponseEntity<Map<String,String>> reply(int status, Map<String,String> body) {
    return ResponseEntity.status(status).header("Cache-Control","no-store").header("X-Content-Type-Options","nosniff").body(body);
  }
}
