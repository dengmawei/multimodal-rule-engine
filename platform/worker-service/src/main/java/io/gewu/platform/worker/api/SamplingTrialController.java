package io.gewu.platform.worker.api;

import io.gewu.platform.plan.SamplingTrial;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.host.SamplingTrialHost;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "gewu.sampling-trial.enabled", havingValue = "true")
public final class SamplingTrialController {
  private final SamplingTrialHost host;
  private final String authorization;

  public SamplingTrialController(Environment env) {
    var token = env.getRequiredProperty("gewu.sampling-trial.service-token");
    if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("TRIAL_TOKEN_REQUIRED");
    authorization = "Bearer " + token;
    host = new SamplingTrialHost(Path.of(env.getRequiredProperty("gewu.sampling-trial.package-directory")));
  }

  @PostMapping(path = "/internal/worker/sampling-trial", consumes = "application/json", produces = "application/json")
  public ResponseEntity<?> run(HttpServletRequest request) {
    if (!Collections.list(request.getHeaders("X-Gewu-Service-Authorization")).equals(List.of(authorization)))
      return ResponseEntity.status(403).build();

    try {
      var bytes = request.getInputStream().readNBytes(WorkerPreparationCodec.MAX_BYTES + 1);
      var command = WorkerPreparationCodec.read(bytes, SamplingTrial.Command.class);
      return ResponseEntity.ok(host.run(command));
    } catch (IllegalArgumentException invalid) {
      return ResponseEntity.unprocessableEntity().body(Map.of("code", "TRIAL_EXECUTION_REJECTED"));
    } catch (Exception | LinkageError | AssertionError failure) {
      if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
      return ResponseEntity.status(503).body(Map.of("code", "TRIAL_WORKER_UNAVAILABLE"));
    }
  }
}
