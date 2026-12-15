package io.gewu.platform.control.api;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.StageReplicaDriver;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.StageReplica;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;

import static io.gewu.platform.control.api.RunStartController.caller;
import static io.gewu.platform.control.api.RunStartController.empty;
import static io.gewu.platform.control.api.RunStartController.identity;
import static io.gewu.platform.control.api.RunStartController.publicRunId;

/** 阶段副本的准备和关闭入口。查询以原运行归属和放置请求为准。 */
@RestController
@ConditionalOnProperty(name={"gewu.run-start.enabled", "gewu.stage-placement.enabled"}, havingValue="true")
@RequestMapping(path="/api/control/spaces/{space}/sample-starts/{runRequest}/stages/{stage}/replicas/{placement}",
    produces="application/json")
public final class StageReplicaController {
  private final RunPreparationAuthority authority;
  private final RunStartStore store;
  private final StageReplicaDriver driver;

  public StageReplicaController(RunPreparationAuthority authority, RunStartStore store, StageReplicaDriver driver) {
    this.authority = authority;
    this.store = store;
    this.driver = driver;
  }

  @PostMapping(consumes="application/json")
  public ResponseEntity<StageReplica> prepare(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String stage, @PathVariable String placement, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    String worker = workerId(request);
    return reply(200, driver.prepare(actor, run, identity(placement), new Identity(identity(stage)), worker));
  }

  @GetMapping
  public ResponseEntity<StageReplica> read(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String stage, @PathVariable String placement, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    empty(request);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    return reply(200, forStage(stage, store.readStageReplica(actor, run, identity(placement))));
  }

  @PostMapping("/close")
  public ResponseEntity<StageReplica> close(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String stage, @PathVariable String placement, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    empty(request);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    var replica = forStage(stage, store.readStageReplica(actor, run, identity(placement)));
    return reply(200, driver.close(actor, run, replica.placementId()));
  }

  @PostMapping("/drain")
  public ResponseEntity<StageReplica> drain(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String stage, @PathVariable String placement, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    empty(request);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    var replica = forStage(stage, store.readStageReplica(actor, run, identity(placement)));
    return reply(200, store.markStageReplicaDraining(actor, run, replica.placementId()));
  }

  private static StageReplica forStage(String stage, StageReplica replica) {
    if (!identity(stage).equals(replica.stageId())) throw new RunStartException("STAGE_REPLICA_NOT_FOUND", 404);
    return replica;
  }

  private static String workerId(HttpServletRequest request) throws IOException {
    var bytes = request.getInputStream().readNBytes(4097);
    if (bytes.length > 4096) throw new RunStartException("STAGE_REPLICA_REQUEST_LIMIT", 413);
    try {
      return identity(ControlJson.text(ControlJson.fields(bytes, "workerId"), "workerId"));
    } catch (IllegalArgumentException | JacksonException malformed) {
      throw new RunStartException("STAGE_REPLICA_REQUEST_INVALID", 400);
    }
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, String>> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    UnknownControlResult.log("STAGE_REPLICA_RESULT_UNKNOWN", failure);
    return reply(503, Map.of("code", "STAGE_REPLICA_RESULT_UNKNOWN"));
  }

  private static <T> ResponseEntity<T> reply(int status, T body) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(body);
  }
}
