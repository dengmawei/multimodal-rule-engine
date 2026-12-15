package io.gewu.platform.verification;

import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.NodeRequirements;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static io.gewu.platform.verification.PreviewApplicationsIT.base;
import static io.gewu.platform.verification.PreviewApplicationsIT.port;
import static io.gewu.platform.verification.PeriodApplicationsIT.properties;
import static io.gewu.platform.verification.PreviewApplicationsIT.save;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 两个独立进程的 Worker 会话及寻址夹具。此检查发生在部署阶段副本之前。 */
class WorkerPlacementApplicationsIT {
  private record ProcessIdentity(Process process, String origin, IdentityProof identity) {}
  @TempDir private Path root;

  @Test
  void distinctWorkerProcessesOfferCompatibleSdkAndRejectAnotherWorkersSession() throws Exception {
    var output = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp16/worker-pair-" + UUID.randomUUID()));
    var control = UUID.randomUUID().toString();
    var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    var profile = root.resolve("execution-profile.json");
    var capabilities = new SamplePlanAdmission.Profile(Set.of(), Set.of(),
        Set.of(NodeRequirements.Time.POINT_EVENT_TIME_MS_V1), Set.of(), Set.of(), Set.of());
    Files.writeString(profile, WorkerPreparationCodec.write(capabilities));
    var workers = new java.util.ArrayList<Process>();
    try {
      var first = start(root, output, profile, control, "worker-a", http, workers);
      var second = start(root, output, profile, control, "worker-b", http, workers);
      assertNotEquals(first.process().pid(), second.process().pid());
      assertNotEquals(first.identity().sessionId(), second.identity().sessionId());
      assertEquals(first.identity().sdkDigest(), second.identity().sdkDigest());

      // 构造尚无准备命令的查回路由。正确会话报告原命令不存在，跨 Worker 的旧会话应明确拒绝。
      var ownPath = "/internal/worker/sessions/" + second.identity().sessionId() + "/preparations/absent";
      var stalePath = "/internal/worker/sessions/" + first.identity().sessionId() + "/preparations/absent";
      var own = get(http, second.origin() + ownPath, control);
      var stale = get(http, second.origin() + stalePath, control);
      assertEquals(404, own.statusCode());
      assertEquals(409, stale.statusCode());
      assertTrue(stale.body().contains("WORKER_SESSION_CHANGED"), stale::body);
      Files.writeString(output.resolve("worker-sessions.json"), WorkerPreparationCodec.write(Map.of(
          "pids", List.of(first.process().pid(), second.process().pid()),
          "sessions", List.of(first.identity(), second.identity()),
          "missingCommandStatus", own.statusCode(), "wrongSessionStatus", stale.statusCode())));
    } finally {
      for (var process : workers) PreviewApplicationsIT.stop(process);
    }
  }

  private static ProcessIdentity start(Path root, Path evidence, Path profile, String token, String id,
      HttpClient http, List<Process> workers) throws Exception {
    var work = Files.createDirectory(root.resolve(id));
    var output = Files.createDirectory(evidence.resolve(id));
    var port = port();
    var runtime = properties("worker.id", id, "control.token", token, "packages.origin", "http://127.0.0.1:1",
        "packages.token", UUID.randomUUID().toString(), "workspace.directory", work.toString(),
        "sample.profile-file", profile.toString());
    var settings = base(port);
    settings.putAll(properties("gewu.worker-preparation.enabled", "true", "gewu.time-execution.enabled", "true",
        "gewu.worker-preparation.runtime-file", save(work.resolve("runtime.properties"), runtime).toString()));
    var process = PreviewApplicationsIT.start("worker-service", work, output, settings);
    workers.add(process);
    var origin = "http://127.0.0.1:" + port;
    PreviewApplicationsIT.awaitHttp(http, origin, process);
    var response = get(http, origin + "/internal/worker/identity", token);
    assertEquals(200, response.statusCode());
    var proof = WorkerPreparationCodec.read(response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8),
        IdentityProof.class);
    assertEquals(id, proof.workerId());
    return new ProcessIdentity(process, origin, proof);
  }

  private static HttpResponse<String> get(HttpClient http, String uri, String token) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(5))
        .header("X-Gewu-Worker-Control-Authorization", "Bearer " + token).GET().build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
