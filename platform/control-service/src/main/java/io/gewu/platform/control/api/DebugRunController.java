package io.gewu.platform.control.api;

import io.gewu.platform.control.application.DebugSessionDriver;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.DebugRun.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(path="/internal/debug/spaces/{space}/sessions/{sessionId}", produces="application/json")
@ConditionalOnProperty(name={"gewu.run-start.enabled","gewu.debug-run.enabled"}, havingValue="true")
public final class DebugRunController {
  private final DebugSessionDriver driver;
  private final byte[] credential;
  public DebugRunController(DebugSessionDriver driver, Environment env) {
    this.driver = driver;
    var token = env.getProperty("gewu.debug-run.service-token", "");
    if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalStateException("DEBUG_SERVICE_TOKEN_REQUIRED");
    credential = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
  }
  private String caller(String space, String sessionId, HttpServletRequest request) {
    service(request);
    RunStartController.identity(sessionId);
    return RunStartController.caller(space,request);
  }
  private void service(HttpServletRequest request) {
    var tokens = Collections.list(request.getHeaders("X-Gewu-Service-Authorization"));
    if (tokens.size() != 1 || !MessageDigest.isEqual(credential, tokens.get(0).getBytes(StandardCharsets.UTF_8))) {
      throw new RunStartException("DEBUG_SERVICE_AUTHORIZATION_REQUIRED",403);
    }
  }
  @PostMapping(path="/reconcile-status", consumes="application/json")
  public ResponseEntity<Status> reconcile(@PathVariable String space, @PathVariable String sessionId, HttpServletRequest req)
      throws IOException {
    service(req);
    if (req.getQueryString()!=null) throw new RunStartException("DEBUG_COMMAND_INVALID",400);
    var binding = TimeInputController.body(req, Binding.class, 8192);
    return TimeInputController.reply(200,driver.reconcile(space,sessionId,binding));
  }
  @PostMapping(path="/advance",consumes="application/json")
  public ResponseEntity<Status> advance(@PathVariable String space,@PathVariable String sessionId,HttpServletRequest req)
      throws IOException { return mutation(space, sessionId, req, false); }
  @PostMapping(path="/cancel",consumes="application/json")
  public ResponseEntity<Status> cancel(@PathVariable String space,@PathVariable String sessionId,HttpServletRequest req)
      throws IOException { return mutation(space, sessionId, req, true); }
  private ResponseEntity<Status> mutation(String space,String id,HttpServletRequest req, boolean cancel) throws IOException {
    var user = caller(space,id,req);
    var command = TimeInputController.body(req, Command.class, 2_100_000);
    return TimeInputController.reply(200, driver.command(user,space,id,command,cancel));
  }
  @GetMapping("/status")
  public ResponseEntity<Status> status(@PathVariable String space,@PathVariable String sessionId,HttpServletRequest req)
      throws IOException {
    var user = caller(space,sessionId,req);
    RunStartController.empty(req);
    return TimeInputController.reply(200,driver.status(user,space,sessionId));
  }
  @GetMapping("/report")
  public ResponseEntity<Observation> report(@PathVariable String space,@PathVariable String sessionId,HttpServletRequest req)
      throws IOException {
    var user = caller(space,sessionId,req);
    RunStartController.empty(req);
    return TimeInputController.reply(200,driver.report(user,space,sessionId));
  }
  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> failure(Exception error) {
    if (error instanceof RunStartException known) return TimeInputController.reply(known.status(),Map.of("code",known.code()));
    if (error instanceof IllegalArgumentException) return TimeInputController.reply(400,Map.of("code","DEBUG_COMMAND_INVALID"));
    UnknownControlResult.log("DEBUG_COMMAND_RESULT_UNKNOWN",error);
    return TimeInputController.reply(503,Map.of("code","DEBUG_COMMAND_RESULT_UNKNOWN"));
  }
}
