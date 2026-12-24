package io.gewu.platform.control.api;

import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.application.SampleDeliveryCoordinator;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SamplePause;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.application.SampleAttemptTelemetry;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.json.AppendEventJsonCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(path="/api/control/spaces/{space}/sample-starts", produces="application/json")
@ConditionalOnProperty(name="gewu.run-start.enabled", havingValue="true")
public final class RunStartController {
  public record Receipt(String operationId, String requestId, String taskId, String graphId, String graphRevision,
      String runId, String runScope, Phase phase, String runSpecFingerprint, String reason) {
    static Receipt from(Row row) {
      return new Receipt(row.operationId(),row.requestId(),row.taskId(),row.graphId(),row.graphRevision(),
          row.runId(),row.runScope(),row.phase(),row.runSpecFingerprint(),row.reason());
    }
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private io.gewu.platform.control.application.SamplingLifecycle sampling;

  private final RunStartCoordinator coordinator;
  private final SampleDeliveryCoordinator delivery;
  private final AppendEventJsonCodec eventCodec = new AppendEventJsonCodec();

  public RunStartController(RunStartCoordinator coordinator,SampleDeliveryCoordinator delivery) {
    this.coordinator=coordinator;
    this.delivery=delivery;
  }

  @PostMapping(path="/admission/{phase}", consumes="application/json")
  public ResponseEntity<?> admission(@PathVariable String space,
      @PathVariable String phase, HttpServletRequest request) throws IOException {
    String bearer = caller(space, request);
    Command command;
    PointAdmission.Phase check;
    try {
      check = PointAdmission.Phase.valueOf(phase);
      var input = ControlJson.fields(startBody(request), "graphId", "graphRevision", "planFingerprint");
      var graph = ControlJson.text(input, "graphId");
      command = new Command("admission", graph, graph, ControlJson.text(input, "graphRevision"),
          ControlJson.text(input, "planFingerprint"));
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw invalidRequest();
    }

    var result = sampling == null ? coordinator.admission(bearer, space, command, check)
        : sampling.preview(bearer, space, command, check);
    return reply(200, Map.of("graphId", command.graphId(), "graphRevision", command.graphRevision(),
        "planFingerprint", command.planFingerprint(), "phase", phase, "decision", result));
  }

  @PostMapping(consumes="application/json")
  public ResponseEntity<Receipt> submit(@PathVariable String space, HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    return reply(202,Receipt.from(coordinator.submit(bearer,space,startCommand(request))));
  }

  @PostMapping(path="/fresh",consumes="application/json")
  public ResponseEntity<Receipt> fresh(@PathVariable String space,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    return reply(202,Receipt.from(coordinator.fresh(bearer,space,startCommand(request))));
  }

  @PostMapping(path="/{sourceRequestId}/resume",consumes="application/json")
  public ResponseEntity<Receipt> resume(@PathVariable String space,@PathVariable String sourceRequestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    var body=startBody(request);
    SampleResume.Request model;
    try {
      var fields=ControlJson.fields(body,"requestId","checkpointId","runSpecFingerprint");
      model=new SampleResume.Request(publicRunId(ControlJson.text(fields,"requestId")),ControlJson.text(fields,"checkpointId"),
          ControlJson.text(fields,"runSpecFingerprint"));
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw invalidRequest();
    }
    return reply(202,Receipt.from(coordinator.resume(bearer,space,identity(sourceRequestId),model)));
  }

  private static Command startCommand(HttpServletRequest request) throws IOException {
    var body=startBody(request);
    try {
      var fields = ControlJson.fields(body,"requestId","taskId","graphId","graphRevision","planFingerprint");
      return new Command(publicRunId(ControlJson.text(fields,"requestId")),publicRunId(ControlJson.text(fields,"taskId")),
          ControlJson.text(fields,"graphId"),ControlJson.text(fields,"graphRevision"),ControlJson.text(fields,"planFingerprint"));
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw invalidRequest();
    }
  }

  private static byte[] startBody(HttpServletRequest request) throws IOException {
    var body=request.getInputStream().readNBytes(4097);
    if (body.length>4096) throw new RunStartException("START_REQUEST_LIMIT",413);
    return body;
  }

  @GetMapping("/{requestId}")
  public ResponseEntity<Receipt> query(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,Receipt.from(coordinator.query(bearer,space,identity(requestId))));
  }

