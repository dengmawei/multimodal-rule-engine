package io.gewu.platform.packages.preview.api;

import io.gewu.platform.packages.admission.AdmissionException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Set;

/** Exact configured origins. Forwarded headers do not independently establish trusted origin. */
public record PreviewOrigins(String managementOrigin, String pluginOrigin) {
  public PreviewOrigins {
    managementOrigin = origin(managementOrigin); pluginOrigin = origin(pluginOrigin);
    if (managementOrigin.equals(pluginOrigin)) throw new IllegalArgumentException("dedicated plugin origin required");
  }
  private static String origin(String text) {
    var uri = URI.create(text);
    if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
        || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null
        || !uri.getRawPath().isEmpty() || uri.getPort() > 65535 || uri.getPort() == 0)
      throw new IllegalArgumentException("exact HTTP origin required");
    int port = uri.getPort();
    if (port == (uri.getScheme().equals("https") ? 443 : 80)) port = -1;
    String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
    return uri.getScheme() + "://" + host + (port < 0 ? "" : ":" + port);
  }
  public void requireResourceOrigin(HttpServletRequest request) {
    try {
      String host = request.getHeader("Host");
      if (host == null || !origin(request.getScheme() + "://" + host).equals(pluginOrigin))
        throw new IllegalArgumentException();
    } catch (IllegalArgumentException invalid) {
      throw new AdmissionException("RESOURCE_ORIGIN_MISMATCH", 403);
    }
  }
}
