package io.gewu.platform.worker.api;

import org.springframework.core.env.Environment;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.worker.config.RawBackupConfiguration.BackupWorkers;
import io.gewu.platform.plan.SamplingTransfer;
import io.gewu.platform.plan.RunDiagnostics;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import io.gewu.platform.worker.host.PassiveOperatorLoader;
import io.gewu.platform.worker.host.PackageMaterialClient;
import io.gewu.platform.worker.host.RuntimeSamplingSession;
import io.gewu.platform.plan.MeterChannel;
import io.gewu.platform.plan.PowerChannel;
import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.plan.AlarmChannel;
import io.gewu.platform.plan.EventChannel;
import io.gewu.platform.worker.host.SamplingReservation.*;
import io.gewu.platform.contracts.CodecRef;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;

@RestController
@RequestMapping(path="/internal/worker",produces="application/json")
@ConditionalOnProperty(name="gewu.worker-preparation.enabled",havingValue="true")
public final class PreparationController {
  private final PreparationLedger ledger;
  private final PassiveOperatorLoader loader;
  private final byte[] token;
  private final Environment environment;
  private final Optional<BackupWorkers> backups;
  private final Optional<RuntimeSamplingSession> runtime;
  private final Optional<io.gewu.platform.worker.host.SamplingPump.Local> channel;

  public PreparationController(PreparationLedger ledger,PassiveOperatorLoader loader,Local local,
      Environment environment, Optional<BackupWorkers> backups, Optional<RuntimeSamplingSession> runtime,
      Optional<io.gewu.platform.worker.host.SamplingPump.Local> channel) {
    this.channel = channel;
    this.runtime = runtime;
    this.backups = backups;
    this.environment = environment;
    this.ledger=ledger;
    this.loader=loader;
    token=local.controlToken().getBytes(StandardCharsets.UTF_8);
  }

  /** 固定 Worker 会话的当次证据。读取不创建命令，不预留槽位。 */
  @GetMapping("/point-admission")
  public ResponseEntity<?> pointAdmission(HttpServletRequest request) throws IOException {
    authorize(request);
    empty(request);

    var capabilities = environment.getProperty("gewu.worker-preparation.point-capabilities", "");
    var enabled = capabilities.isBlank() ? Set.<String>of() : Set.of(capabilities.split(","));
    return reply(200, new PointAdmission.Host(
        ledger.identity(), enabled, ledger.availableSlots()));
  }

  /** 仅汇报本宿主实际装配的备份任务，不向控制面暴露 Kafka 或存储凭据。 */
  @PostMapping(path="/backup-observation", consumes="application/json")
  public ResponseEntity<BackupObservation> backup(HttpServletRequest request) throws IOException {
    var query = readAsync(request, BackupObservation.Query.class);
    if (!ledger.identity().workerId().equals(query.workerId()))
      throw new ProtocolFailure("WORKER_TARGET_MISMATCH", 409);

    var source = new Source(new Identity(query.spaceId()), new Identity(query.sourceInstanceId()));
    var report = backups.flatMap(workers -> workers.find(source))
        .map(task -> task.observe(query))
        .orElseGet(() -> new BackupObservation(query, BackupObservation.State.DISABLED,
            System.currentTimeMillis(), null));
    return reply(200, report);
  }

  @GetMapping("/identity")
  public ResponseEntity<IdentityProof> identity(HttpServletRequest request) throws IOException {
    authorize(request);
    empty(request);
    return reply(200,ledger.identity());
  }

  @GetMapping("/sessions/{session}/preparations/{command}")
  public ResponseEntity<?> query(@PathVariable String session,@PathVariable String command,HttpServletRequest request) throws IOException {
    authorize(request);
    empty(request);
    var result = ledger.find(command,session);
    return result==null ? reply(404,Map.of("code","WORKER_COMMAND_NOT_FOUND")) : reply(200,result);
  }

  @PostMapping(path="/preparations",consumes="application/json")
  public ResponseEntity<Receipt> prepare(HttpServletRequest request) throws Exception {
    var command = read(request);
    return reply(200,ledger.prepare(command.commandId(),command.sessionId(),command.runId(),command.digest(),() -> loader.open(command)));
  }

