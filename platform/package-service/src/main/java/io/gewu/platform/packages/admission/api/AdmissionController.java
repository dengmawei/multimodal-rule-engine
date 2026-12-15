package io.gewu.platform.packages.admission.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * 原包接纳接口。接纳回执记录请求责任，包目录可用性由后续安装流程单独确认。
 * 对象写入结果未知时，客户端通过原操作查询或接续。
 */
@RestController
@RequestMapping("/api/t02")
@ConditionalOnProperty(name = "gewu.t02.enabled", havingValue = "true")
public final class AdmissionController {
  private final AdmissionService service;
  private final TestIdentityRealm identities;
  private final Clock clock;
  private final TransportJsonCodec codec = new TransportJsonCodec();

  public AdmissionController(AdmissionService service, TestIdentityRealm identities, Clock clock) {
    this.service = service;
    this.identities = identities;
    this.clock = clock;
  }

  /** 用户主体与服务委托分别核验，权限范围以服务端身份上下文为准。 */
  private TestIdentityRealm.Authentication auth(HttpServletRequest r) {
    return identities.authenticate(
        r.getHeader("Authorization"), r.getHeader("X-Gewu-Service-Authorization"), clock.instant());
  }

  private String identity(String id) {
    return new Identity(id).value();
  }

  @PostMapping(value = "/uploads", produces = "application/json")
  public String begin(HttpServletRequest r, HttpServletResponse response) throws IOException {
    var a = auth(r);
    byte[] body = r.getInputStream().readNBytes(65537);
    if (body.length > 65536) {
      throw new AdmissionException("REQUEST_LIMIT", 413);
    }

    // 只有持久请求责任成功建立后才返回 202，原包内容由后续请求流式传入。
    var accepted =
        service.begin(a, codec.read(new String(body, StandardCharsets.UTF_8), UploadRequest.class));
    response.setStatus(202);
    return codec.write(accepted);
  }

  @PutMapping(
      value = "/spaces/{space}/operations/{operation}/content",
      produces = "application/json")
  public String content(
      @PathVariable String space, @PathVariable String operation, HttpServletRequest r)
      throws IOException {
    return codec.write(
        service.receive(auth(r), identity(space), identity(operation), r.getInputStream()));
  }

  @GetMapping(value = "/spaces/{space}/operations/{operation}", produces = "application/json")
  public String query(
      @PathVariable String space, @PathVariable String operation, HttpServletRequest r) {
    return codec.write(service.query(auth(r), identity(space), identity(operation)));
  }

  @PostMapping(
      value = "/spaces/{space}/operations/{operation}/reconcile",
      produces = "application/json")
  public String reconcile(
      @PathVariable String space, @PathVariable String operation, HttpServletRequest r) {
    return codec.write(service.reconcile(auth(r), identity(space), identity(operation)));
  }

  @PostMapping(
      value = "/spaces/{space}/operations/{operation}/cancel",
      produces = "application/json")
  public String cancel(
      @PathVariable String space, @PathVariable String operation, HttpServletRequest r) {
    return codec.write(service.cancel(auth(r), identity(space), identity(operation)));
  }

  @PostMapping(
      value = "/spaces/{space}/operations/{operation}/cleanup",
      produces = "application/json")
  public String cleanup(
      @PathVariable String space, @PathVariable String operation, HttpServletRequest r) {
    return codec.write(service.cleanup(auth(r), identity(space), identity(operation)));
  }

  @GetMapping("/spaces/{space}/operations/{operation}/material")
  public void material(
      @PathVariable String space,
      @PathVariable String operation,
      HttpServletRequest r,
      HttpServletResponse response)
      throws IOException {
    var material = service.material(auth(r), identity(space), identity(operation));

    // 材料访问由服务层核授权限，响应结束时关闭本次对象读取流。
    try (var in = material.source().open()) {
      response.setContentType("application/octet-stream");
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Content-Type-Options", "nosniff");
      in.transferTo(response.getOutputStream());
    }
  }

  @GetMapping("/spaces/{space}/operations/{operation}/uses")
  public AdmissionService.UsePage uses(
      @PathVariable String space, @PathVariable String operation, HttpServletRequest r) {
    return service.activeUses(auth(r), identity(space), identity(operation));
  }

  @ExceptionHandler(Exception.class)
  public void failure(Exception e, HttpServletResponse response) throws IOException {
    if (response.isCommitted()) {
      throw new IOException("RESPONSE_INTERRUPTED");
    }

    int status = 503;
    String code = "PERSISTENCE_RESULT_UNKNOWN";
    if (e instanceof AdmissionException a) {
      status = a.status();
      code = a.code();
    } else if (e instanceof IllegalArgumentException || e instanceof WireException) {
      status = 400;
      code = "INVALID_REQUEST";
    }
    response.setStatus(status);
    response.setContentType("application/json");
    response.setCharacterEncoding("UTF-8");
    response.setHeader("Cache-Control", "no-store");
    response
        .getWriter()
        .write(
            codec.write(
                new Diagnostic(
                    code,
                    Diagnostic.Severity.ERROR,
                    Diagnostic.Phase.CONTRACT,
                    new Diagnostic.Location(null, null, null),
                    "Request not completed; query the original request or operation when outcome is"
                        + " unknown",
                    null,
                    status == 503,
                    null)));
  }
}
