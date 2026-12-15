package io.gewu.platform.servicehttp;

import feign.Feign;
import feign.HeaderMap;
import feign.Request;
import feign.RequestLine;
import feign.Response;
import feign.Retryer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 服务内部有限 JSON 请求。响应须完整到达后才交给业务适配器，原响应状态和头保持可核验。 */
public final class FeignJsonTransport {
  public record Reply(int statusCode, HttpHeaders headers, byte[] body) {}

  public interface JsonApi {
    @RequestLine("GET")
    Response get(URI uri, @HeaderMap Map<String, String> headers, Request.Options options);

    @RequestLine("POST")
    Response post(URI uri, @HeaderMap Map<String, String> headers, Request.Options options, byte[] body);
  }

  private static final class BoundedOptions extends Request.Options {
    private final Duration deadline;
    private final int limit;

    private BoundedOptions(Duration deadline, int limit) {
      super(deadline.toMillis(), TimeUnit.MILLISECONDS, deadline.toMillis(), TimeUnit.MILLISECONDS, false);
      this.deadline = deadline;
      this.limit = limit;
    }
  }

  private final JsonApi api;

  public FeignJsonTransport(Duration timeout) {
    var http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    api = Feign.builder()
        // 结果未知由应用层查询原请求。传输层不重新提交写请求，也不切换另一个实例重试。
        .retryer(Retryer.NEVER_RETRY)
        .client((request, options) -> exchange(http, request, (BoundedOptions) options))
        .target(JsonApi.class, "http://service-endpoint.invalid");
  }

  public Reply send(String method, URI uri, Map<String, String> headers, String body, Duration deadline, int limit)
      throws IOException, InterruptedException {
    var options = new BoundedOptions(deadline, limit);
    try (var response = switch (method) {
      case "GET" -> api.get(uri, headers, options);
      case "POST" -> api.post(uri, headers, options, body.getBytes(StandardCharsets.UTF_8));
      default -> throw new IllegalArgumentException("UNSUPPORTED_JSON_RPC_METHOD");
    }) {
      var values = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
      response.headers().forEach((name, entries) -> values.put(name, List.copyOf(entries)));
      // 底层已按 limit 收齐有限响应，可直接从内存中的 Feign Response 解码。
      byte[] bytes = response.body() == null ? new byte[0] : response.body().asInputStream().readAllBytes();
      return new Reply(response.status(), HttpHeaders.of(values, (name, value) -> true), bytes);
    } catch (feign.FeignException transport) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("SERVICE_CALL_INTERRUPTED");
      throw new IOException("SERVICE_CALL_OUTCOME_UNKNOWN");
    }
  }

  private static Response exchange(HttpClient http, Request request, BoundedOptions options) throws IOException {
    var builder = HttpRequest.newBuilder(URI.create(request.url())).timeout(options.deadline);
    request.headers().forEach((name, entries) -> {
      // JDK 客户端根据实际响应/请求流自行管理 Content-Length。
      if (!name.equalsIgnoreCase("Content-Length")) entries.forEach(value -> builder.header(name, value));
    });
    byte[] body = request.body();
    var call = builder.method(request.httpMethod().name(), body == null || body.length == 0
        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)).build();

    var pending = http.sendAsync(call, ignored -> new LimitedBody(options.limit));
    try {
      var result = pending.get(options.deadline.toNanos(), TimeUnit.NANOSECONDS);
      var headers = new TreeMap<String, java.util.Collection<String>>(String.CASE_INSENSITIVE_ORDER);
      result.headers().map().forEach(headers::put);
      return Response.builder().request(request).status(result.statusCode()).headers(headers).body(result.body()).build();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException("SERVICE_CALL_INTERRUPTED", interrupted);
    } catch (ExecutionException | TimeoutException unavailable) {
      throw new IOException("SERVICE_CALL_OUTCOME_UNKNOWN", unavailable);
    } finally {
      if (!pending.isDone()) pending.cancel(true);
    }
  }

  private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final int limit;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private Subscription subscription;

    private LimitedBody(int limit) {
      this.limit = limit;
    }

    @Override public CompletionStage<byte[]> getBody() {
      return result;
    }

    @Override public void onSubscribe(Subscription subscription) {
      this.subscription = subscription;
      subscription.request(1);
    }

    @Override public void onNext(List<ByteBuffer> items) {
      for (ByteBuffer item : items) {
        if (item.remaining() > limit - output.size()) {
          subscription.cancel();
          result.completeExceptionally(new IOException("SERVICE_RESPONSE_LIMIT"));
          return;
        }
        byte[] bytes = new byte[item.remaining()];
        item.get(bytes);
        output.writeBytes(bytes);
      }
      subscription.request(1);
    }

    @Override public void onComplete() {
      result.complete(output.toByteArray());
    }

    @Override public void onError(Throwable failure) {
      result.completeExceptionally(failure);
    }
  }
}
