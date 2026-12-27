package io.gewu.platform.workbench.graph.api;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.application.PointTrials;
import io.gewu.platform.workbench.graph.application.SamplingTrials;
import io.gewu.platform.workbench.graph.application.ScenarioService;
import io.gewu.platform.json.WireException;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.application.GraphExplanation;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** 浏览器只提交编辑原文和请求身份，授权、分析及保存责任均由服务端生成。 */
@RestController
@RequestMapping(path="/api/workbench/spaces/{space}",produces="application/json")
@ConditionalOnProperty(name="gewu.graph-workbench.enabled",havingValue="true")
public final class GraphWorkbenchController {
  private final GraphWorkbenchService workbench;

  private final PointTrials trials;

  private final ScenarioService scenarios;

  private final SamplingTrials sampling;

  public GraphWorkbenchController(GraphWorkbenchService workbench, PointTrials trials, ScenarioService scenarios,
      Optional<SamplingTrials> sampling) {
    this.sampling = sampling.orElse(null);
    this.scenarios = scenarios;
    this.workbench = workbench;
    this.trials = trials;
  }

  @GetMapping("/output-targets")
  public Object outputTargets(@PathVariable String space, HttpServletRequest request, HttpServletResponse response) {
    return workbench.outputTargets(caller(space, request, response), space);
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}/point-inputs")
  public Object pointInputs(@PathVariable String space, @PathVariable String graph,
      @PathVariable String revision, HttpServletRequest request, HttpServletResponse response) {
    return workbench.pointInputs(caller(space, request, response), space, graph, new Revision(revision));
  }

  @PostMapping(path="/pressure-preflight", consumes="application/json")
  public Object pressurePreflight(@PathVariable String space, HttpServletRequest request, HttpServletResponse response)
      throws IOException, InterruptedException {
    return workbench.pressurePreflight(caller(space, request, response), space, body(request));
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}/pressure-changes/from/{before}")
  public Object pressureChanges(@PathVariable String space, @PathVariable String graph,
      @PathVariable String revision, @PathVariable String before, HttpServletRequest request,
      HttpServletResponse response) {
    return workbench.pressureChanges(caller(space, request, response), space, graph,
        new Revision(before), new Revision(revision));
  }

  @RequestMapping(path="/graphs/{graph}/revisions/{revision}/pressure-drafts/{index}",
      method={RequestMethod.GET, RequestMethod.POST})
  public Object pressureItem(@PathVariable String space, @PathVariable String graph,
      @PathVariable String revision, @PathVariable int index, HttpServletRequest request, HttpServletResponse response)
      throws IOException, InterruptedException {
    var bearer = caller(space, request, response);
    empty(request);
    return workbench.pressureItem(bearer, space, graph, new Revision(revision), index,
        "POST".equals(request.getMethod()));
  }

  @GetMapping("/scenario-templates")
  public Object scenarioDirectory(@PathVariable String space,
      HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return scenarios.directory(bearer, space);
  }

  @GetMapping("/scenario-forms")
  public Object forms(@PathVariable String space, HttpServletRequest request, HttpServletResponse response) {
    return workbench.scenarioForms(caller(space, request, response), space);
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}/scenario-publication")
  public Object publication(@PathVariable String space, @PathVariable String graph, @PathVariable String revision,
                            HttpServletRequest request, HttpServletResponse response) {
    return workbench.publicationPreview(caller(space, request, response), space, graph, new Revision(revision));
  }

  @PostMapping(path="/graphs/{graph}/scenario-forms", consumes="application/json")
  public Object applyForm(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request, HttpServletResponse response) throws IOException, InterruptedException {
    return workbench.applyForm(caller(space, request, response), space, graph, body(request));
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}")
  public DraftView revision(@PathVariable String space, @PathVariable String graph, @PathVariable String revision,
      HttpServletRequest request, HttpServletResponse response) {
    return workbench.revision(caller(space, request, response), space, graph, new Revision(revision));
  }

  @GetMapping("/scenario-templates/{templateId}/revisions/{revision}")
  public Object scenarioRevision(@PathVariable String space, @PathVariable String templateId,
      @PathVariable String revision, HttpServletRequest request, HttpServletResponse response) {
    return scenarios.revision(caller(space,request,response),space,templateId,revision);
  }

  @PostMapping(path="/scenario-drafts", consumes="application/json")
  public Object scenarioApply(@PathVariable String space,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    return scenarios.apply(bearer, space, body(request));
  }

  @GetMapping("/scenario-draft-requests/{requestId}")
  public Object scenarioQueryApply(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return scenarios.query(bearer, space, ScenarioService.Action.APPLY, requestId);
  }

  @PostMapping(path="/scenario-templates/{templateId}/disable", consumes="application/json")
  public Object scenarioDisable(@PathVariable String space, @PathVariable String templateId,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    return scenarios.disable(bearer, space, templateId, body(request));
  }

