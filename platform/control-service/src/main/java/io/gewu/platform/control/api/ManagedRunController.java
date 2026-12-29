package io.gewu.platform.control.api;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.ManagedRunCommands;
import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunTransfer.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static io.gewu.platform.control.api.RunStartController.*;

/** 客户端只能确认已准备命令、查原决定或撤权，不能提交许可、恢复材料或目标会话。 */
@RestController
@RequestMapping(path="/api/control/spaces/{space}/rules/{rule}/managed-runs/{run}", produces="application/json")
@ConditionalOnProperty(name="gewu.managed-runs.enabled", havingValue="true")
public final class ManagedRunController {
  private final ManagedRunCommands commands;

  public ManagedRunController(ManagedRunCommands commands) { this.commands = commands; }

  private static Scope scope(String space, String rule, String run) {
    return new Scope(new Identity(space), new Identity(identity(rule)), new Identity(publicRunId(identity(run))));
  }

  @GetMapping
  public ResponseEntity<?> status(@PathVariable String space, @PathVariable String rule,
                                  @PathVariable String run, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.current(bearer, scope(space, rule, run)));
  }

  /** 只读原 START 关联的通道类型。是否允许推进仍由实际命令重新核定。 */
  @GetMapping("/channel/approval")
  public ResponseEntity<?> channelApproval(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.channelApproval(bearer, scope(space, rule, run)));
  }

  @PostMapping("/channel")
  public ResponseEntity<?> activateChannel(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.channel(bearer, scope(space, rule, run), true));
  }

  @GetMapping("/channel")
  public ResponseEntity<?> readChannel(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.channel(bearer, scope(space, rule, run), false));
  }

  /** 段号仅选择原运行的下一次有界接管，客户端不能指定来源、游标、额度或写者。 */
  @RequestMapping(path="/channel/segments/{number:[1-9][0-9]*}", method={RequestMethod.POST, RequestMethod.GET})
  public ResponseEntity<?> segment(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, @PathVariable long number, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.channel(bearer, scope(space, rule, run), "POST".equals(request.getMethod()), number));
  }

  /** 启动与就绪分开，查询不触发启动、续领或外发。 */
  @RequestMapping(path="/channel/resident", method={RequestMethod.POST, RequestMethod.GET})
  public ResponseEntity<?> resident(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    var action = "POST".equals(request.getMethod()) ? SamplingChannel.Action.START : SamplingChannel.Action.READ;
    return reply(200, commands.resident(bearer, scope(space, rule, run), action, 1L));
  }

  /** 与常驻读回共用原主体、样本和原修订授权。客户端不得提交时间、来源或位点。 */
  @GetMapping("/channel/resident/validity")
  public ResponseEntity<?> validity(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.resident(bearer, scope(space, rule, run), SamplingChannel.Action.VALIDITY, 1L));
  }

  @PostMapping("/channel/resident/{action:quiesce|reopen}/{generation:[1-9][0-9]*}")
  public ResponseEntity<?> rotate(@PathVariable String space, @PathVariable String rule,
      @PathVariable String run, @PathVariable String action, @PathVariable long generation,
      HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.resident(bearer, scope(space, rule, run),
        "quiesce".equals(action) ? SamplingChannel.Action.QUIESCE : SamplingChannel.Action.REOPEN, generation));
  }

  @GetMapping("/commands/{requestId}")
  public ResponseEntity<?> lookup(@PathVariable String space, @PathVariable String rule, @PathVariable String run,
                                  @PathVariable String requestId, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.lookup(bearer, scope(space, rule, run), new Identity(identity(requestId))));
  }

  @GetMapping("/commands/{requestId}/power")
  public ResponseEntity<?> originalPower(@PathVariable String space, @PathVariable String rule, @PathVariable String run,
                                         @PathVariable String requestId, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    empty(request);
    return reply(200, commands.originalPower(bearer, scope(space, rule, run), new Identity(identity(requestId))));
  }

  @PostMapping(path="/commands/{requestId}", consumes="application/json")
  public ResponseEntity<?> confirm(@PathVariable String space, @PathVariable String rule, @PathVariable String run,
                                   @PathVariable String requestId, HttpServletRequest request) throws IOException {
    var bearer = caller(space, request);
    var bytes = request.getInputStream().readNBytes(4097);
    if (bytes.length > 4096) return reply(413, Map.of("code", "COMMAND_LIMIT"));
    ManagedRunCommands.Confirmation input;
    try {
      var tree = ControlJson.read(bytes, tools.jackson.databind.JsonNode.class);
      if (!tree.isObject() || !new java.util.HashSet<>(tree.propertyNames()).equals(
              java.util.Set.of("revision", "operation", "version", "fingerprint", "confirmed"))
          || !(tree.path("version").isString() || tree.path("version").isNull())
          || !(tree.path("fingerprint").isString() || tree.path("fingerprint").isNull())
          || !tree.path("revision").isString() || !tree.path("operation").isString()
          || !tree.path("confirmed").isBoolean() || !tree.path("revision").asString().matches("0|[1-9][0-9]{0,18}"))
        throw new IllegalArgumentException();
      Long.parseLong(tree.path("revision").asString());
      input = ControlJson.read(bytes, ManagedRunCommands.Confirmation.class);
    } catch (RuntimeException invalid) {
      return reply(400, Map.of("code", "INVALID_MANAGED_COMMAND"));
    }

    return reply(200, commands.execute(bearer, scope(space, rule, run), new Identity(identity(requestId)), input));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception error) {
    if (error instanceof SecurityException) return reply(403, Map.of("code", "ACCESS_DENIED"));
    if (error instanceof RunStartException known) return reply(known.status(), Map.of("code", known.code()));
    if (error instanceof Refused refused) return reply(409, Map.of("code", refused.getMessage()));
    return reply(503, Map.of("code", "MANAGED_RESULT_UNKNOWN"));
  }

  private static ResponseEntity<?> reply(int status, Object body) {
    return ResponseEntity.status(status).header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff").header("Content-Type", "application/json").body(body);
  }
}
