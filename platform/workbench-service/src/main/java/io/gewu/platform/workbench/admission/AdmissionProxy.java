package io.gewu.platform.workbench.admission;

import jakarta.servlet.http.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;

/** Package-service transport adapter. The upstream verifies both subjects and owns writes. */
@RestController
@ConditionalOnProperty(name = "gewu.t02.proxy-enabled", havingValue = "true")
public final class AdmissionProxy {
  private final PackageServiceLocator locator;
  private final String serviceBearer;
  private final HttpClient client;
  private final boolean installationsEnabled;
  private final boolean lifecycleEnabled;

  public AdmissionProxy(Environment env) throws IOException {
    this(env, null);
  }

  public AdmissionProxy(Environment env, ObjectProvider<DiscoveryClient> clients) throws IOException {
    this(env, clients, null);
  }

  @Autowired
  public AdmissionProxy(Environment env, ObjectProvider<DiscoveryClient> clients, ObjectProvider<LoadBalancerClient> loadBalancer)
      throws IOException {
    installationsEnabled = env.getProperty("gewu.t05.proxy-enabled", Boolean.class, false);
    lifecycleEnabled = env.getProperty("gewu.t08.proxy-enabled", Boolean.class, false);
    if(lifecycleEnabled&&!installationsEnabled)throw new IllegalStateException("T08_REQUIRES_INSTALLATION_PROXY");
    if (!Arrays.asList(env.getActiveProfiles()).contains("t02-isolated-test"))
      throw new IllegalStateException("T02_REQUIRES_ISOLATED_TEST_PROFILE");
    Path file = Path.of(env.getRequiredProperty("gewu.t02.proxy-file"));
    if (Files.size(file) > 16384) throw new IOException("INVALID_PROXY_CONFIGURATION");
    var p = new Properties();
    try (var r = Files.newBufferedReader(file)) {
      p.load(r);
    }
    PackageServiceLocator.applyOverrides(p, env);
    // 该代理保留上传、下载的流式传输；实例选择与 JSON Feign 调用共用同一寻址规则。
    locator = new PackageServiceLocator(p, clients == null ? null : clients.getIfAvailable(),
        loadBalancer == null ? null : loadBalancer.getIfAvailable());
    serviceBearer = p.getProperty("service-bearer", "");
    if (!serviceBearer.matches("[A-Za-z0-9_-]{32,256}"))
      throw new IllegalArgumentException("explicit service credential required");
    client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
  }