  @GetMapping("/scenario-disable-requests/{requestId}")
  public Object scenarioQueryDisable(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return scenarios.query(bearer, space, ScenarioService.Action.DISABLE, requestId);
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}/scenario-template-review")
  public Object scenarioReview(@PathVariable String space, @PathVariable String graph, @PathVariable String revision,
      HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return scenarios.review(bearer, space, graph, revision);
  }

  @PostMapping(path="/scenario-template-drafts", consumes="application/json")
  public Object scenarioCreate(@PathVariable String space,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    return scenarios.create(bearer, space, body(request));
  }

  @GetMapping("/scenario-template-draft-requests/{requestId}")
  public Object scenarioQueryAuthor(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return scenarios.query(bearer, space, ScenarioService.Action.AUTHOR, requestId);
  }

  @PostMapping(path="/scenario-template-drafts/{draft}/publish", consumes="application/json")
  public Object scenarioPublish(@PathVariable String space, @PathVariable String draft,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    return scenarios.publish(bearer, space, draft, body(request));
  }

  @GetMapping("/scenario-publish-requests/{requestId}")
  public Object scenarioQueryPublish(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return scenarios.query(bearer, space, ScenarioService.Action.PUBLISH, requestId);
  }

  @PostMapping(path="/graphs/{graph}/point-trial", consumes="application/json")
  public PointTrials.Report trial(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    var fields = body(request);
    GraphDocuments.exact(fields, "graphRevision", "planFingerprint", "selectedNodeId", "messages");
    var messages = fields.get("messages");
    if (!messages.isArray() || messages.size() > 32 || !messages.valueStream().allMatch(JsonNode::isString))
      throw new GraphException("TRIAL_INPUT_LIMIT", 400);
    var selected = fields.get("selectedNodeId").isNull() ? null : GraphDocuments.string(fields, "selectedNodeId");

    return trials.run(bearer, space, graph, new Revision(GraphDocuments.string(fields, "graphRevision")),
        new PackageDigest(GraphDocuments.string(fields, "planFingerprint")), selected,
        messages.valueStream().map(JsonNode::stringValue).toList());
  }

  @PostMapping(path="/graphs/{graph}/sampling-trial", consumes="application/json")
  public SamplingTrials.Result samplingTrial(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var bearer = caller(space, request, response);
    if (sampling == null) throw new GraphException("TRIAL_DISABLED", 503);
    var fields = body(request);
    GraphDocuments.exact(fields, "base", "candidate", "selectedNodeId", "startMillis", "endMillis",
        "captureLimit", "rows", "simulatedPoints", "preview", "expectations");
    if (!fields.path("expectations").isArray()) throw new GraphException("TRIAL_ASSERTION_INVALID", 400);
    for (var item : fields.path("expectations")) {
      if (!item.path("expectedOccurrences").isIntegralNumber())
        throw new GraphException("TRIAL_ASSERTION_INVALID", 400);
    }
    try {
      return sampling.run(bearer, space, graph, GraphDocuments.decode(fields.toString(), SamplingTrials.Request.class));
    } catch (IllegalArgumentException error) {
      String code = error.getMessage();
      if (code == null || !code.matches("TRIAL_[A-Z_]+")) throw error;
      throw new GraphException(code, code.endsWith("_DENIED") ? 403 : 400);
    }
  }

  @PostMapping(path="/graphs",consumes="application/json")
  public ResponseEntity<Created> create(@PathVariable String space,HttpServletRequest request,HttpServletResponse response)
      throws IOException {
    var bearer = caller(space,request,response);
    var fields = body(request);
    GraphDocuments.exact(fields,"requestId","title");
    return ResponseEntity.status(201).body(workbench.create(bearer,space,GraphDocuments.string(fields,"requestId"),
        GraphDocuments.string(fields,"title")));
  }

  @GetMapping("/graph-create-requests/{requestId}")
  public Created queryCreate(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request,HttpServletResponse response) {
    return workbench.queryCreate(caller(space,request,response),space,requestId);
  }

  @GetMapping({"/graph-directory", "/graph-directory/after/{after}"})
  public io.gewu.platform.workbench.graph.domain.GraphDraftStore.Page directory(
      @PathVariable String space, @PathVariable(required = false) String after,
      HttpServletRequest request, HttpServletResponse response) {
    return workbench.directory(caller(space, request, response), space, after);
  }

  @GetMapping("/graphs/{graph}")
  public DraftView get(@PathVariable String space,@PathVariable String graph,HttpServletRequest request,HttpServletResponse response) {
    return workbench.get(caller(space,request,response),space,graph);
  }

  @PostMapping(path="/graphs/{graph}/plan-preview",consumes="application/json")
  public Preview preview(@PathVariable String space,@PathVariable String graph,HttpServletRequest request,HttpServletResponse response)
      throws IOException,InterruptedException {
    var bearer = caller(space,request,response);
    return workbench.preview(bearer,space,graph,draft(request));
  }

