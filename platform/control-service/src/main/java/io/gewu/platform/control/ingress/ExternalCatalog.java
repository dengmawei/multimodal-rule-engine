package io.gewu.platform.control.ingress;

import io.gewu.platform.asset.SourceBatch;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.SourceCatalogJsonCodec;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/** 外部目录只开放 GET。地址来自来源登记，逐页换取该实例的对端凭据，不传用户令牌，不跟随重定向。 */
public final class ExternalCatalog {
  private final URI origin;
  private final SourceCatalogJsonCodec codec = new SourceCatalogJsonCodec();

  public ExternalCatalog(URI origin) {
    if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
        || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())
        || !("https".equals(origin.getScheme())
        || "http".equals(origin.getScheme()) && "127.0.0.1".equals(origin.getHost())))
      throw new IllegalArgumentException("INVALID_CATALOG_ORIGIN");
    this.origin = origin;
  }

  public SourceBatch fetch(Source source, Supplier<String> authorize) {
    var pages = new ArrayList<Page>();
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    int retries = 0;
    int remaining = 4 * 1024 * 1024;
    while (true) {
      int number = pages.size() + 1;
      String query = "?pageNumber=" + number;
      if (number > 1) query += "&snapshotVersion=" + pages.get(0).snapshotVersion().value();
      var url = origin.resolve("/v1/spaces/" + source.spaceId().value() + "/sources/"
          + source.sourceInstanceId().value() + "/catalog" + query);
      var token = authorize.get();
      if (token == null || !token.matches("[A-Za-z0-9._~-]{16,256}")) throw new SecurityException();

      try {
        byte[] bytes = get(url, token, deadline);
        if (bytes == null && retries++ == 0) {
          Thread.sleep(100);
          continue;
        }
        if (bytes == null) throw unavailable();
        if ((remaining -= bytes.length) < 0) throw new RunStartException("DIRECTORY_LIMIT", 413);
        var body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        var page = codec.readPage(body);
        if (!source.equals(page.source())) throw new SecurityException();
        if (page.totalPoints() > SourceBatch.MAX_POINTS) throw new RunStartException("DIRECTORY_LIMIT", 413);
        if (page.pageNumber() > number) throw new RunStartException("PAGE_GAP", 409);
        if (page.pageNumber() < number) {
          if (!pages.get(page.pageNumber() - 1).equals(page)) throw new RunStartException("PAGE_CONFLICT", 409);
          if (retries++ == 0) continue;
          throw new RunStartException("PAGE_GAP", 409);
        }
        if (!pages.isEmpty()) {
          var first = pages.get(0);
          if (!first.snapshotVersion().equals(page.snapshotVersion()) || first.pageSize() != page.pageSize()
              || first.totalPoints() != page.totalPoints()) throw new RunStartException("SNAPSHOT_CHANGED", 409);
        }
        pages.add(page);
        retries = 0;
        if ((long) number * page.pageSize() >= page.totalPoints()) return new SourceBatch(source, pages);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw unavailable();
      } catch (IOException failure) {
        throw unavailable();
      }
    }
  }

  private static byte[] get(URI url, String token, long deadline) throws IOException {
    if (System.nanoTime() >= deadline) throw unavailable();
    var connection = (HttpURLConnection) url.toURL().openConnection();
    try {
      connection.setConnectTimeout(3000);
      connection.setReadTimeout(5000);
      connection.setInstanceFollowRedirects(false);
      connection.setUseCaches(false);
      connection.setRequestMethod("GET");
      connection.setRequestProperty("Authorization", "Bearer " + token);
      switch (connection.getResponseCode()) {
        case 401, 403 -> throw new SecurityException();
        case 409 -> throw new RunStartException("SNAPSHOT_CHANGED", 409);
        case 503 -> { return null; }
        case 200 -> { }
        default -> throw unavailable();
      }
      try (var input = connection.getInputStream(); var output = new ByteArrayOutputStream()) {
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1; ) {
          if (System.nanoTime() >= deadline) throw unavailable();
          if (output.size() + count > 4 * 1024 * 1024) throw new RunStartException("DIRECTORY_LIMIT", 413);
          output.write(buffer, 0, count);
        }
        if (connection.getContentLengthLong() >= 0 && connection.getContentLengthLong() != output.size())
          throw unavailable();
        return output.toByteArray();
      }
    } finally {
      connection.disconnect();
    }
  }

  private static RunStartException unavailable() {
    return new RunStartException("SOURCE_UNAVAILABLE", 503);
  }
}