  @RequestMapping(
      value = {
        "/api/t02/uploads",
        "/api/t02/spaces/{space}/operations/{operation}",
        "/api/t02/spaces/{space}/operations/{operation}/{action}",
        "/api/t05/spaces/{space}/installations",
        "/api/t05/spaces/{space}/installations/{operation}",
        "/api/t05/spaces/{space}/installations/{operation}/{action}",
        "/api/t05/spaces/{space}/installations/{operation}/attempts/{attempt}/report",
        "/api/t05/spaces/{space}/requests/{request}",
        "/api/t05/spaces/{space}/cancel-requests/{request}",
        "/api/t05/spaces/{space}/revalidation-requests/{request}",
        "/api/t05/spaces/{space}/operator-access",
        "/api/t05/spaces/{space}/catalog",
        "/api/t05/spaces/{space}/catalog/{digest}",
        "/api/t05/spaces/{space}/catalog/{digest}/descriptor",
        "/api/t08/spaces/{space}/catalog/{digest}/disable",
        "/api/t08/spaces/{space}/catalog/{digest}/versions/{action}",
        "/api/t08/spaces/{space}/catalog/{digest}/remove",
        "/api/t08/spaces/{space}/removal-requests/{request}",
        "/api/t08/spaces/{space}/removals/{operation}",
        "/api/t08/spaces/{space}/action-requests/{request}"
      })
  public void forward(HttpServletRequest request, HttpServletResponse response) throws IOException {
    String path = request.getRequestURI(), method = request.getMethod();
    boolean allowed =
        (method.equals("POST") && path.equals("/api/t02/uploads"))
            || (method.equals("GET")
                && path.matches(
                    "/api/t02/spaces/[A-Za-z0-9._:-]{1,128}/operations/[A-Za-z0-9._:-]{1,128}(/(material|uses))?"))
            || (method.equals("PUT")
                && path.matches(
                    "/api/t02/spaces/[A-Za-z0-9._:-]{1,128}/operations/[A-Za-z0-9._:-]{1,128}/content"))
            || (method.equals("POST")
                && path.matches(
                    "/api/t02/spaces/[A-Za-z0-9._:-]{1,128}/operations/[A-Za-z0-9._:-]{1,128}/(reconcile|cancel|cleanup)"));
    response.setHeader("Cache-Control", "no-store");
    if (installationsEnabled) {
      String scoped = "/api/t05/spaces/[A-Za-z0-9._:-]{1,128}/";
      String id = "[A-Za-z0-9._:-]{1,128}";
      allowed =
          allowed
              || (method.equals("POST")
                  && path.matches(scoped + "installations(/" + id + "/(cancel|revalidate))?"))
              || (method.equals("GET")
                  && path.matches(
                      scoped + "installations/" + id + "(/(report|resources|attempts))?"))
              || (method.equals("GET")
                  && path.matches(scoped + "installations/" + id + "/attempts/" + id + "/report"))
              || (method.equals("GET")
                  && path.matches(
                      scoped + "(requests|cancel-requests|revalidation-requests)/" + id))
              || (method.equals("GET")
                  && path.matches(scoped + "(operator-access|catalog(/sha256:[0-9a-f]{64}(/descriptor)?)?)"));
    }
    response.setHeader("X-Content-Type-Options", "nosniff");
    if(lifecycleEnabled){
      String scoped="/api/t08/spaces/[A-Za-z0-9._:-]{1,128}/";
      allowed=allowed||(method.equals("POST")&&path.matches(scoped+"catalog/sha256:[0-9a-f]{64}/(disable|remove|versions/(LIST|RECOMMEND|RESTRICT))"))
          ||(method.equals("GET")&&path.matches(scoped+"(action-requests|removal-requests|removals)/[A-Za-z0-9._:-]{1,128}"));
    }
    String querySuffix = "";
    try {
      if (request.getQueryString() != null) {
        if (!installationsEnabled
            || !method.equals("GET")
            || !path.matches(
                "/api/t05/spaces/[A-Za-z0-9._:-]{1,128}/(catalog|installations/[A-Za-z0-9._:-]{1,128}/attempts)"))
          throw new IllegalArgumentException();
        querySuffix = pageQuery(request);
      }
    } catch (IllegalArgumentException badQuery) {
      response.sendError(400);
      return;
    }
    if (!allowed) {
      response.sendError(400);
      return;
    }
    String bearer = request.getHeader("Authorization");
    if (bearer == null || !bearer.startsWith("Bearer ") || bearer.length() > 512) {
      response.sendError(401);
      return;
    }
    long limit = path.endsWith("/content") ? 64L << 20 : 65536;
    if (request.getContentLengthLong() > limit) {
      response.sendError(413);
      return;
    }
    var body =
        method.equals("GET")
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofInputStream(
                () -> {
                  try {
                    return new FilterInputStream(request.getInputStream()) {
                      long count;

                      public int read() throws IOException {
                        int r = in.read();
                        if (r >= 0 && ++count > limit) throw new IOException("REQUEST_LIMIT");
                        return r;
                      }

                      public int read(byte[] b, int off, int len) throws IOException {
                        int n = in.read(b, off, (int) Math.min(len, limit - count + 1));
                        if (n > 0 && (count += n) > limit) throw new IOException("REQUEST_LIMIT");
                        return n;
                      }
                    };
                  } catch (IOException e) {
                    throw new UncheckedIOException("REQUEST_STREAM_FAILED", e);
                  }
                });
    URI origin;
    try {
      origin = locator.origin();
    } catch (IllegalStateException unavailable) {
      response.sendError(503, "PACKAGE_SERVICE_UNAVAILABLE");
      return;
    }
    var call =
        HttpRequest.newBuilder(origin.resolve(path + querySuffix))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", bearer)
            .header("X-Gewu-Service-Authorization", "Bearer " + serviceBearer)
            .header(
                "Content-Type",
                path.endsWith("/content") ? "application/octet-stream" : "application/json")
            .method(method, body)
            .build();
    try {
      var result = client.send(call, HttpResponse.BodyHandlers.ofInputStream());
      try (var in = result.body()) {
        // Redirects never receive credentials. Unknown result is queried with original identity.
        if (result.statusCode() >= 300 && result.statusCode() < 400) {
          response.sendError(502);
          return;
        }
        response.setStatus(result.statusCode());
        response.setContentType(
            path.endsWith("/material") && result.statusCode() == 200
                ? "application/octet-stream"
                : "application/json");
        long remaining = path.endsWith("/material") ? 64L << 20 : 1L << 20;
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) >= 0) {
          if (n > remaining) throw new IOException("UPSTREAM_RESPONSE_LIMIT");
          remaining -= n;
          response.getOutputStream().write(buffer, 0, n);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      if (!response.isCommitted()) response.sendError(503, "OPERATION_RESULT_UNKNOWN");
    } catch (IOException e) {
      if (!response.isCommitted()) response.sendError(503, "OPERATION_RESULT_UNKNOWN");
      else throw new IOException("RESPONSE_INTERRUPTED");
    }
  }

  private static String pageQuery(HttpServletRequest request) {
    if (request.getQueryString().length() > 512) throw new IllegalArgumentException();
    for (var entry : request.getParameterMap().entrySet())
      if (!Set.of("after", "limit").contains(entry.getKey()) || entry.getValue().length != 1)
        throw new IllegalArgumentException();
    String limit = request.getParameter("limit"), after = request.getParameter("after");
    var query = new ArrayList<String>();
    if (limit != null) {
      if (!limit.matches("[1-9][0-9]?") || Integer.parseInt(limit) > 50)
        throw new IllegalArgumentException();
      query.add("limit=" + limit);
    }
    if (after != null) {
      new io.gewu.platform.contracts.Identity(after);
      query.add("after=" + after);
    }
    return query.isEmpty() ? "" : "?" + String.join("&", query);
  }
}