  @PostMapping("/{requestId}/prepare")
  public ResponseEntity<Receipt> prepare(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return progress(coordinator.prepare(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/cancel")
  public ResponseEntity<Receipt> cancel(@PathVariable String space, @PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return progress(coordinator.cancel(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/worker-preparation")
  public ResponseEntity<WorkerCommand> prepareWorker(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.prepareWorker(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/unit-authority")
  public ResponseEntity<Snapshot> armInitialUnits(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.armInitialUnits(bearer,space,identity(requestId)));
  }

  @GetMapping("/{requestId}/unit-authority")
  public ResponseEntity<Snapshot> readInitialAuthority(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.readInitialAuthority(bearer,space,identity(requestId)));
  }

  @PostMapping(path="/{requestId}/sample-input",consumes="application/json")
  public ResponseEntity<SampleInput.Receipt> stageSample(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    byte[] body = request.getInputStream().readNBytes(SampleInput.MAX_BYTES+1);
    if (body.length>SampleInput.MAX_BYTES) throw new RunStartException("SAMPLE_INPUT_REQUEST_LIMIT",413);
    SampleInput.Candidate candidate;
    try {
      var wrapper = ControlJson.read(body,JsonNode.class);
      var records = wrapper.path("records");
      if (!wrapper.isObject() || wrapper.size()!=4 || !records.isArray()
          || records.isEmpty() || records.size()>SampleInput.MAX_RECORDS)
        throw new IllegalArgumentException("INVALID_SAMPLE_INPUT_SHAPE");
      var inputs = new ArrayList<EventRecord>(records.size());
      for (var event : records) inputs.add(eventCodec.decode(event.toString()));
      candidate = new SampleInput.Candidate(ControlJson.text(wrapper,"manifestId"),ControlJson.text(wrapper,"sourceNodeId"),
          ControlJson.text(wrapper,"sourcePortId"),inputs);
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw new RunStartException("INVALID_SAMPLE_INPUT",400);
    }
    return reply(200,coordinator.stageSample(bearer,space,identity(requestId),candidate));
  }

  @GetMapping("/{requestId}/sample-input")
  public ResponseEntity<SampleInput.Receipt> readSample(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.readSample(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/sample-ingress")
  public ResponseEntity<SampleIngress.Ready> registerIngress(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.registerSampleIngress(bearer,space,identity(requestId)));
  }

  @GetMapping("/{requestId}/sample-ingress")
  public ResponseEntity<SampleIngress.Ready> readIngress(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleIngress(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/sample-ingress/positions/{position}")
  public ResponseEntity<SampleIngress.Receipt> admitSample(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.admitSample(bearer,space,identity(requestId),sourcePosition(position)));
  }

  @GetMapping("/{requestId}/sample-ingress/positions/{position}")
  public ResponseEntity<SampleIngress.Receipt> readAdmission(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer = caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleAdmission(bearer,space,identity(requestId),sourcePosition(position)));
  }

  private static int sourcePosition(String text) {
    if (!text.matches("[1-9][0-9]{0,2}")) throw new RunStartException("INVALID_SAMPLE_POSITION",400);
    return Integer.parseInt(text);
  }

  @PostMapping("/{requestId}/sample-execution/activate")
  public ResponseEntity<Snapshot> activateSample(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.activateSample(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/sample-execution/positions/{position}")
  public ResponseEntity<SampleExecution.Progress> executeSample(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.executeSample(bearer,space,identity(requestId),sourcePosition(position)));
  }

  @GetMapping("/{requestId}/sample-execution/positions/{position}")
  public ResponseEntity<SampleExecution.Progress> readFrame(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleFrame(bearer,space,identity(requestId),sourcePosition(position)));
  }

  @PostMapping("/{requestId}/sample-execution/positions/{position}/confirm")
  public ResponseEntity<SampleExecution.Progress> confirmSample(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    String expected=request.getHeader("X-Gewu-Expected-Work-Digest");
    try { if (expected!=null) new PackageDigest(expected); }
    catch (IllegalArgumentException invalid) { throw invalidRequest(); }
    return reply(200,coordinator.confirmSample(bearer,space,identity(requestId),sourcePosition(position),expected));
  }

  @PostMapping(path="/{requestId}/sample-recovery/{recoveryId}",consumes="application/json")
  public ResponseEntity<SampleRecovery.Reply> beginRecovery(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String recoveryId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    long revision=expectedGateRevision(request,2);
    return reply(202,coordinator.beginSampleRecovery(bearer,space,identity(requestId),identity(recoveryId),revision));
  }

  private static long expectedGateRevision(HttpServletRequest request,int steps) throws IOException {
    var body=request.getInputStream().readNBytes(4097);
    if (body.length>4096) throw new RunStartException("START_REQUEST_LIMIT",413);
    try {
      var fields=ControlJson.fields(body,"expectedGateRevision");
      long revision=Long.parseLong(new Revision(ControlJson.text(fields,"expectedGateRevision")).value());
      if (revision<1 || revision>Long.MAX_VALUE-steps) throw invalidRequest();
      return revision;
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw invalidRequest();
    }
  }

  @GetMapping("/{requestId}/sample-recovery/{recoveryId}")
  public ResponseEntity<SampleRecovery.Reply> readRecovery(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String recoveryId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleRecovery(bearer,space,identity(requestId),identity(recoveryId)));
  }

  @PostMapping("/{requestId}/sample-recovery/{recoveryId}/advance")
  public ResponseEntity<SampleRecovery.Reply> advanceRecovery(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String recoveryId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.advanceSampleRecovery(bearer,space,identity(requestId),identity(recoveryId)));
  }

  @PostMapping(path="/{requestId}/sample-pause/{pauseId}",consumes="application/json")
  public ResponseEntity<SamplePause.Progress> beginPause(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String pauseId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    long revision=expectedGateRevision(request,3);
    return reply(202,coordinator.beginSamplePause(bearer,space,identity(requestId),identity(pauseId),revision));
  }

  @GetMapping("/{requestId}/sample-pause/{pauseId}")
  public ResponseEntity<SamplePause.Progress> readPause(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String pauseId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSamplePause(bearer,space,identity(requestId),identity(pauseId)));
  }

  @PostMapping("/{requestId}/sample-pause/{pauseId}/advance")
  public ResponseEntity<SamplePause.Progress> advancePause(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String pauseId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.advanceSamplePause(bearer,space,identity(requestId),identity(pauseId)));
  }

  @PostMapping("/{requestId}/sample-pause/{pauseId}/resume")
  public ResponseEntity<SamplePause.Progress> resumePause(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String pauseId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.resumeSamplePause(bearer,space,identity(requestId),identity(pauseId)));
  }

  @PostMapping("/{requestId}/sample-execution/positions/{position}/capture")
  public ResponseEntity<SampleExecution.Captured> captureSample(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.captureSample(bearer,space,identity(requestId),sourcePosition(position)));
  }

  @GetMapping("/{requestId}/sample-execution/positions/{position}/capture")
  public ResponseEntity<SampleExecution.Captured> readCapture(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String position,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleCapture(bearer,space,identity(requestId),sourcePosition(position)));
  }

