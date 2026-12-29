package io.gewu.platform.control.client;

import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.plan.EventChannel;
import io.gewu.platform.plan.AlarmChannel;
import io.gewu.platform.plan.MeterChannel;
import io.gewu.platform.plan.PowerChannel;

import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.SamplingTransfer;
import io.gewu.platform.plan.RunDiagnostics;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.application.WorkerPreparationAuthority;
import io.gewu.platform.control.application.SamplingRuntimeWire;
import io.gewu.platform.contracts.CodecRef;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.net.URI;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 内部 Worker 客户端，查询和回执始终使用同一已持久化命令。 */
public final class HttpWorkerPreparationClient implements WorkerPreparationAuthority {
  private final URI origin;
  private final String token;
  private final Duration timeout;
  private final FeignJsonTransport client;

  public HttpWorkerPreparationClient(String origin,String token,Duration timeout) {
    this.origin = URI.create(origin);
    if (!Set.of("http","https").contains(this.origin.getScheme()) || this.origin.getHost()==null
        || this.origin.getRawUserInfo()!=null || this.origin.getRawQuery()!=null || this.origin.getRawFragment()!=null
        || !Set.of("","/").contains(this.origin.getRawPath())) throw new IllegalArgumentException("CONTROL_WORKER_ORIGIN_REQUIRED");
    if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("CONTROL_WORKER_TOKEN_REQUIRED");
    if (timeout.toMillis()<100 || timeout.toMillis()>60_000) throw new IllegalArgumentException("CONTROL_WORKER_TIMEOUT_RANGE");
    this.token = token;
    this.timeout = timeout;
    client = new FeignJsonTransport(timeout);
  }

  public BackupObservation backup(BackupObservation.Query query) {
    return exchange("POST", "/internal/worker/backup-observation",
        WorkerPreparationCodec.write(query), BackupObservation.class);
  }

  @Override public PointAdmission.Host pointHost() {
    return exchange("GET", "/internal/worker/point-admission", "", PointAdmission.Host.class);
  }

  public IdentityProof identity() {
    return exchange("GET","/internal/worker/identity","",IdentityProof.class);
  }

  private String eventPath(EventChannel.Key key, String action) {
    if (io.gewu.platform.plan.PowerPlan.uses(key.command().plan())) return "/internal/worker/power/" + action;
    if (io.gewu.platform.plan.MeterPlan.uses(key.command().plan())) return "/internal/worker/meter/" + action;
    return (io.gewu.platform.plan.AlarmPlan.uses(key.command().plan())
        ? "/internal/worker/alarm/" : "/internal/worker/event/") + action;
  }

  @Override public PowerChannel.Result advance(PowerChannel.Start start) {
    return exchange("POST", "/internal/worker/power/advance", WorkerPreparationCodec.write(start),
        PowerChannel.Result.class);
  }

  @Override public PowerChannel.Result original(PowerChannel.Start start) {
    return exchange("POST", "/internal/worker/power/original", WorkerPreparationCodec.write(start),
        PowerChannel.Result.class);
  }

  @Override public EventChannel.Prepared reserve(PowerChannel.Reserve request) {
    return exchange("POST", "/internal/worker/power/reserve", WorkerPreparationCodec.write(request),
        EventChannel.Prepared.class);
  }

  @Override public EventChannel.Prepared reserve(MeterChannel.Reserve request) {
    return exchange("POST", "/internal/worker/meter/reserve", WorkerPreparationCodec.write(request),
        EventChannel.Prepared.class);
  }

  @Override public MeterChannel.Result advance(MeterChannel.Start start) {
    return exchange("POST", "/internal/worker/meter/advance", WorkerPreparationCodec.write(start),
        MeterChannel.Result.class);
  }

  @Override public EventChannel.Prepared reserve(AlarmChannel.Reserve request) {
    return exchange("POST", "/internal/worker/alarm/reserve", WorkerPreparationCodec.write(request),
        EventChannel.Prepared.class);
  }

  @Override public AlarmChannel.Result advance(AlarmChannel.Start start) {
    return exchange("POST", "/internal/worker/alarm/advance", WorkerPreparationCodec.write(start),
        AlarmChannel.Result.class);
  }

  @Override public CodecRef format(EventChannel.Key key) {
    return exchange("POST", eventPath(key, "format"), WorkerPreparationCodec.write(key), CodecRef.class);
  }

  @Override public EventChannel.Prepared reserve(EventChannel.Reserve request) {
    return exchange("POST", "/internal/worker/event/reserve", WorkerPreparationCodec.write(request),
        EventChannel.Prepared.class);
  }

  @Override public EventChannel.Prepared origins(EventChannel.Key key) {
    return exchange("POST", eventPath(key, "origins"), WorkerPreparationCodec.write(key),
        EventChannel.Prepared.class);
  }

  @Override public Receipt release(EventChannel.Key key) {
    return proof(exchange("POST", eventPath(key, "release"), WorkerPreparationCodec.write(key),
        Receipt.class), key.command());
  }

