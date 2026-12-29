package io.gewu.platform.worker.ingress.backup;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import java.net.URLEncoder;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 仅显式运行。宿主预建本轮独占空库和原表，传入临时身份，关闭虚机时整体回收。 */
class ClickHouseArchiveIT {
  private static final Source SOURCE = new Source(new Identity("plant-a"),
      new Identity("kafka.lab.AAAAAAAAAAAAAAAAAAAAAQ"));
  private static final String POSITIONS = "[(0,2),(0,9),(0,9007199254740993),(1,9223372036854775807)]";
  private final RawArchiveFixture db = new RawArchiveFixture();

  @Test void realArchiveReadbackAndInterruptedReceipt() throws Exception {
    db.requireEmpty();
    checkCompact(0);

    var values = new LinkedHashMap<Offset, String>();
    values.put(new Offset(SOURCE, 0, 2), "AP8K");
    values.put(new Offset(SOURCE, 0, 9), "");
    values.put(new Offset(SOURCE, 0, 9007199254740993L), "\\N");
    values.put(new Offset(SOURCE, 1, Long.MAX_VALUE), "YWJj");
    var archive = db.open(SOURCE);
    archive.save(values);
    checkCompact(4);
    var rows = List.of("0\t2\t0\t00FF0A", "0\t9\t0\t", "0\t9007199254740993\t1\t",
        "1\t9223372036854775807\t0\t616263");
    db.assertRows(SOURCE, rows);
    db.open(SOURCE).save(values);
    db.assertRows(SOURCE, rows);

    var next = new Offset(SOURCE, 1, 11);
    assertThrows(RawArchive.Conflict.class, () ->
        archive.save(Map.of(new Offset(SOURCE, 0, 9), "\\N", next, "Yg==")));
    db.assertRows(SOURCE, rows);

    // 直接按生产写入格式提交一条合成记录，在收到状态行的第一个字节后关闭，不读取状态码。
    db.interruptReply(SOURCE, "1\t11\tYg==");
    var withPending = new ArrayList<>(rows);
    withPending.add(3, "1\t11\t0\t62");
    db.assertRows(SOURCE, withPending);
    db.open(SOURCE).save(Map.of(next, "Yg=="));
    db.assertRows(SOURCE, withPending);

    // 两条不同原文共享位置。先匹配到任意一条都不能跳过另一条。
    db.interruptReply(SOURCE, "1\t11\tYQ==");
    withPending.add(3, "1\t11\t0\t61");
    db.assertRows(SOURCE, withPending);
    for (var candidate : List.of("YQ==", "Yg=="))
      assertThrows(RawArchive.Conflict.class, () -> db.open(SOURCE).save(Map.of(next, candidate)));
    db.assertRows(SOURCE, withPending);
  }

  private void checkCompact(int count) throws Exception {
    var params = "&param_space=" + SOURCE.spaceId().value() + "&param_source=" + SOURCE.sourceInstanceId().value()
        + "&param_positions=" + URLEncoder.encode(POSITIONS, UTF_8);
    var body = JsonMapper.builder().build().readTree(
        db.query(RawArchiveFixture.sql("RawKafkaMessageMapper", "select"), params));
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
}
