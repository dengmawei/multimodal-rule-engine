package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.servicehttp.ServiceEndpoint;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow.Subscription;
import java.util.function.Supplier;

/** 取材只能连接配置的包服务。文件由工作节点创建，摘要及所有回执身份复核后才交给加载器。 */
public final class PackageMaterialClient {
  /** 包服务给出明确的非成功状态，当前命令没有取到原包。 */
  public static final class Unavailable extends IOException {
    Unavailable() { super("WORKER_PACKAGE_NOT_AVAILABLE"); }
  }

  public static final class SdkMismatch extends IOException {
    private static final String CODE = "RUN_PACKAGE_SDK_MISMATCH";

    SdkMismatch() { super(CODE); }
  }

  private static final long LIMIT = 64L << 20;
  private final HttpClient client;
  private final Supplier<URI> endpoint;
  private final String token;
  private final Duration timeout;

  public PackageMaterialClient(String origin, String token, Duration timeout) {
    this(ServiceEndpoint.configured(origin, null, null), token, timeout);
  }

  public PackageMaterialClient(Supplier<URI> endpoint, String token, Duration timeout) {
    this.endpoint = Objects.requireNonNull(endpoint);
    if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("WORKER_PACKAGE_TOKEN_REQUIRED");
    if (timeout.toMillis()<100 || timeout.toMillis()>60_000) throw new IllegalArgumentException("WORKER_PACKAGE_TIMEOUT_RANGE");
    this.token = token;
    this.timeout = timeout;
    client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  public void fetch(Command command, Binding binding, String localSdk, Path target) throws IOException {
    URI origin;
    try {
      origin = endpoint.get();
    } catch (RuntimeException unavailable) {
      throw new IOException("WORKER_PACKAGE_RESULT_UNKNOWN");
    }
    var uri = origin.resolve("/internal/package-runs/spaces/"+command.spaceId()+"/references/"+binding.referenceId()+"/material");
    var request = HttpRequest.newBuilder(uri).timeout(timeout).header("X-Gewu-Service-Authorization","Bearer "+token)
        .header("Accept","application/octet-stream").GET().build();
    var future = client.sendAsync(request,response -> {
      if (response.statusCode()!=200) return HttpResponse.BodySubscribers.replacing(null);
      var headers = response.headers();
      expect(headers,"Content-Type","application/octet-stream");
      expect(headers,"X-Gewu-Run-Id",command.runId());
      expect(headers,"X-Gewu-RunSpec-Fingerprint",command.runSpecFingerprint());
      expect(headers,"X-Gewu-Package-Digest",binding.packageDigest());
      expect(headers,"X-Gewu-Catalog-Generation",binding.catalogGeneration());
      expect(headers,"X-Gewu-Validation-Attempt",binding.validationAttemptId());
      expect(headers,"X-Gewu-Validated-Sdk",localSdk);
      long length = headers.firstValueAsLong("Content-Length").orElseThrow();
      if (length<1 || length>LIMIT) throw new IllegalArgumentException("WORKER_PACKAGE_LENGTH_INVALID");
      return new LimitedFile(target,length);
    });
    HttpResponse<Path> response;
    try {
      response = future.get(timeout.toMillis(),TimeUnit.MILLISECONDS);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IOException("WORKER_PACKAGE_INTERRUPTED");
    } catch (ExecutionException | TimeoutException failure) {
      if (failure.getCause() instanceof IllegalArgumentException badBinding) throw badBinding;
      throw new IOException("WORKER_PACKAGE_RESULT_UNKNOWN");
    } finally {
      if (!future.isDone()) future.cancel(true);
    }
    if (response.statusCode() != 200) {
      // 只接受包服务材料接口约定的确定性错误，其他失败维持原取材处理。
      if (response.statusCode() == 409
          && response.headers().allValues("X-Gewu-Run-Material-Error").equals(List.of(SdkMismatch.CODE))) {
        throw new SdkMismatch();
      }
      throw new Unavailable();
    }
    if (!new PackageDigest(binding.packageDigest()).equals(hash(target))) throw new IOException("WORKER_PACKAGE_DIGEST_MISMATCH");
  }

  private static void expect(HttpHeaders headers,String name,String value) {
    if (!headers.allValues(name).equals(List.of(value))) throw new IllegalArgumentException("WORKER_PACKAGE_PROOF_MISMATCH");
  }

  private static PackageDigest hash(Path file) throws IOException {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var input = new DigestInputStream(Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS),digest)) {
        input.transferTo(OutputStream.nullOutputStream());
      }
      return new PackageDigest("sha256:"+HexFormat.of().formatHex(digest.digest()));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static final class LimitedFile implements HttpResponse.BodySubscriber<Path> {
    private final HttpResponse.BodySubscriber<Path> file;
    private final long expected;
    private long written;
    private Subscription subscription;

    private LimitedFile(Path target,long expected) {
      this.expected = expected;
      file = HttpResponse.BodySubscribers.ofFile(target,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING,
          LinkOption.NOFOLLOW_LINKS);
    }

    public CompletionStage<Path> getBody() { return file.getBody(); }
    public void onSubscribe(Subscription subscription) { this.subscription=subscription; file.onSubscribe(subscription); }

    public void onNext(List<ByteBuffer> chunks) {
      for (var chunk : chunks) written+=chunk.remaining();
      if (written>expected) {
        subscription.cancel();
        file.onError(new IOException("WORKER_PACKAGE_LENGTH_INVALID"));
      } else file.onNext(chunks);
    }

    public void onError(Throwable failure) { file.onError(failure); }

    public void onComplete() {
      if (written!=expected) file.onError(new IOException("WORKER_PACKAGE_LENGTH_INVALID"));
      else file.onComplete();
    }
  }
}
