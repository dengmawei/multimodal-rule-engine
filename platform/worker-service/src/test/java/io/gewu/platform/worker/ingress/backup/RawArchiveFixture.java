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
    assertEquals("", query(verify, ""));
  }

  ClickHouseArchive open(Source source) {
    return new ClickHouseArchive(source, origin, database, user, secret);
  }

  private static String prefix(Source source) {
    return source.spaceId().value() + "\t" + source.sourceInstanceId().value() + "\t";
  }

  List<String> assertRows(Source source, List<String> expected) throws Exception {
    var rows = query(verify, "").lines().toList();
    assertEquals(expected.stream().map(row -> prefix(source) + row).toList(), rows);
    return rows;
  }

  /** 直接从测试端构造重复行和冲突行，禁止走生产查重入口消去反例。 */
  void seed(Source source, String... records) throws Exception {
    var body = new StringBuilder(sql("RawKafkaMessageMapper", "insert")).append('\n');
    for (var record : records) body.append(prefix(source)).append(record).append('\n');
    assertEquals("", query(body.toString(), "&wait_end_of_query=1&async_insert=0"));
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
