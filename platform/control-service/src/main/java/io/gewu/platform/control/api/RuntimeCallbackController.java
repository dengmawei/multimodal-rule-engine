package io.gewu.platform.control.api;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.application.SamplingRuntimeSessions;
import io.gewu.platform.control.application.SamplingRuntimeWire.Call;
import io.gewu.platform.control.domain.RunTransfer;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.AlarmDeliveryCall;
import jakarta.servlet.http.HttpServletRequest;
import java.security.MessageDigest;
import java.util.Collections;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 会话通道仅接受已配置 Worker 的授权头和本次受理凭据。不得由网关转成普通用户入口。 */
@RestController
@ConditionalOnProperty(name={"gewu.managed-runs.enabled", "gewu.managed-runs.sampling-enabled"}, havingValue="true")
public final class RuntimeCallbackController {
  public static final class Credential {
    private final byte[] expected;
    public Credential(String token) {
      if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("CONTROL_WORKER_TOKEN_REQUIRED");
      expected = ("Bearer " + token).getBytes(UTF_8);
    }
  }

  private final SamplingRuntimeSessions sessions;
  private final Credential credential;

  public RuntimeCallbackController(SamplingRuntimeSessions sessions, Credential credential) {
    this.sessions = sessions;
    this.credential = credential;
  }

  @PostMapping(path="/internal/control/runtime/{operation}", consumes="application/json", produces="application/json")
  public ResponseEntity<byte[]> callback(@PathVariable String operation, HttpServletRequest request)
      throws java.io.IOException {
    var header = Collections.list(request.getHeaders("X-Gewu-Worker-Control-Authorization"));
    if (request.getQueryString() != null || header.size() != 1
        || !MessageDigest.isEqual(credential.expected, header.get(0).getBytes(UTF_8))) throw new SecurityException();

    var bytes = request.getInputStream().readNBytes(WorkerPreparationCodec.MAX_BYTES + 1);
    var digest = PackageDigest.ofBytes(bytes);
    Object reply = AlarmDeliveryCall.supports(operation)
        ? sessions.alarmDelivery(operation, WorkerPreparationCodec.read(bytes, AlarmDeliveryCall.class), digest)
        : "segment".equals(operation)
        ? sessions.checkSegment(WorkerPreparationCodec.read(bytes, io.gewu.platform.plan.SamplingChannel.Start.class), digest)
        : "event".equals(operation)
        ? sessions.checkEvent(WorkerPreparationCodec.read(bytes, io.gewu.platform.plan.EventChannel.Start.class), digest)
        : "power".equals(operation)
        ? sessions.checkPower(WorkerPreparationCodec.read(bytes, io.gewu.platform.plan.PowerChannel.Start.class), digest)
        : "alarm".equals(operation)
        ? sessions.checkAlarm(WorkerPreparationCodec.read(bytes, io.gewu.platform.plan.AlarmChannel.Start.class), digest)
        : "meter".equals(operation)
        ? sessions.checkMeter(WorkerPreparationCodec.read(bytes, io.gewu.platform.plan.MeterChannel.Start.class), digest)
        : sessions.callback(operation, WorkerPreparationCodec.read(bytes, Call.class), digest);
    return ResponseEntity.ok().header("Cache-Control", "no-store").header("Content-Type", "application/json")
        .body(WorkerPreparationCodec.write(reply).getBytes(UTF_8));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Void> failure(Exception error) {
    int status = error instanceof SecurityException ? 403 : error instanceof RunTransfer.Refused ? 409
        : error instanceof IllegalArgumentException ? 400 : 503;
    return ResponseEntity.status(status).header("Cache-Control", "no-store").build();
  }
}
