package io.gewu.platform.workbench.graph.api;

import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.plan.OperatorPlanAdmission;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.domain.GraphException;
import io.gewu.platform.workbench.preview.trial.IsolatedTrials;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.api.GraphWorkbenchController.*;

/** 新信封独立解析。网页只能引用服务端已保存的试算材料，不能指定插件路径、输出目标或复核结论。 */
@RestController
@RequestMapping(path="/api/workbench/spaces/{space}", produces="application/json")
@ConditionalOnProperty(name="gewu.isolated-trial.enabled", havingValue="true")
public final class IsolatedTrialController {
  private final IsolatedTrials service;
  private final WorkbenchJsonCodec codec = new WorkbenchJsonCodec();

  public IsolatedTrialController(IsolatedTrials service) { this.service = service; }

  private JsonNode message(String kind, Object data) {
    return GraphDocuments.read(codec.write(new WorkbenchJsonCodec.Message(kind, data)));
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}/isolated-trial-plan")
  public JsonNode plan(@PathVariable String space, @PathVariable String graph, @PathVariable String revision,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    return message("plan", service.plan(caller(space, request, response), space, new GraphRef(space, graph, revision)));
  }

  @PostMapping(path="/graphs/{graph}/isolated-trials", consumes="application/json")
  public ResponseEntity<JsonNode> run(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    if (!(codec.read(body(request).toString()).data() instanceof Trial trial))
      throw new GraphException("TRIAL_REQUIRED", 400);
    try {
      return ResponseEntity.ok(message("report", service.run(bearer, space, graph, trial)));
    } catch (DataAccessException | org.springframework.transaction.TransactionException unknown) {
      // 提交应答丢失不能承诺成功或失败，只能按原请求号回查。
      return ResponseEntity.accepted().body(message("receipt",
          new Receipt(trial.request(), Phase.UNKNOWN, null, null, null, Next.LOOKUP)));
    }
  }

  @GetMapping("/trial-requests/{requestId}")
  public JsonNode lookup(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    var detail = service.lookup(caller(space, request, response), space, requestId);
    response.setHeader("X-Trial-Stale", Boolean.toString(detail.stale()));
    return message("report", detail.report());
  }

  @GetMapping("/trial-requests/{requestId}/output")
  public IsolatedTrials.Detail output(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    return service.lookup(caller(space, request, response), space, requestId);
  }

  @PostMapping(path="/graphs/{graph}/release-reviews", consumes="application/json")
  public JsonNode review(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    var input = body(request);
    GraphDocuments.exact(input, "candidate", "previousReportId");
    if (!(codec.read(input.get("candidate").toString()).data() instanceof Plan plan))
      throw new GraphException("TRIAL_PLAN_REQUIRED", 400);
    var prior = input.get("previousReportId").isNull() ? null : GraphDocuments.string(input, "previousReportId");

    return message("review", service.review(bearer, space, graph, plan.plan(), prior));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception error) {
    if (error instanceof GraphException rejected) {
      if (rejected.status() == 403) return ResponseEntity.status(403).body(message("error",
          new Problem(Code.ACCESS_DENIED, "无权访问，请重新申请权限。", null, "REQUEST_ACCESS", null)));
      return ResponseEntity.status(rejected.status()).body(Map.of("code", rejected.code()));
    }
    if (error instanceof OperatorPlanAdmission.Rejected rejected)
      return ResponseEntity.status(409).body(Map.of("code", rejected.getMessage(), "pointer", rejected.pointer()));
    if (error instanceof WireException || error instanceof IllegalArgumentException || error instanceof JacksonException)
      return ResponseEntity.badRequest().body(Map.of("code", "INVALID_TRIAL_REQUEST"));
    return ResponseEntity.status(503).body(Map.of("code", "TRIAL_UNAVAILABLE"));
  }
}
