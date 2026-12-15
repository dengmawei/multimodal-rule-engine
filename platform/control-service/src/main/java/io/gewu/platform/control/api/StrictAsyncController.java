package io.gewu.platform.control.api;

import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.domain.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 每个入口都沿原请求和租户授权查操作。GET 只返回可安全观察的进度或授权字段。 */
@RestController
@RequestMapping(path="/api/control/spaces/{space}/sample-starts/{requestId}/strict-async", produces="application/json")
@ConditionalOnProperty(name={"gewu.run-start.enabled","gewu.strict-async.enabled"},havingValue="true")
public final class StrictAsyncController {
  private final RunStartCoordinator coordinator;
  public StrictAsyncController(RunStartCoordinator coordinator) { this.coordinator=coordinator; }

  @PostMapping("/activate")
  public ResponseEntity<?> activate(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    return reply(coordinator.activateStrict(emptyCaller(space,req),space,id(requestId)));
  }
  @PostMapping(path="/records",consumes="application/json")
  public ResponseEntity<?> admit(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    var bearer=RunStartController.caller(space,req);
    return reply(coordinator.admitStrict(bearer,space,id(requestId),TimeInputController.body(req,StrictAsync.Input.class,210_000)));
  }
  @GetMapping("/records/{delivery}")
  public ResponseEntity<?> read(@PathVariable String space,@PathVariable String requestId,@PathVariable String delivery,
      HttpServletRequest req) throws IOException {
    return reply(coordinator.readStrict(emptyCaller(space,req),space,id(requestId),id(delivery)));
  }
  @GetMapping("/records")
  public ResponseEntity<?> pending(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    return reply(coordinator.pendingStrict(emptyCaller(space,req),space,id(requestId)));
  }
  @PostMapping(path="/markers",consumes="application/json")
  public ResponseEntity<?> marker(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    var bearer=RunStartController.caller(space,req);
    return reply(coordinator.markStrict(bearer,space,id(requestId),TimeInputController.body(req,StrictAsync.Marker.class,4096)));
  }
  @PostMapping("/records/{delivery}/next")
  public ResponseEntity<?> advance(@PathVariable String space,@PathVariable String requestId,@PathVariable String delivery,
      HttpServletRequest req) throws IOException {
    return reply(coordinator.advanceStrict(emptyCaller(space,req),space,id(requestId),id(delivery)));
  }
  @GetMapping("/records/{delivery}/results")
  public ResponseEntity<?> results(@PathVariable String space,@PathVariable String requestId,@PathVariable String delivery,
      HttpServletRequest req) throws IOException {
    return reply(coordinator.strictResults(emptyCaller(space,req),space,id(requestId),id(delivery)));
  }
  @PostMapping(path="/stop",consumes="application/json")
  public ResponseEntity<?> stop(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    var bearer=RunStartController.caller(space,req);
    var command=TimeInputController.body(req,TimeInputController.PauseRequest.class,4096);
    return reply(TimeInputController.exitStatus(coordinator.stopTime(bearer,space,id(requestId),
        command.expectedGateRevision(),command.runSpecFingerprint())));
  }
  @PostMapping("/finish")
  public ResponseEntity<?> finish(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    return reply(TimeInputController.exitStatus(coordinator.finishTime(emptyCaller(space,req),space,id(requestId))));
  }
  @PostMapping(path="/recoveries",consumes="application/json")
  public ResponseEntity<?> recover(@PathVariable String space,@PathVariable String requestId,HttpServletRequest req)
      throws IOException {
    var bearer=RunStartController.caller(space,req);
    return reply(coordinator.beginTimeRecovery(bearer,space,id(requestId),TimeInputController.body(req,TimeRecovery.Request.class,4096)));
  }
  @PostMapping("/recoveries/{recovery}/advance")
  public ResponseEntity<?> recoverNext(@PathVariable String space,@PathVariable String requestId,@PathVariable String recovery,
      HttpServletRequest req) throws IOException {
    return reply(coordinator.advanceTimeRecovery(emptyCaller(space,req),space,id(requestId),id(recovery)));
  }
  @GetMapping("/recoveries/{recovery}")
  public ResponseEntity<?> recovery(@PathVariable String space,@PathVariable String requestId,@PathVariable String recovery,
      HttpServletRequest req) throws IOException {
    return reply(coordinator.readTimeRecovery(emptyCaller(space,req),space,id(requestId),id(recovery)));
  }
  private static String id(String value) { return RunStartController.identity(value); }
  private static String emptyCaller(String space,HttpServletRequest req) throws IOException {
    var bearer=RunStartController.caller(space,req);
    RunStartController.empty(req);
    return bearer;
  }
  private static ResponseEntity<?> reply(Object value) { return TimeInputController.reply(200,value); }
  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception failure) {
    if (failure instanceof RunStartException known) return TimeInputController.reply(known.status(),Map.of("code",known.code()));
    if (failure instanceof IllegalArgumentException) return TimeInputController.reply(400,Map.of("code","STRICT_ASYNC_REQUEST_INVALID"));
    UnknownControlResult.log("STRICT_ASYNC_RESULT_UNKNOWN",failure);
    return TimeInputController.reply(503,Map.of("code","STRICT_ASYNC_RESULT_UNKNOWN"));
  }
}
