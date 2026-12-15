package io.gewu.platform.packages.references.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.references.application.RunMaterialReader;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Clock;
import java.util.Collections;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/package-runs/spaces/{space}/references/{referenceId}/material")
@ConditionalOnProperty(name="gewu.run-materials.enabled",havingValue="true")
public final class RunMaterialController {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RunMaterialController.class);
  private final RunMaterialReader reader;
  private final TestIdentityRealm identities;
  private final Clock clock;

  public RunMaterialController(RunMaterialReader reader, TestIdentityRealm identities, Clock clock) {
    this.reader = reader;
    this.identities = identities;
    this.clock = clock;
  }

  @GetMapping
  public void material(@PathVariable String space, @PathVariable String referenceId, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    new Identity(space);
    new Identity(referenceId);
    response.setHeader("Cache-Control","no-store");
    response.setHeader("X-Content-Type-Options","nosniff");
    if (request.getQueryString()!=null || request.getHeader("Authorization")!=null || request.getInputStream().read()!=-1)
      throw new AdmissionException("INVALID_REQUEST",400);
    var credentials = Collections.list(request.getHeaders("X-Gewu-Service-Authorization"));
    if (credentials.size()!=1) throw new AdmissionException("UNAUTHENTICATED",401);
    var worker = identities.authenticateService(credentials.get(0),clock.instant());
    var scope = worker.grants().entrySet().stream()
        .filter(entry -> entry.getKey().spaceId().equals(space) && entry.getValue().contains(Permission.RUN_MATERIAL_READ))
        .map(java.util.Map.Entry::getKey).findFirst().orElseThrow(AdmissionException::forbidden);
    reader.send(scope,worker.actorId(),referenceId,worker.expiresAt().toEpochMilli(),(reference,sdk,length,bytes) -> {
      response.setContentType("application/octet-stream");
      response.setContentLengthLong(length);
      response.setHeader("X-Gewu-Run-Id",reference.runId());
      response.setHeader("X-Gewu-RunSpec-Fingerprint",reference.runSpecFingerprint());
      response.setHeader("X-Gewu-Package-Digest",reference.digest());
      response.setHeader("X-Gewu-Catalog-Generation",Long.toString(reference.catalogGeneration()));
      response.setHeader("X-Gewu-Validation-Attempt",reference.validationAttemptId());
      response.setHeader("X-Gewu-Validated-Sdk",sdk.value());
      bytes.transferTo(response.getOutputStream());
    });
  }

  @ExceptionHandler(Exception.class)
  public void failure(Exception error,HttpServletResponse response) throws IOException {
    if (response.isCommitted()) throw new IOException("RUN_MATERIAL_STREAM_INTERRUPTED");
    int status = error instanceof AdmissionException known ? known.status() : error instanceof IllegalArgumentException ? 400 : 503;
    String code = error instanceof AdmissionException known ? known.code() : status==400 ? "INVALID_REQUEST" : "RUN_MATERIAL_UNAVAILABLE";
    if (status==503) {
      var cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(error);
      String detail = cause.getMessage();
      String reason = detail!=null && (detail.matches("RUN_MATERIAL_[A-Z0-9_]{1,48}") || detail.equals("OBJECT_ACCESS_FAILED"))
          ? detail : cause.getClass().getSimpleName();
      // 请求结果未知时记录稳定诊断。屏蔽对象路径、连接参数及外部错误原文。
      LOG.warn("RUN_MATERIAL_UNAVAILABLE failure={} reason={}",error.getClass().getSimpleName(),reason);
    }
    response.setStatus(status);
    response.setContentType("application/json");
    response.setCharacterEncoding("UTF-8");
    // Worker 流式取包时丢弃错误正文，仅通过固定响应头识别已确认的 SDK 不兼容。
    if (status == 409 && "RUN_PACKAGE_SDK_MISMATCH".equals(code)) {
      response.setHeader("X-Gewu-Run-Material-Error", code);
    }
    response.getWriter().write(new TransportJsonCodec().write(new Diagnostic(code,Diagnostic.Severity.ERROR,
        Diagnostic.Phase.CONTRACT,new Diagnostic.Location(null,null,null),"Run package material was not supplied",
        null,status==503,null)));
  }
}
