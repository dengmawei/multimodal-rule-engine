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
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 单来源、单授权库。原文不进入 URI、异常消息或日志。 */
final class ClickHouseArchive implements RawArchive {
  private static final Duration TIMEOUT = Duration.ofSeconds(15);
  private static final JsonMapper JSON = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .build();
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
    for (var row : completeRows(post(query, READ))) {
      if (!row.isArray() || row.size() != 3 || !row.get(0).isIntegralNumber()
          || !row.get(0).canConvertToInt() || row.get(0).intValue() < 0
          || !(row.get(2).isNull() || row.get(2).isString())) throw invalidResponse();

      var key = new Offset(source, row.get(0).intValue(), position(row.get(1)));
      var value = expected.get(key);
      if (value == null) throw invalidResponse();
      // 只有原生 JSON null 对应墓碑。空字符串是空字节，字面量反斜线 N 不能代替 null。
      if ("\\N".equals(value) ? !row.get(2).isNull() : !value.equals(row.get(2).stringValue()))
        throw new Conflict(key);
      missing.remove(key);
    }
    return missing;
  }

  /** 整行截断也可能恰好覆盖全部待查位置。必须先读完整份结果，核对列序和行数后才可补写或确认。 */
  private static JsonNode completeRows(String response) {
    JsonNode result;
    try {
      result = JSON.readTree(response);
    } catch (JacksonException malformed) {
      // 解析异常可能携带原文片段，不向外传递。
      throw invalidResponse();
    }
    if (result == null || !result.isObject() || result.has("exception")) throw invalidResponse();
    var meta = result.path("meta");
    var data = result.path("data");
    var count = result.path("rows");
    if (!meta.isArray() || meta.size() != 3
        || !column(meta.get(0), "kafka_partition", "Int32")
        || !column(meta.get(1), "kafka_offset", "Int64")
        || !column(meta.get(2), "payload_base64", "Nullable(String)")
        || !data.isArray() || !count.isIntegralNumber() || !count.canConvertToInt()
        || count.intValue() != data.size()) throw invalidResponse();
    return data;
  }

  private static boolean column(JsonNode field, String name, String type) {
    return name.equals(field.path("name").stringValue()) && type.equals(field.path("type").stringValue());
  }

  /** ClickHouse 的 Int64 输出可配置为带引号的十进制串。两种表示均按精确整数核对，不经浮点数转换。 */
  private static long position(JsonNode node) {
    if (node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0) return node.longValue();
    if (node.isString() && node.stringValue().matches("0|[1-9][0-9]{0,18}")) {
      try {
        return Long.parseLong(node.stringValue());
      } catch (NumberFormatException overflow) {
        throw invalidResponse();
      }
    }
    throw invalidResponse();
  }

  private static IllegalStateException invalidResponse() {
    return new IllegalStateException("INVALID_ARCHIVE_RESPONSE");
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
