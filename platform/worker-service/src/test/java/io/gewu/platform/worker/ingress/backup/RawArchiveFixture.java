package io.gewu.platform.worker.ingress.backup;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.SourceCatalog.Source;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;

/** 每个显式用例独占新库。独立核对原表的每一行，包括同位同文副本及同位异文。 */
final class RawArchiveFixture {
  private final int port = Integer.parseInt(System.getenv("RAW_TEST_PORT"));
  private final URI origin = URI.create("http://127.0.0.1:" + port);
  private final String database = System.getenv("RAW_TEST_DATABASE");
  private final String user = System.getenv("RAW_TEST_USER");
  private final String secret = System.getenv("RAW_TEST_PASSWORD");
  private final HttpClient client = HttpClient.newHttpClient();
  private final String verify = sql("RawArchiveVerificationMapper", "select");

  void requireEmpty() throws Exception {
    assertTrue(database.matches("raw_lab_[0-9a-f]{32}"));
    assertTrue(user.matches("probe_[0-9a-f]{16}"));
    assertTrue(secret.matches("[0-9a-f]{64}"));
    assertTrue(query(verify, "").isEmpty(), "ARCHIVE_NOT_EMPTY");
  }

  ClickHouseArchive open(Source source) {
    return new ClickHouseArchive(source, origin, database, user, secret);
  }

  private static String prefix(Source source) {
    return source.spaceId().value() + "\t" + source.sourceInstanceId().value() + "\t";
  }

  int assertRows(Source source, List<String> expected) throws Exception {
    var rows = query(verify, "").lines().toList();
    var wanted = expected.stream().map(row -> prefix(source) + row).toList();
    // 完整有序列表相等才通过。直接比较列表会让 JUnit 在失败消息中展开未知原文。
    if (!wanted.equals(rows)) {
      var summary = difference(prefix(source), wanted, rows);
      System.out.println(summary);
      fail("RAW_ARCHIVE_ROWS_MISMATCH");
    }
    return rows.size();
  }

  /** 只统计断言所用的这次回读。再次查询可能已发生合并，不能用于解释前一次失败。 */
  private static String difference(String source, List<String> wanted, List<String> rows) {
    var firstFour = new ArrayList<Boolean>();
    for (int i = 0; i < Math.min(4, wanted.size()); i++)
      firstFour.add(i < rows.size() && wanted.get(i).equals(rows.get(i)));

    var positions = new HashSet<String>();
    for (var row : wanted) {
      var fields = row.split("\t", -1);
      positions.add(fields[2] + "\t" + fields[3]);
    }
    int unexpected = 0, foreign = 0, malformed = 0;
    for (var row : rows) {
      var fields = row.split("\t", -1);
      if (fields.length != 6) malformed++;
      if (fields.length >= 2 && !row.startsWith(source)) foreign++;
      if (fields.length >= 4 && !positions.contains(fields[2] + "\t" + fields[3])) unexpected++;
    }
    return "archive-diff total=" + rows.size() + " firstFour=" + firstFour
        + " offset4A=" + Collections.frequency(rows, source + "0\t4\t0\t41")
        + " offset4B=" + Collections.frequency(rows, source + "0\t4\t0\t42")
        + " unexpectedPositions=" + unexpected + " foreignRows=" + foreign + " malformed=" + malformed
        + " firstDifference=" + firstDifference(wanted, rows);
  }

  private static String firstDifference(List<String> wanted, List<String> rows) {
    var types = List.of("SPACE", "SOURCE", "PARTITION", "OFFSET", "NULL_FLAG", "PAYLOAD");
    for (int i = 0; i < Math.min(wanted.size(), rows.size()); i++) {
      if (wanted.get(i).equals(rows.get(i))) continue;
      var actual = rows.get(i).split("\t", -1);
      if (actual.length != types.size()) return "FIELD_COUNT";
      var expected = wanted.get(i).split("\t", -1);
      for (int field = 0; field < types.size(); field++)
        if (!expected[field].equals(actual[field])) return types.get(field);
    }
    return rows.size() < wanted.size() ? "MISSING_ROW" : "EXTRA_ROW";
  }

  /** 直接从测试端构造重复行和冲突行，禁止走生产查重入口消去反例。 */
  void seed(Source source, String... records) throws Exception {
    var body = new StringBuilder(sql("RawKafkaMessageMapper", "insert")).append('\n');
    for (var record : records) body.append(prefix(source)).append(record).append('\n');
    assertTrue(query(body.toString(), "&wait_end_of_query=1&async_insert=0").isEmpty(), "UNEXPECTED_INSERT_BODY");
  }

  String query(String statement, String params) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(origin + "/?database=" + database + params))
        .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", secret)
        .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(statement)).build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
    assertEquals(200, response.statusCode());
    assertTrue(response.headers().firstValue("X-ClickHouse-Exception-Code").isEmpty());
    return response.body();
  }

  void interruptReply(Source source, String record) throws Exception {
    var content = (sql("RawKafkaMessageMapper", "insert") + "\n" + prefix(source) + record + "\n").getBytes(UTF_8);
    var headers = "POST /?database=" + database + "&wait_end_of_query=1&async_insert=0 HTTP/1.1\r\n"
        + "Host: 127.0.0.1:" + port + "\r\nX-ClickHouse-User: " + user + "\r\nX-ClickHouse-Key: " + secret
        + "\r\nContent-Length: " + content.length + "\r\nConnection: close\r\n\r\n";
    try (var socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(20000);
      socket.getOutputStream().write(headers.getBytes(UTF_8));
      socket.getOutputStream().write(content);
      assertEquals('H', socket.getInputStream().read());
    }
  }

  static String sql(String mapper, String tag) {
    try (var xml = RawArchiveFixture.class.getResourceAsStream("/mapper/" + mapper + ".xml")) {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      return factory.newDocumentBuilder().parse(xml).getElementsByTagName(tag).item(0).getTextContent().strip();
    } catch (Exception invalid) {
      throw new IllegalStateException("INVALID_TEST_MAPPER");
    }
  }
}
