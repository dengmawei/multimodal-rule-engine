package io.gewu.platform.worker.ingress.backup;

import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilderFactory;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 单来源、单授权库。原文不进入 URI、异常消息或日志。 */
final class ClickHouseArchive implements RawArchive {
  private static final Duration TIMEOUT = Duration.ofSeconds(15);
  private static final String READ;
  private static final String APPEND;

  static {
    try (var xml = ClickHouseArchive.class.getResourceAsStream("/mapper/RawKafkaMessageMapper.xml")) {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      var mapper = factory.newDocumentBuilder().parse(xml);
      READ = mapper.getElementsByTagName("select").item(0).getTextContent().strip();
      APPEND = mapper.getElementsByTagName("insert").item(0).getTextContent().strip();
    } catch (Exception malformed) {
      throw new ExceptionInInitializerError(malformed);
    }
  }

  private final Source source;
  private final String endpoint;
  private final String user;
  private final String password;
  private final HttpClient client;

  ClickHouseArchive(Source source, URI origin, String database, String user, String password) {
    if (origin.getHost() == null || origin.getRawUserInfo() != null || origin.getRawQuery() != null
        || origin.getRawFragment() != null || !Set.of("", "/").contains(origin.getPath())
        || !("https".equals(origin.getScheme()) || ("http".equals(origin.getScheme())
            && "127.0.0.1".equals(origin.getHost())))
        || !database.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || user.isBlank() || password.isEmpty())
      throw new IllegalArgumentException("INVALID_RAW_ARCHIVE_CONFIG");

    this.source = source;
    this.endpoint = origin.resolve("/") + "?database=" + database + "&wait_end_of_query=1&async_insert=0";
    this.user = user;
    this.password = password;
    client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
  }

  @Override
  public void save(Map<Offset, String> values) {
    if (values.isEmpty()) return;
    if (values.keySet().stream().anyMatch(key -> !key.source().equals(source)))
      throw new SecurityException("RAW_SOURCE_MISMATCH");

    var positions = values.keySet().stream()
        .map(key -> "(" + key.partition() + "," + key.position() + ")")
        .collect(Collectors.joining(",", "[", "]"));
    var query = "&param_space=" + source.spaceId().value() + "&param_source=" + source.sourceInstanceId().value()
        + "&param_positions=" + URLEncoder.encode(positions, UTF_8);
    var missing = missing(query, values);
    if (missing.isEmpty()) return;

    // 字段为受限身份、数字和 Base64，均不含 TSV 分隔符。墓碑使用 ClickHouse 的 NULL 标记。
    var body = new StringBuilder(APPEND).append('\n');
    for (var key : missing) {
      body.append(source.spaceId().value()).append('\t').append(source.sourceInstanceId().value())
          .append('\t').append(key.partition()).append('\t').append(key.position()).append('\t')
          .append(values.get(key)).append('\n');
    }
    // 响应丢失或部分写入时不确认，重开消费者后先逐位置查证，不能按最大 offset 推进。
    if (!post("", body.toString()).isEmpty() || !missing(query, values).isEmpty())
      throw new IllegalStateException("RAW_WRITE_UNCONFIRMED");
  }

  private Set<Offset> missing(String query, Map<Offset, String> expected) {
    var missing = new LinkedHashSet<>(expected.keySet());
    var response = post(query, READ);
    // TabSeparated 每行以换行结束。截断的末列也可能恰好是合法 Base64 前缀，不能确认或判为原文冲突。
    if (!response.isEmpty() && !response.endsWith("\n"))
      throw new IllegalStateException("INVALID_ARCHIVE_RESPONSE");

    response.lines().forEach(line -> {
      var fields = line.split("\t", -1);
      if (fields.length != 3) throw new IllegalStateException("INVALID_ARCHIVE_RESPONSE");
      var key = new Offset(source, Integer.parseInt(fields[0]), Long.parseLong(fields[1]));
      if (!fields[2].equals(expected.get(key))) throw new Conflict(key);
      missing.remove(key);
    });
    return missing;
  }

  private String post(String query, String body) {
    var request = HttpRequest.newBuilder(URI.create(endpoint + query)).timeout(TIMEOUT)
        .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password)
        .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)).build();
    try {
      var response = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
      if (response.statusCode() != 200 || response.headers().firstValue("X-ClickHouse-Exception-Code").isPresent())
        throw new IllegalStateException("RAW_ARCHIVE_HTTP_FAILURE");
      return response.body();
    } catch (IOException unavailable) {
      throw new IllegalStateException("RAW_ARCHIVE_UNAVAILABLE", unavailable);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("RAW_ARCHIVE_INTERRUPTED", interrupted);
    }
  }
}
