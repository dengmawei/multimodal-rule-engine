package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class LegacyWindowBaselineTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void sameMinuteHasOneTrailingWatermarkAndNoEnd() {
    var inputs = PeriodKafkaSustainedVerifier.firstWindow(8);
    assertEquals(9, inputs.size());
    for (int i = 0; i < 8; i++) {
      var row = inputs.get(i);
      assertEquals(0, row.partition());
      assertEquals("DATA", row.kind());
      assertNull(row.watermark());
      assertTrue(row.payload().contains("capacity-D" + i));
    }
    assertEquals(new KafkaRunFixture.Input(0, "WATERMARK", PeriodApplicationsIT.stamp(60_000), null),
        inputs.get(8));
  }

  @Test
  void unavailableCountsAndConnectionsCannotBecomeSuccessfulZeros(@TempDir Path dir) throws Exception {
    for (String raw : List.of("{}", "{\"settled\":null}", "{\"settled\":-1}", "{\"settled\":\"0\"}")) {
      var row = JSON.readTree(raw);
      assertThrows(IllegalArgumentException.class, () -> LegacyWindowBaseline.count(row, "settled"));
    }
    var file = dir.resolve("missing.jsonl");
    var run = new LegacyWindowBaseline(file, 8, 5000);
    var missing = assertThrows(IllegalArgumentException.class,
        () -> LegacyWindowBaseline.count(JSON.readTree("{}"), "admitted"));
    run.failed(missing);
    assertEquals("MISSING_OBSERVATION", JSON.readTree(Files.readAllLines(file).get(1)).get("reason").asText());
    assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> new LegacyWindowBaseline(file, 8, 5000));

    var offline = dir.resolve("offline.jsonl");
    new LegacyWindowBaseline(offline, 8, 5000).failed(new ConnectException("private-endpoint"));
    var failed = JSON.readTree(Files.readAllLines(offline).get(1));
    assertEquals("FAILED", failed.get("event").asText());
    assertEquals("CONNECTION_FAILED", failed.get("reason").asText());
    assertFalse(Files.readString(offline).contains("private-endpoint"));
  }

  @Test
  void replayRecordedFrontiersWithoutCountingTimeoutAsCatchUp() throws Exception {
    // 只复核归档中的守恒和判定逻辑。新一轮的速率、采样次数和具体进度没有固定门槛。
    var directory = SourcePolicy.root().resolve("build-verification/legacy-window");
    for (String run : List.of("smoke", "rate5000", "rate10000", "missing-trace", "timing")) {
      var rows = Files.readAllLines(directory.resolve(run + ".jsonl"));
      int devices = JSON.readTree(rows.get(0)).required("devices").asInt();
      var published = JSON.readTree(rows.get(1));
      assertEquals(devices + 1, published.required("sent").asInt());
      assertEquals(devices + 1, published.required("verified").asInt());
      var result = JSON.readTree(rows.get(rows.size() - 1));
      boolean small = run.equals("smoke");
      assertEquals(small ? "VERIFIED" : "FAILED", result.required("event").asText());
      if (!small) assertEquals("DRAIN_TIMEOUT", result.required("phase").asText());
      assertTrue(rows.size() > 3);
      long previous = 0;
      for (int i = 2; i < rows.size() - 1; i++) {
        var sample = JSON.readValue(rows.get(i), LegacyWindowBaseline.Sample.class);
        assertTrue(sample.startMs() >= previous && sample.endMs() >= sample.startMs());
        previous = sample.endMs();
        assertEquals(small && i == rows.size() - 2, sample.caughtUp(devices));
      }
    }
  }
}
