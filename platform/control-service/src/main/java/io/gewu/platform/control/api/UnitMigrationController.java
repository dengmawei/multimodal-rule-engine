package io.gewu.platform.control.api;

import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.StageReplicaDriver;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.UnitMigration;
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
import tools.jackson.databind.JsonNode;

import static io.gewu.platform.control.api.RunStartController.caller;
import static io.gewu.platform.control.api.RunStartController.empty;
import static io.gewu.platform.control.api.RunStartController.identity;
import static io.gewu.platform.control.api.RunStartController.publicRunId;

/** 从原迁移身份逐步推进。网络超时后可先读取状态，再重试原动作。 */
@RestController
@ConditionalOnProperty(name={"gewu.run-start.enabled", "gewu.stage-placement.enabled"}, havingValue="true")
@RequestMapping(path="/api/control/spaces/{space}/sample-starts/{runRequest}/unit-migrations/{migration}",
    produces="application/json")
public final class UnitMigrationController {
  private final RunPreparationAuthority authority;
  private final RunStartStore store;
  private final StageReplicaDriver driver;

  public UnitMigrationController(RunPreparationAuthority authority, RunStartStore store, StageReplicaDriver driver) {
    this.authority = authority;
    this.store = store;
    this.driver = driver;
  }

  @PostMapping(consumes="application/json")
  ResponseEntity<UnitMigration> begin(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String migration, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    return reply(200, store.beginUnitMigration(actor, run, identity(migration), parse(request)));
  }

  @GetMapping
  ResponseEntity<UnitMigration> read(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String migration, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    empty(request);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    return reply(200, store.readUnitMigration(actor, run, identity(migration)));
  }

  @PostMapping("/{action:copy|freeze|switch|cutover|cancel}")
  ResponseEntity<UnitMigration> advance(@PathVariable String space, @PathVariable String runRequest,
      @PathVariable String migration, @PathVariable String action, HttpServletRequest request) throws IOException {
    var actor = authority.authorize(caller(space, request), space);
    empty(request);
    var run = store.find(actor, publicRunId(identity(runRequest)));
    var operation = identity(migration);

    var result = switch (action) {
      case "copy" -> driver.copyUnit(actor, run, operation);
      case "freeze" -> store.freezeUnitMigration(actor, run, operation);
      case "switch" -> driver.switchUnit(actor, run, operation);
      case "cutover" -> driver.cutoverUnit(actor, run, operation);
      case "cancel" -> store.cancelUnitMigration(actor, run, operation);
      default -> throw new RunStartException("UNIT_MIGRATION_ACTION_UNKNOWN", 404);
    };
    return reply(200, result);
  }

  private static UnitMigration.Request parse(HttpServletRequest request) throws IOException {
    var bytes = request.getInputStream().readNBytes(4097);
    if (bytes.length > 4096) throw new RunStartException("UNIT_MIGRATION_REQUEST_LIMIT", 413);
    try {
      var fields = ControlJson.read(bytes, JsonNode.class);
      if (!fields.isObject() || fields.size() != 4) throw new IllegalArgumentException();
      var epoch = fields.get("expectedOwnerEpoch");
      if (epoch == null || !epoch.isIntegralNumber() || !epoch.canConvertToLong()) throw new IllegalArgumentException();
      return new UnitMigration.Request(ControlJson.text(fields, "stageId"), ControlJson.text(fields, "unitId"),
          ControlJson.text(fields, "targetPlacementId"), epoch.longValue());
    } catch (IllegalArgumentException | JacksonException malformed) {
      throw new RunStartException("UNIT_MIGRATION_REQUEST_INVALID", 400);
    }
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Map<String, String>> failure(Exception failure) {
    if (failure instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    UnknownControlResult.log("UNIT_MIGRATION_RESULT_UNKNOWN", failure);
    return reply(503, Map.of("code", "UNIT_MIGRATION_RESULT_UNKNOWN"));
  }

  private static <T> ResponseEntity<T> reply(int status, T body) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").body(body);
  }
}