  @PostMapping(path="/graphs/{graph}/plan-explanation", consumes="application/json")
  public GraphExplanation explain(@PathVariable String space, @PathVariable String graph,
      HttpServletRequest request, HttpServletResponse response) throws IOException, InterruptedException {
    var bearer = caller(space, request, response);
    return workbench.explain(bearer, space, graph, draft(request));
  }

  @GetMapping("/graphs/{graph}/revisions/{revision}/contract-report")
  public ContractReport contractReport(@PathVariable String space, @PathVariable String graph,
      @PathVariable String revision, HttpServletRequest request, HttpServletResponse response) {
    var bearer = caller(space, request, response);
    return workbench.contractReport(bearer, space, graph, new io.gewu.platform.contracts.Revision(revision));
  }

  @PostMapping(path="/graphs/{graph}/saves",consumes="application/json")
  public ResponseEntity<SaveView> save(@PathVariable String space,@PathVariable String graph,
      HttpServletRequest request,HttpServletResponse response) throws IOException,InterruptedException {
    var bearer = caller(space,request,response);
    return progress(workbench.save(bearer,space,graph,draft(request)));
  }

  @GetMapping("/graph-save-requests/{saveId}")
  public SaveView query(@PathVariable String space,@PathVariable String saveId,
      HttpServletRequest request,HttpServletResponse response) {
    return workbench.query(caller(space,request,response),space,saveId);
  }

  @PostMapping("/graph-save-requests/{saveId}/resume")
  public ResponseEntity<SaveView> resume(@PathVariable String space,@PathVariable String saveId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    var bearer = caller(space,request,response);
    empty(request);
    return progress(workbench.resume(bearer,space,saveId));
  }

  @PostMapping("/graph-save-requests/{saveId}/cancel")
  public ResponseEntity<SaveView> cancel(@PathVariable String space,@PathVariable String saveId,
      HttpServletRequest request,HttpServletResponse response) throws IOException {
    var bearer = caller(space,request,response);
    empty(request);
    return progress(workbench.cancel(bearer,space,saveId));
  }

  private static ResponseEntity<SaveView> progress(SaveView view) {
    int status = switch (view.phase()) {
      case "COMMITTED" -> 200;
      case "ABORTED" -> "CANCELLED".equals(view.reason()) ? 200 : 409;
      default -> 202;
    };
    return ResponseEntity.status(status).body(view);
  }

  private static GraphDocuments.DraftInput draft(HttpServletRequest request) throws IOException {
    var fields = body(request);
    GraphDocuments.exact(fields,"saveId","expectedRevision","title","graphJson","editorStateJson");
    return GraphDocuments.input(GraphDocuments.string(fields,"saveId"),GraphDocuments.string(fields,"expectedRevision"),
        GraphDocuments.string(fields,"title"),GraphDocuments.string(fields,"graphJson"),GraphDocuments.string(fields,"editorStateJson"));
  }

  static String caller(String space,HttpServletRequest request,HttpServletResponse response) {
    headers(response);
    new Identity(space);
    if (request.getQueryString() != null) throw new GraphException("INVALID_GRAPH_REQUEST",400);
    var authorization = Collections.list(request.getHeaders("Authorization"));
    if (authorization.size() != 1 || !authorization.get(0).matches("Bearer [A-Za-z0-9_-]{32,256}"))
      throw new GraphException("UNAUTHENTICATED",401);
    return authorization.get(0);
  }

  private static void empty(HttpServletRequest request) throws IOException {
    if (request.getInputStream().read() != -1) throw new GraphException("INVALID_GRAPH_REQUEST",400);
  }

  static JsonNode body(HttpServletRequest request) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(GraphDocuments.MAX_BYTES+1);
    if (bytes.length > GraphDocuments.MAX_BYTES) throw new GraphException("GRAPH_REQUEST_LIMIT",413);
    try {
      var json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      return GraphDocuments.read(json);
    } catch (CharacterCodingException invalid) {
      throw new GraphException("INVALID_GRAPH_REQUEST",400);
    }
  }

  private static void headers(HttpServletResponse response) {
    response.setHeader("Cache-Control","no-store");
    response.setHeader("Referrer-Policy","no-referrer");
    response.setHeader("X-Content-Type-Options","nosniff");
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String,String>> failure(Exception error,HttpServletResponse response) {
    headers(response);
    if (error instanceof InterruptedException) Thread.currentThread().interrupt();
    if (error instanceof GraphException violation)
      return ResponseEntity.status(violation.status()).body(Map.of("code",violation.code()));
    if (error instanceof IllegalArgumentException || error instanceof WireException || error instanceof JacksonException)
      return ResponseEntity.badRequest().body(Map.of("code","INVALID_GRAPH_REQUEST"));
    return ResponseEntity.status(503).body(Map.of("code","GRAPH_RESULT_UNKNOWN"));
  }
}