  @Override public EventChannel.Result advance(EventChannel.Start start) {
    return exchange("POST", "/internal/worker/event/advance", WorkerPreparationCodec.write(start),
        EventChannel.Result.class);
  }

  @Override public SamplingChannel.ResidentReceipt resident(SamplingChannel.Start start, SamplingChannel.Action action) {
    return exchange("POST", "/internal/worker/runtime/resident/" + action.name(),
        WorkerPreparationCodec.write(start), SamplingChannel.ResidentReceipt.class);
  }

  @Override public io.gewu.platform.plan.SamplingChannel.Result completed(io.gewu.platform.plan.SamplingChannel.Start start) {
    try {
      return exchange("POST", "/internal/worker/runtime/completed", WorkerPreparationCodec.write(start),
          io.gewu.platform.plan.SamplingChannel.Result.class);
    } catch (RunStartException failure) {
      if (failure.status() == 409 && "CHANNEL_RESULT_UNKNOWN".equals(failure.code()))
        throw new RunStartException("CHANNEL_RESULT_UNKNOWN", 503);
      throw failure;
    }
  }

  @Override public io.gewu.platform.plan.SamplingChannel.Snapshot observe(io.gewu.platform.plan.SamplingChannel.Start start) {
    return exchange("POST", "/internal/worker/runtime/observe", WorkerPreparationCodec.write(start),
        io.gewu.platform.plan.SamplingChannel.Snapshot.class);
  }

  @Override public io.gewu.platform.plan.SamplingChannel.Result advance(io.gewu.platform.plan.SamplingChannel.Start start) {
    return exchange("POST", "/internal/worker/runtime/advance", WorkerPreparationCodec.write(start),
        io.gewu.platform.plan.SamplingChannel.Result.class);
  }

  @Override public CodecRef format(SamplingRuntimeWire.Key key) {
    return exchange("POST", "/internal/worker/runtime/format", WorkerPreparationCodec.write(key), CodecRef.class);
  }

  @Override public SamplingRuntimeWire.Prepared reserve(SamplingRuntimeWire.Reserve request) {
    return exchange("POST", "/internal/worker/runtime/reserve", WorkerPreparationCodec.write(request),
        SamplingRuntimeWire.Prepared.class);
  }

  @Override public SamplingRuntimeWire.Prepared origins(SamplingRuntimeWire.Key key) {
    return exchange("POST", "/internal/worker/runtime/origins", WorkerPreparationCodec.write(key),
        SamplingRuntimeWire.Prepared.class);
  }

  @Override public Receipt release(SamplingRuntimeWire.Key key) {
    return proof(exchange("POST", "/internal/worker/runtime/release", WorkerPreparationCodec.write(key),
        Receipt.class), key.command());
  }

  @Override public io.gewu.platform.plan.SamplingActivation.Ack activate(io.gewu.platform.plan.SamplingActivation request) {
    return exchange("POST", "/internal/worker/sampling-activations", WorkerPreparationCodec.write(request),
        io.gewu.platform.plan.SamplingActivation.Ack.class);
  }

  @Override public SamplingTransfer.Report boundaries(SamplingTransfer.Query query) {
    return exchange("POST", "/internal/worker/sampling-boundaries", WorkerPreparationCodec.write(query),
        SamplingTransfer.Report.class);
  }

  @Override public RunDiagnostics.Report diagnostics(RunDiagnostics.Query query) {
    return exchange("POST", "/internal/worker/run-diagnostics", WorkerPreparationCodec.write(query),
        RunDiagnostics.Report.class);
  }

  public Receipt query(Command command) {
    try {
      return proof(exchange("GET","/internal/worker/sessions/"+command.sessionId()+"/preparations/"+command.commandId(),"",
          Receipt.class),command);
    } catch (RunStartException missing) {
      if (missing.status()==404 && missing.code().equals("WORKER_COMMAND_NOT_FOUND")) return null;
      throw missing;
    }
  }

  public Receipt prepare(Command command) {
    return proof(exchange("POST","/internal/worker/preparations",WorkerPreparationCodec.write(command),Receipt.class),command);
  }

  public InitialUnitPreparation.Ready prepareUnits(Command command) {
    var ready = exchange("POST","/internal/worker/initial-units",WorkerPreparationCodec.write(command),
        InitialUnitPreparation.Ready.class);
    try {
      ready.require(command,InitialUnitPreparation.Layout.from(command));
      return ready;
    } catch (IllegalArgumentException mismatch) {
      throw new RunStartException("WORKER_UNIT_RECEIPT_MISMATCH",502);
    }
  }

  public Receipt close(Command command) {
    return proof(exchange("POST","/internal/worker/preparations/close",WorkerPreparationCodec.write(command),Receipt.class),command);
  }

  @Override public StartFrame startStrict(Start work) {
    return exchange("POST","/internal/worker/strict-async/start",WorkerPreparationCodec.write(work),StartFrame.class);
  }
  @Override public Outcome executeStrict(Attempt work) {
    return exchange("POST","/internal/worker/strict-async/execute",WorkerPreparationCodec.write(work),Outcome.class);
  }
  @Override public EndFrame completeStrict(Complete work) {
    return exchange("POST","/internal/worker/strict-async/complete",WorkerPreparationCodec.write(work),EndFrame.class);
  }
  @Override public TimerFrame fireStrict(TimerWork work) {
    return exchange("POST","/internal/worker/strict-async/timer",WorkerPreparationCodec.write(work),TimerFrame.class);
  }

