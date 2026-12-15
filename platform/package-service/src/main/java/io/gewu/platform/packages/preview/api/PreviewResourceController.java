package io.gewu.platform.packages.preview.api;

import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.preview.application.PreviewAccessService;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Locale;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/** Dedicated plugin-origin route only. Never redirects to the material/object store. */
@RestController
@ConditionalOnProperty(name="gewu.t06.enabled", havingValue="true")
public final class PreviewResourceController extends PreviewHttpBoundary {
  private final PreviewAccessService service;
  private final PreviewOrigins origins;
  public PreviewResourceController(PreviewAccessService service, PreviewOrigins origins) { this.service=service; this.origins=origins; }
  @GetMapping("/plugin/t06/{space}/{grant}/{credential}/{*path}")
  public void resource(@PathVariable String space, @PathVariable String grant, @PathVariable String credential,
      @PathVariable String path, HttpServletRequest request, HttpServletResponse response) throws IOException {
    headers(response); origins.requireResourceOrigin(request);
    if (request.getQueryString() != null || request.getRequestURI().contains(";"))
      throw new AdmissionException("RESOURCE_PATH_INVALID", 400);
    String relative = path.startsWith("/") ? path.substring(1) : path;
    var result = service.read(space, grant, credential, relative);
    response.setHeader("Content-Security-Policy", "default-src 'none'; script-src 'self' 'unsafe-inline'; "
        + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'none'; "
        + "worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors " + origins.managementOrigin());
    response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=(), usb=()");
    response.setContentType(contentType(relative));
    byte[] bytes = result.bytes(); response.setContentLength(bytes.length); response.getOutputStream().write(bytes);
  }
  private static String contentType(String path) {
    int dot = path.lastIndexOf('.');
    return switch (dot < 0 ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT)) {
      case "html", "htm" -> "text/html;charset=UTF-8";
      case "js", "mjs" -> "text/javascript;charset=UTF-8";
      case "css" -> "text/css;charset=UTF-8";
      case "json", "map" -> "application/json";
      case "svg" -> "image/svg+xml";
      case "png" -> "image/png";
      case "jpg", "jpeg" -> "image/jpeg";
      case "gif" -> "image/gif";
      case "webp" -> "image/webp";
      case "ico" -> "image/x-icon";
      case "woff" -> "font/woff";
      case "woff2" -> "font/woff2";
      default -> "application/octet-stream";
    };
  }
}
