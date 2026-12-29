package io.gewu.platform.worker.ingress.backup;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 仅显式运行。宿主预建本轮独占空库和原表，传入临时身份，关闭虚机时整体回收。 */
class ClickHouseArchiveIT {
  private static final Source SOURCE = new Source(new Identity("plant-a"),
      new Identity("kafka.lab.AAAAAAAAAAAAAAAAAAAAAQ"));
  private static final String PREFIX = SOURCE.spaceId().value() + "\t" + SOURCE.sourceInstanceId().value() + "\t";
  private static final String POSITIONS = "[(0,2),(0,9),(0,9007199254740993),(1,9223372036854775807)]";
  private final int port = Integer.parseInt(System.getenv("RAW_TEST_PORT"));
  private final URI origin = URI.create("http://127.0.0.1:" + port);
  private final String database = System.getenv("RAW_TEST_DATABASE");
  private final String user = System.getenv("RAW_TEST_USER");
  private final String secret = System.getenv("RAW_TEST_PASSWORD");
  private final HttpClient client = HttpClient.newHttpClient();
  private final String verify = sql("RawArchiveVerificationMapper", "select");

  private ClickHouseArchive open() {
    return new ClickHouseArchive(SOURCE, origin, database, user, secret);
  }

  @Test void realArchiveReadbackAndInterruptedReceipt() throws Exception {
    assertTrue(database.matches("raw_lab_[0-9a-f]{32}"));
    assertTrue(user.matches("probe_[0-9a-f]{16}"));
    assertTrue(secret.matches("[0-9a-f]{64}"));
    assertEquals("", query(verify, ""));
    checkCompact(0);

    var values = new LinkedHashMap<Offset, String>();
    values.put(new Offset(SOURCE, 0, 2), "AP8K");
    values.put(new Offset(SOURCE, 0, 9), "");
    values.put(new Offset(SOURCE, 0, 9007199254740993L), "\\N");
    values.put(new Offset(SOURCE, 1, Long.MAX_VALUE), "YWJj");
    var archive = open();
    archive.save(values);
    checkCompact(4);
    var rows = List.of("0\t2\t0\t00FF0A", "0\t9\t0\t", "0\t9007199254740993\t1\t",
        "1\t9223372036854775807\t0\t616263");
    assertRows(rows);
    open().save(values);
    assertRows(rows);

    var next = new Offset(SOURCE, 1, 11);
    assertThrows(RawArchive.Conflict.class, () ->
        archive.save(Map.of(new Offset(SOURCE, 0, 9), "\\N", next, "Yg==")));
    assertRows(rows);

    // 直接按生产写入格式提交一条合成记录，在收到状态行的第一个字节后关闭，不读取状态码。
    interruptReply("1\t11\tYg==");
    var withPending = new ArrayList<>(rows);
    withPending.add(3, "1\t11\t0\t62");
    assertRows(withPending);
    open().save(Map.of(next, "Yg=="));
    assertRows(withPending);

    // 两条不同原文共享位置。先匹配到任意一条都不能跳过另一条。
    interruptReply("1\t11\tYQ==");
    withPending.add(3, "1\t11\t0\t61");
    assertRows(withPending);
    for (var candidate : List.of("YQ==", "Yg=="))
      assertThrows(RawArchive.Conflict.class, () -> open().save(Map.of(next, candidate)));
    assertRows(withPending);
  }

  private void assertRows(List<String> expected) throws Exception {
    var rows = query(verify, "").lines().toList();
    assertEquals(expected.stream().map(row -> PREFIX + row).toList(), rows);
  }

  private void checkCompact(int count) throws Exception {
    var params = "&param_space=" + SOURCE.spaceId().value() + "&param_source=" + SOURCE.sourceInstanceId().value()
        + "&param_positions=" + URLEncoder.encode(POSITIONS, UTF_8);
    var body = JsonMapper.builder().build().readTree(query(sql("RawKafkaMessageMapper", "select"), params));
    var meta = body.get("meta");
    assertEquals(3, meta.size());
    assertEquals("Int32", meta.get(0).get("type").stringValue());
    assertEquals("Int64", meta.get(1).get("type").stringValue());
    assertEquals("Nullable(String)", meta.get(2).get("type").stringValue());
    assertEquals(count, body.get("rows").intValue());
    assertEquals(count, body.get("data").size());
    if (count > 0) {
      var offsets = new HashSet<String>();
      for (var row : body.get("data")) offsets.add(row.get(1).getNodeType().name());
      System.out.println("offsetTypes=" + offsets);
    }
  }

  private String query(String statement, String params) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(origin + "/?database=" + database + params))
        .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", secret)
        .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(statement)).build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
    assertEquals(200, response.statusCode());
    assertTrue(response.headers().firstValue("X-ClickHouse-Exception-Code").isEmpty());
    return response.body();
  }

  private void interruptReply(String record) throws Exception {
    var content = (sql("RawKafkaMessageMapper", "insert") + "\n" + PREFIX + record + "\n").getBytes(UTF_8);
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

  private static String sql(String mapper, String tag) {
    try (var xml = ClickHouseArchiveIT.class.getResourceAsStream("/mapper/" + mapper + ".xml")) {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      return factory.newDocumentBuilder().parse(xml).getElementsByTagName(tag).item(0).getTextContent().strip();
    } catch (Exception invalid) {
      throw new IllegalStateException("INVALID_TEST_MAPPER");
    }
  }
}