  @PostMapping("/{requestId}/sample-execution/end")
  public ResponseEntity<SampleTermination.Progress> endSample(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    return beginTermination(space,requestId,request,SampleTermination.Reason.END);
  }

  @PostMapping("/{requestId}/sample-execution/stop")
  public ResponseEntity<SampleTermination.Progress> stopSample(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    return beginTermination(space,requestId,request,SampleTermination.Reason.STOP);
  }

  private ResponseEntity<SampleTermination.Progress> beginTermination(String space,String requestId,
      HttpServletRequest request,SampleTermination.Reason reason) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return terminationProgress(coordinator.beginSampleTermination(bearer,space,identity(requestId),reason));
  }

  @GetMapping("/{requestId}/sample-execution/termination")
  public ResponseEntity<SampleTermination.Progress> sampleTermination(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleTermination(bearer,space,identity(requestId)));
  }

  @PostMapping("/{requestId}/sample-execution/termination/advance")
  public ResponseEntity<SampleTermination.Progress> advanceTermination(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return terminationProgress(coordinator.advanceSampleTermination(bearer,space,identity(requestId)));
  }

  @GetMapping("/{requestId}/sample-checkpoint")
  public ResponseEntity<SampleCheckpoint.Progress> readCheckpoint(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleCheckpoint(bearer,space,identity(requestId)));
  }

  @GetMapping("/{requestId}/sample-delivery")
  public ResponseEntity<SampleDelivery.Summary> deliverySummary(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,delivery.summary(bearer,space,identity(requestId)));
  }

  @GetMapping("/{requestId}/sample-delivery/{effectId}")
  public ResponseEntity<SampleDelivery.Progress> readDelivery(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String effectId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,delivery.read(bearer,space,identity(requestId),identity(effectId)));
  }

  @PostMapping("/{requestId}/sample-delivery/{effectId}/advance")
  public ResponseEntity<SampleDelivery.Progress> advanceDelivery(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String effectId,HttpServletRequest request) throws IOException {
    return advanceDelivery(space,requestId,effectId,request,SampleDelivery.Mode.ACTIVE);
  }

  @PostMapping("/{requestId}/sample-delivery/{effectId}/reconcile")
  public ResponseEntity<SampleDelivery.Progress> reconcileDelivery(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String effectId,HttpServletRequest request) throws IOException {
    return advanceDelivery(space,requestId,effectId,request,SampleDelivery.Mode.STOPPED_RECONCILIATION);
  }

  private ResponseEntity<SampleDelivery.Progress> advanceDelivery(String space,String requestId,String effectId,
      HttpServletRequest request,SampleDelivery.Mode mode) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    var progress=delivery.advance(bearer,space,identity(requestId),identity(effectId),mode);
    return reply(progress.state()==SampleDelivery.State.ACKNOWLEDGED ? 200 : 202,progress);
  }

  @PostMapping("/{requestId}/sample-checkpoint/discard")
  public ResponseEntity<SampleCheckpoint.Progress> discardCheckpoint(@PathVariable String space,@PathVariable String requestId,
      HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    var result=coordinator.discardSampleCheckpoint(bearer,space,identity(requestId));
    return reply(result.phase()==SampleCheckpoint.Phase.DISCARDED ? 200 : 202,result);
  }

  @GetMapping("/{requestId}/sample-execution/progress")
  public ResponseEntity<SampleObservation.Progress> sampleObservation(@PathVariable String space,
      @PathVariable String requestId, HttpServletRequest request) throws IOException {
    String bearer = caller(space, request);
    empty(request);
    return reply(200, coordinator.readSampleObservation(bearer, space, identity(requestId)));
  }

  @GetMapping("/observations/{operationId}")
  public ResponseEntity<SampleObservation.Progress> scopedSampleObservation(@PathVariable String space,
      @PathVariable String operationId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readScopedSampleObservation(bearer,space,identity(operationId)));
  }

  @GetMapping("/{requestId}/sample-execution/attempt-telemetry")
  public ResponseEntity<SampleAttemptTelemetry.Observation> attemptTelemetry(@PathVariable String space,
      @PathVariable String requestId,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readAttemptTelemetry(bearer,space,identity(requestId)));
  }

  @GetMapping("/{requestId}/sample-execution/report/{limit}")
  public ResponseEntity<SampleTermination.Report> sampleReport(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String limit,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readSampleReport(bearer,space,identity(requestId),reportLimit(limit)));
  }

  @GetMapping("/results/{operationId}/report/{limit}")
  public ResponseEntity<SampleTermination.Report> scopedSampleReport(@PathVariable String space,
      @PathVariable String operationId,@PathVariable String limit,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    empty(request);
    return reply(200,coordinator.readScopedSampleReport(bearer,space,identity(operationId),reportLimit(limit)));
  }

  @PostMapping(path="/{requestId}/sample-execution/report/{limit}/check",consumes="application/json")
  public ResponseEntity<SampleTermination.Check> checkSampleReport(@PathVariable String space,@PathVariable String requestId,
      @PathVariable String limit,HttpServletRequest request) throws IOException {
    String bearer=caller(space,request);
    byte[] body=request.getInputStream().readNBytes(1025);
    if (body.length>1024) throw new RunStartException("SAMPLE_CHECK_REQUEST_LIMIT",413);
    int source;
    int output;
    String field;
    String expected;
    try {
      var fields=ControlJson.fields(body,"sourcePosition","outputPosition","field","expected");
      source=sourcePosition(ControlJson.text(fields,"sourcePosition"));
      output=sourcePosition(ControlJson.text(fields,"outputPosition"));
      field=ControlJson.text(fields,"field");
      expected=ControlJson.text(fields,"expected");
      if (field.isBlank() || field.length()>128 || expected.length()>128 || !expected.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?"))
        throw new IllegalArgumentException("SAMPLE_CHECK_VALUE_INVALID");
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw new RunStartException("INVALID_SAMPLE_CHECK",400);
    }
    return reply(200,coordinator.checkSampleResult(bearer,space,identity(requestId),reportLimit(limit),source,output,field,expected));
  }

  private static int reportLimit(String limit) {
    int value=sourcePosition(limit);
    if (value>SampleTermination.MAX_REPORT_EFFECTS) throw new RunStartException("INVALID_SAMPLE_REPORT_LIMIT",400);
    return value;
  }

  private static ResponseEntity<SampleTermination.Progress> terminationProgress(SampleTermination.Progress progress) {
    var phase=progress.phase();
    return reply(phase==Phase.STOPPED || phase==Phase.COMPLETED ? 200 : 202,progress);
  }

  private static ResponseEntity<Receipt> progress(Row row) {
    return reply(row.phase()==Phase.PREPARED || row.phase()==Phase.ABORTED ? 200 : 202,Receipt.from(row));
  }

  static String caller(String space, HttpServletRequest request) {
    if (request.getQueryString()!=null) throw invalidRequest();
    return bearer(space, request);
  }

  record PagedCaller(String bearer, long after, int limit) {}

  static PagedCaller pagedCaller(String space, HttpServletRequest request) {
    String caller = bearer(space, request);
    String query = request.getQueryString();
    long after = 0;
    int limit = 16;
    if (query != null) {
      var keys = new java.util.HashSet<String>();
      for (String field : query.split("&", -1)) {
        if (!field.matches("(after|limit)=[0-9]{1,19}")) throw invalidRequest();
        int delimiter = field.indexOf('=');
        String key = field.substring(0, delimiter);
        if (!keys.add(key)) throw invalidRequest();
        try {
          String value = field.substring(delimiter + 1);
          if ("after".equals(key)) after = Long.parseLong(value);
          else limit = Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
          throw invalidRequest();
        }
      }
    }
    return new PagedCaller(caller, after, limit);
  }

  static String bearer(String space, HttpServletRequest request) {
    identity(space);
    // 已选路由的原请求身份禁止经公开启动、续跑、结果或投递入口修改调试范围。
    var variables = request.getAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    if (variables instanceof Map<?,?> path) {
      for (var key : List.of("requestId","sourceRequestId")) {
        if (path.get(key) instanceof String value) publicRunId(value);
      }
    }
    var headers = Collections.list(request.getHeaders("Authorization"));
    if (headers.size()!=1 || !headers.get(0).matches("Bearer [A-Za-z0-9_-]{32,256}"))
      throw new RunStartException("UNAUTHENTICATED",401);
    return headers.get(0);
  }

  static void empty(HttpServletRequest request) throws IOException {
    if (request.getInputStream().read()!=-1) throw invalidRequest();
  }

  static String publicRunId(String value) {
    if (io.gewu.platform.control.domain.RunStart.isDebugIdentity(value))
      throw new RunStartException("DEBUG_SERVICE_PATH_REQUIRED",403);
    return value;
  }

  static String identity(String value) {
    try { return new Identity(value).value(); }
    catch (IllegalArgumentException invalid) { throw invalidRequest(); }
  }

  private static RunStartException invalidRequest() { return new RunStartException("INVALID_START_REQUEST",400); }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String,String>> failure(Exception error) {
    if (error instanceof RunStartException known) return reply(known.status(),Map.of("code",known.code()));
    // 未通过回执或数据库证据确认时，不能将上游响应异常解释为调用方请求无效。
    UnknownControlResult.log("START_RESULT_UNKNOWN", error);
    return reply(503,Map.of("code","START_RESULT_UNKNOWN"));
  }

  private static <T> ResponseEntity<T> reply(int status, T result) {
    return ResponseEntity.status(status).header("Cache-Control","no-store").header("X-Content-Type-Options","nosniff").body(result);
  }
}