  @PostMapping(path="/preparations/close",consumes="application/json")
  public ResponseEntity<Receipt> close(HttpServletRequest request) throws Exception {
    var command = read(request);
    return reply(200,ledger.close(command.commandId(),command.sessionId(),command.runId(),command.digest()));
  }

  @PostMapping(path="/initial-units",consumes="application/json")
  public ResponseEntity<InitialUnitPreparation.Ready> prepareUnits(HttpServletRequest request) throws IOException {
    return reply(200,ledger.prepareUnits(read(request)));
  }

  private RuntimeSamplingSession session() {
    return runtime.orElseThrow(() -> new ProtocolFailure("WORKER_RUNTIME_DISABLED", 409));
  }

  @PostMapping(path="/event/advance", consumes="application/json")
  public ResponseEntity<EventChannel.Result> advanceEvent(HttpServletRequest request) throws Exception {
    var start = readAsync(request, EventChannel.Start.class);
    var local = channel.orElseThrow(() -> new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409));
    try {
      return reply(200, session().events().advance(start, local));
    } catch (Exception error) {
      // 整机联验只保留错误类型和内部失败位置。输入、会话凭据和异常正文不得写入日志。
      var frame = Arrays.stream(error.getStackTrace()).filter(f -> f.getClassName().startsWith("io.gewu.platform."))
          .findFirst().map(StackTraceElement::toString).orElse("transport");
      org.slf4j.LoggerFactory.getLogger(PreparationController.class)
          .warn("EVENT_CHANNEL_STOPPED {} {}", error.getClass().getSimpleName(), frame);
      throw error;
    }
  }

  @PostMapping(path="/event/format", consumes="application/json")
  public ResponseEntity<CodecRef> eventFormat(HttpServletRequest request) throws IOException {
    return reply(200, session().events().format(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/event/reserve", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> reserveEvent(HttpServletRequest request) throws Exception {
    return reply(200, session().events().reserve(readAsync(request, EventChannel.Reserve.class)));
  }

  @PostMapping(path="/event/origins", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> eventOrigins(HttpServletRequest request) throws IOException {
    return reply(200, session().events().origins(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/event/release", consumes="application/json")
  public ResponseEntity<Receipt> releaseEvent(HttpServletRequest request) throws Exception {
    return reply(200, session().events().release(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/alarm/advance", consumes="application/json")
  public ResponseEntity<AlarmChannel.Result> advanceAlarm(HttpServletRequest request) throws Exception {
    var start = readAsync(request, AlarmChannel.Start.class);
    var local = channel.orElseThrow(() -> new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409));
    try {
      return reply(200, session().events().advance(start, local));
    } catch (Exception error) {
      // 整机联验只保留错误类型和内部失败位置。输入、会话凭据和异常正文不得写入日志。
      var frame = Arrays.stream(error.getStackTrace()).filter(f -> f.getClassName().startsWith("io.gewu.platform."))
          .findFirst().map(StackTraceElement::toString).orElse("transport");
      org.slf4j.LoggerFactory.getLogger(PreparationController.class)
          .warn("ALARM_CHANNEL_STOPPED {} {}", error.getClass().getSimpleName(), frame);
      throw error;
    }
  }

  @PostMapping(path="/alarm/format", consumes="application/json")
  public ResponseEntity<CodecRef> alarmFormat(HttpServletRequest request) throws IOException {
    return reply(200, session().events().alarmFormat(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/alarm/reserve", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> reserveAlarm(HttpServletRequest request) throws Exception {
    return reply(200, session().events().reserve(readAsync(request, AlarmChannel.Reserve.class)));
  }

  @PostMapping(path="/alarm/origins", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> alarmOrigins(HttpServletRequest request) throws IOException {
    return reply(200, session().events().alarmOrigins(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/alarm/release", consumes="application/json")
  public ResponseEntity<Receipt> releaseAlarm(HttpServletRequest request) throws Exception {
    return reply(200, session().events().releaseAlarm(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/meter/advance", consumes="application/json")
  public ResponseEntity<MeterChannel.Result> advanceMeter(HttpServletRequest request) throws Exception {
    var start = readAsync(request, MeterChannel.Start.class);
    var local = channel.orElseThrow(() -> new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409));
    try {
      return reply(200, session().events().advance(start, local));
    } catch (Exception error) {
      // 整机联验只保留错误类型和内部失败位置。输入、会话凭据和异常正文不得写入日志。
      var frame = Arrays.stream(error.getStackTrace()).filter(f -> f.getClassName().startsWith("io.gewu.platform."))
          .findFirst().map(StackTraceElement::toString).orElse("transport");
      org.slf4j.LoggerFactory.getLogger(PreparationController.class)
          .warn("METER_CHANNEL_STOPPED {} {}", error.getClass().getSimpleName(), frame);
      throw error;
    }
  }

  @PostMapping(path="/meter/format", consumes="application/json")
  public ResponseEntity<CodecRef> meterFormat(HttpServletRequest request) throws IOException {
    return reply(200, session().events().meterFormat(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/meter/reserve", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> reserveMeter(HttpServletRequest request) throws Exception {
    return reply(200, session().events().reserve(readAsync(request, MeterChannel.Reserve.class)));
  }

  @PostMapping(path="/meter/origins", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> meterOrigins(HttpServletRequest request) throws IOException {
    return reply(200, session().events().meterOrigins(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/meter/release", consumes="application/json")
  public ResponseEntity<Receipt> releaseMeter(HttpServletRequest request) throws Exception {
    return reply(200, session().events().releaseMeter(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/power/advance", consumes="application/json")
  public ResponseEntity<PowerChannel.Result> advancePower(HttpServletRequest request) throws Exception {
    return power(request, true);
  }

  @PostMapping(path="/power/original", consumes="application/json")
  public ResponseEntity<PowerChannel.Result> originalPower(HttpServletRequest request) throws Exception {
    return power(request, false);
  }

  private ResponseEntity<PowerChannel.Result> power(HttpServletRequest request, boolean execute) throws Exception {
    var start = readAsync(request, PowerChannel.Start.class);
    var local = channel.orElseThrow(() -> new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409));
    return reply(200, session().events().power(start, local, execute));
  }

  @PostMapping(path="/power/format", consumes="application/json")
  public ResponseEntity<CodecRef> powerFormat(HttpServletRequest request) throws IOException {
    return reply(200, session().events().powerFormat(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/power/reserve", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> reservePower(HttpServletRequest request) throws Exception {
    return reply(200, session().events().reserve(readAsync(request, PowerChannel.Reserve.class)));
  }

  @PostMapping(path="/power/origins", consumes="application/json")
  public ResponseEntity<EventChannel.Prepared> powerOrigins(HttpServletRequest request) throws IOException {
    return reply(200, session().events().powerOrigins(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/power/release", consumes="application/json")
  public ResponseEntity<Receipt> releasePower(HttpServletRequest request) throws Exception {
    return reply(200, session().events().releasePower(readAsync(request, EventChannel.Key.class)));
  }

  @PostMapping(path="/runtime/observe", consumes="application/json")
  public ResponseEntity<?> observe(HttpServletRequest request) throws Exception {
    var start = readAsync(request, io.gewu.platform.plan.SamplingChannel.Start.class);
    return reply(200, session().observe(start));
  }

  /** 内部带原件的查证沿用受保护的 JSON RPC，绝不转入执行入口。 */
  @PostMapping(path="/runtime/completed", consumes="application/json")
  public ResponseEntity<?> completed(HttpServletRequest request) throws Exception {
    var start = readAsync(request, io.gewu.platform.plan.SamplingChannel.Start.class);
    if (channel.isEmpty()) throw new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409);
    return reply(200, session().completed(start)
        .orElseThrow(() -> new ProtocolFailure("CHANNEL_RESULT_UNKNOWN", 409)));
  }

  @PostMapping(path="/runtime/resident/{action}", consumes="application/json")
  public ResponseEntity<?> resident(HttpServletRequest request, @PathVariable SamplingChannel.Action action)
      throws Exception {
    var start = readAsync(request, SamplingChannel.Start.class);
    var local = channel.orElseThrow(() -> new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409));
    return reply(200, session().resident(start, local, action));
  }

  @PostMapping(path="/runtime/advance", consumes="application/json")
  public ResponseEntity<?> advance(HttpServletRequest request) throws Exception {
    var start = readAsync(request, io.gewu.platform.plan.SamplingChannel.Start.class);
    var local = channel.orElseThrow(() -> new ProtocolFailure("WORKER_CHANNEL_DISABLED", 409));
    try {
      return reply(200, session().advance(start, local));
    } catch (Exception error) {
      // 仅记录内部失败位置，来源原文、包信息、授权与客户端异常消息不得进入运行日志。
      var frame = Arrays.stream(error.getStackTrace()).filter(f -> f.getClassName().startsWith("io.gewu.platform."))
          .findFirst().map(StackTraceElement::toString).orElse("transport");
      org.slf4j.LoggerFactory.getLogger(PreparationController.class)
          .warn("SAMPLING_CHANNEL_STOPPED {} {}", error.getClass().getSimpleName(), frame);
      throw error;
    }
  }

  @PostMapping(path="/runtime/format", consumes="application/json")
  public ResponseEntity<CodecRef> format(HttpServletRequest request) throws IOException {
    var key = readAsync(request, Key.class);
    return reply(200, session().format(key));
  }

  @PostMapping(path="/runtime/reserve", consumes="application/json")
  public ResponseEntity<Prepared> reserve(HttpServletRequest request) throws Exception {
    var reservation = readAsync(request, Reserve.class);
    return reply(200, session().reserve(reservation));
  }

  @PostMapping(path="/runtime/origins", consumes="application/json")
  public ResponseEntity<Prepared> origins(HttpServletRequest request) throws IOException {
    var key = readAsync(request, Key.class);
    return reply(200, session().origins(key));
  }

  @PostMapping(path="/runtime/release", consumes="application/json")
  public ResponseEntity<Receipt> release(HttpServletRequest request) throws Exception {
    var key = readAsync(request, Key.class);
    return reply(200, session().release(key));
  }

  @PostMapping(path="/sampling-activations", consumes="application/json")
  public ResponseEntity<io.gewu.platform.plan.SamplingActivation.Ack> activate(HttpServletRequest request) throws IOException {
    var activation = readAsync(request, io.gewu.platform.plan.SamplingActivation.class);
    return reply(200, ledger.activate(activation));
  }

  @PostMapping(path="/sampling-boundaries", consumes="application/json")
  public ResponseEntity<SamplingTransfer.Report> boundaries(HttpServletRequest request) throws IOException {
    return reply(200, ledger.boundaries(readAsync(request, SamplingTransfer.Query.class)));
  }

  @PostMapping(path="/run-diagnostics", consumes="application/json")
  public ResponseEntity<RunDiagnostics.Report> diagnostics(HttpServletRequest request) throws IOException {
    return reply(200, ledger.diagnostics(readAsync(request, RunDiagnostics.Query.class)));
  }

  @PostMapping(path="/sample-round",consumes="application/json")
  public ResponseEntity<SampleRound.Result> sampleRound(HttpServletRequest request) throws IOException {
    authorize(request);
    var body=request.getInputStream().readNBytes(SampleRound.MAX_REQUEST_BYTES+1);
    if (body.length>SampleRound.MAX_REQUEST_BYTES) throw new ProtocolFailure("WORKER_REQUEST_LIMIT",413);
    var work=WorkerPreparationCodec.read(body,SampleRound.Work.class);
    if (work==null) throw new IllegalArgumentException("WORKER_COMMAND_REQUIRED");
    try {
      return reply(200,ledger.execute(work));
    } catch (LinkageError | AssertionError fault) {
      throw new ProtocolFailure("WORKER_CALLBACK_FAILED",422);
    }
  }

  @PostMapping(path = "/event-time-round", consumes = "application/json")
  public ResponseEntity<ExecutionFrame> eventTimeRound(HttpServletRequest request) throws IOException {
    authorize(request);
    var body = request.getInputStream().readNBytes(WorkerPreparationCodec.MAX_BYTES + 1);
    if (body.length > WorkerPreparationCodec.MAX_BYTES) throw new ProtocolFailure("WORKER_REQUEST_LIMIT", 413);
    var work = WorkerPreparationCodec.read(body, TimeExecutionWork.Dispatch.class);
    if (work == null) throw new IllegalArgumentException("WORKER_COMMAND_REQUIRED");
    try {
      return reply(200, ledger.executeTime(work));
    } catch (LinkageError | AssertionError fault) {
      throw new ProtocolFailure("WORKER_CALLBACK_FAILED", 422);
    }
  }

  @PostMapping(path = "/event-time-data-batch", consumes = "application/json")
  public ResponseEntity<String> eventTimeDataBatch(HttpServletRequest request) throws IOException {
    var batch = readAsync(request, TimeDataBatch.class);
    var frames = new ArrayList<ExecutionFrame>();
    try {
      // 共用阶段实例仍按原 Lane 顺序调用。这里只计算候选帧，提交和回执责任留在控制面。
      for (var work : batch.rounds()) frames.add(ledger.executeTime(work));
    } catch (RuntimeException | LinkageError | AssertionError fault) {
      throw new ProtocolFailure("WORKER_TIME_BATCH_REJECTED", 422);
    }

    String result = WorkerPreparationCodec.write(new TimeDataBatch.Result(frames));
    if (result.getBytes(StandardCharsets.UTF_8).length > WorkerPreparationCodec.MAX_BYTES) {
      throw new ProtocolFailure("WORKER_TIME_BATCH_RESULT_LIMIT", 413);
    }
    return reply(200, result);
  }

  @PostMapping(path="/time-unit-preparation", consumes="application/json")
  public ResponseEntity<TimeUnitPreparation.Ready> installTimeUnit(HttpServletRequest request) throws IOException {
    return reply(200, ledger.installTimeUnit(readAsync(request, TimeUnitPreparation.Dispatch.class)));
  }

  @PostMapping(path="/strict-async/start", consumes="application/json")
  public ResponseEntity<StartFrame> startAsync(HttpServletRequest request) throws IOException {
    var work = readAsync(request,Start.class);
    var slot = ledger.async(work.target());
    return reply(200,slot.execution().start(work,slot.layout()));
  }

  @PostMapping(path="/strict-async/execute", consumes="application/json")
  public ResponseEntity<Outcome> executeAsync(HttpServletRequest request) throws IOException {
    var work = readAsync(request,Attempt.class);
    var slot = ledger.async(work.target());
    return reply(200,slot.execution().execute(work,slot.layout()));
  }

  @PostMapping(path="/strict-async/complete", consumes="application/json")
  public ResponseEntity<EndFrame> completeAsync(HttpServletRequest request) throws IOException {
    var work = readAsync(request,Complete.class);
    var slot = ledger.async(work.target());
    return reply(200,slot.execution().complete(work,slot.layout()));
  }

  @PostMapping(path="/strict-async/timer", consumes="application/json")
  public ResponseEntity<TimerFrame> timerAsync(HttpServletRequest request) throws IOException {
    var work = readAsync(request,TimerWork.class);
    var slot = ledger.async(work.target());
    return reply(200,slot.execution().timer(work,slot.layout()));
  }

  private <T> T readAsync(HttpServletRequest request,Class<T> type) throws IOException {
    authorize(request);
    byte[] body = request.getInputStream().readNBytes(WorkerPreparationCodec.MAX_BYTES+1);
    if (body.length > WorkerPreparationCodec.MAX_BYTES) throw new ProtocolFailure("WORKER_REQUEST_LIMIT",413);
    return Objects.requireNonNull(WorkerPreparationCodec.read(body,type));
  }

  private Command read(HttpServletRequest request) throws IOException {
    authorize(request);
    byte[] body = request.getInputStream().readNBytes(WorkerPreparationCodec.MAX_BYTES+1);
    if (body.length>WorkerPreparationCodec.MAX_BYTES) throw new ProtocolFailure("WORKER_REQUEST_LIMIT",413);
    var command = WorkerPreparationCodec.read(body,Command.class);
    if (command==null) throw new IllegalArgumentException("WORKER_COMMAND_REQUIRED");
    if (!ledger.identity().workerId().equals(command.workerId())) throw new ProtocolFailure("WORKER_TARGET_MISMATCH",409);
    return command;
  }

  private void authorize(HttpServletRequest request) {
    if (request.getQueryString()!=null || request.getHeader("Authorization")!=null)
      throw new ProtocolFailure("WORKER_REQUEST_INVALID",400);
    var headers = Collections.list(request.getHeaders("X-Gewu-Worker-Control-Authorization"));
    if (headers.size()!=1 || !headers.get(0).matches("Bearer [A-Za-z0-9_-]{32,256}")
        || !MessageDigest.isEqual(token,headers.get(0).substring(7).getBytes(StandardCharsets.UTF_8)))
      throw new ProtocolFailure("WORKER_CONTROL_FORBIDDEN",403);
  }

  private static void empty(HttpServletRequest request) throws IOException {
    if (request.getInputStream().read()!=-1) throw new ProtocolFailure("WORKER_REQUEST_INVALID",400);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String,String>> failure(Exception error) {
    if (error instanceof ProtocolFailure problem) return reply(problem.status,Map.of("code",problem.getMessage()));
    if (error instanceof PassiveOperatorLoader.LivePluginThreads pending)
      return reply(503,Map.of("code",pending.getMessage()));
    if (error instanceof PackageMaterialClient.SdkMismatch mismatch) return reply(409,Map.of("code",mismatch.getMessage()));
    if (error instanceof PackageMaterialClient.Unavailable) return reply(409,Map.of("code","WORKER_PACKAGE_NOT_AVAILABLE"));
    if (error instanceof IllegalArgumentException || error instanceof JacksonException)
      return reply(400,Map.of("code","WORKER_REQUEST_INVALID"));
    if (error instanceof IllegalStateException && error.getMessage()!=null && Set.of("WORKER_COMMAND_CONFLICT","WORKER_SESSION_CHANGED",
        "CHANNEL_GENERATION_CONFLICT","CHANNEL_NOT_STOPPED","WORKER_RUNTIME_DRAINING",
        "WORKER_RUNTIME_CAPACITY","WORKER_RUNTIME_REQUIRED","WORKER_RUNTIME_RELEASED",
        "INCOMPLETE_RESTORE_GROUP","RECOVERY_BASE_MISMATCH",
        "WORKER_COMMAND_CAPACITY","WORKER_OPERATORS_NOT_PREPARED","WORKER_ROUND_TARGET_MISMATCH","WORKER_ROUND_CONFLICT",
        "WORKER_PACKAGE_CAPABILITY_UNSUPPORTED","WORKER_STAGE_PREPARATION_PROFILE_UNSUPPORTED",
        "WORKER_TIME_COPY_TARGET_MISMATCH","WORKER_TIME_COPY_FRONTIER_CHANGED","WORKER_TIME_COPY_CAPACITY",
        "STRICT_ASYNC_UNIT_PENDING","STRICT_ASYNC_CAPACITY",
        "STRICT_ASYNC_DISABLED","STRICT_ASYNC_OBSOLETE_WORK","STRICT_ASYNC_EXECUTOR_STILL_RUNNING").contains(error.getMessage()))
      return reply(409,Map.of("code",error.getMessage()));
    return reply(503,Map.of("code","WORKER_PREPARATION_RESULT_UNKNOWN"));
  }

  private static <T> ResponseEntity<T> reply(int status,T body) {
    return ResponseEntity.status(status).header("Cache-Control","no-store").header("X-Content-Type-Options","nosniff").body(body);
  }

  private static final class ProtocolFailure extends RuntimeException {
    private final int status;
    private ProtocolFailure(String code,int status) { super(code); this.status = status; }
  }
}