  public SampleRound.Result execute(SampleRound.Work work) {
    var result=exchange("POST","/internal/worker/sample-round",WorkerPreparationCodec.write(work),SampleRound.Result.class);
    try { result.require(work); return result; }
    catch (IllegalArgumentException invalid) { throw new RunStartException("WORKER_ROUND_RESULT_MISMATCH",502); }
  }

  @Override
  public ExecutionFrame executeTime(TimeExecutionWork.Dispatch work) {
    String payload = WorkerPreparationCodec.write(work);
    if (payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > WorkerPreparationCodec.MAX_BYTES) {
      throw new RunStartException("WORKER_TIME_REQUEST_LIMIT", 409);
    }
    var candidate = exchange("POST", "/internal/worker/event-time-round", payload, ExecutionFrame.class);
    if (!work.work().round().equals(candidate.round())) throw new RunStartException("WORKER_ROUND_RESULT_MISMATCH", 502);
    return candidate;
  }

  @Override
  public TimeDataBatch.Result executeTimeBatch(TimeDataBatch batch) {
    String payload = WorkerPreparationCodec.write(batch);
    if (payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > WorkerPreparationCodec.MAX_BYTES) {
      throw new RunStartException("WORKER_TIME_BATCH_REQUEST_LIMIT", 413);
    }
    return exchange("POST", "/internal/worker/event-time-data-batch", payload, TimeDataBatch.Result.class);
  }

  @Override
  public TimeUnitPreparation.Ready installTimeUnit(TimeUnitPreparation.Dispatch request) {
    var body = WorkerPreparationCodec.write(request);
    if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > WorkerPreparationCodec.MAX_BYTES) {
      throw new RunStartException("WORKER_TIME_COPY_LIMIT", 409);
    }
    var result = exchange("POST", "/internal/worker/time-unit-preparation", body, TimeUnitPreparation.Ready.class);
    var copy = request.copy();
    if (!request.commandId().equals(result.commandId()) || !request.sessionId().equals(result.sessionId())
        || !copy.migrationId().equals(result.migrationId()) || !copy.through().equals(result.through())
        || !copy.digest().equals(result.copyDigest())) {
      throw new RunStartException("WORKER_TIME_COPY_RECEIPT_MISMATCH", 502);
    }
    return result;
  }

  private static Receipt proof(Receipt receipt,Command command) {
    try {
      receipt.require(command);
      return receipt;
    } catch (RuntimeException mismatch) {
      throw new RunStartException("WORKER_RECEIPT_MISMATCH",502);
    }
  }

  private <T> T exchange(String method,String path,String body,Class<T> type) {
    FeignJsonTransport.Reply response;
    try {
      var headers = Map.of("X-Gewu-Worker-Control-Authorization", "Bearer " + token,
          "Accept", "application/json", "Content-Type", "application/json");
      // 同一 Worker 会话的命令必须投递到明确地址，任何失联都由控制面按原会话判断。
      int limit = type == SampleRound.Result.class ? SampleRound.MAX_REQUEST_BYTES
          : type == SamplingRuntimeWire.Prepared.class || type == io.gewu.platform.plan.SamplingChannel.Result.class
              || type == PowerChannel.Result.class || type == ExecutionFrame.class
              || type == TimeDataBatch.Result.class || type == StartFrame.class
              || type == Outcome.class || type == EndFrame.class || type == TimerFrame.class
          ? WorkerPreparationCodec.MAX_BYTES : 65536;
      response = client.send(method, origin.resolve(path), headers, body, timeout, limit);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unknown();
    } catch (java.io.IOException unavailable) {
      throw unknown();
    }
    if (type == TimeDataBatch.Result.class && response.statusCode() == 404) {
      throw new RunStartException("WORKER_TIME_BATCH_UNAVAILABLE", 404);
    }
    if (!response.headers().firstValue("Content-Type").map(value -> value.split(";",2)[0].strip()
        .equalsIgnoreCase("application/json")).orElse(false)) throw unknown();
    if (response.statusCode()==200) {
      try { return Objects.requireNonNull(WorkerPreparationCodec.read(response.body(),type)); }
      catch (RuntimeException invalid) { throw new RunStartException("WORKER_RECEIPT_MISMATCH",502); }
    }
    int status = response.statusCode();
    if (status>=400 && status<500) {
      String code;
      try { code = ControlJson.text(ControlJson.read(response.body(),JsonNode.class),"code"); }
      catch (RuntimeException invalid) { throw unknown(); }
      if (code.matches("[A-Z][A-Z0-9_]{0,63}")) throw new RunStartException(code,status);
    }
    throw unknown();
  }

  private static RunStartException unknown() { return new RunStartException("WORKER_PREPARATION_RESULT_UNKNOWN",503); }
}
