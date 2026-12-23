package io.gewu.platform.asset;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.PointField;
import io.gewu.platform.contracts.SourceCatalog.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class SourceBatchTest {
  private final Source source = new Source(new Identity("plant"), new Identity("kafka.cluster.original"));
  private final Revision version = new Revision("99999999999999999999999999");

  private Entry point(String code) {
    return new Entry(new Identity("D1"), "泵", code, new PointField("properties." + code,
        new Identity(code), ValueType.Primitive.FLOAT64, "MPa"));
  }

  @Test
  void onlyOrderedContentAndVersionDetermineTheStoredPages() {
    var a = point("in");
    var b = point("out");
    var first = new Page(1, source, version, 1, 1, 2, List.of(a));
    var second = new Page(1, source, version, 2, 1, 2, List.of(b));
    var full = new SourceBatch(source, List.of(first, first, second));
    assertEquals(SourceBatch.local(source, version, List.of(a, b)).body(), full.body());
    assertNotEquals(SourceBatch.local(source, version, List.of(b, a)).body(), full.body());
    assertEquals(List.of(a, b), SourceBatch.read(source, full.body()).entries());
    assertEquals("PAGE_GAP", assertThrows(PointContractException.class,
        () -> new SourceBatch(source, List.of(first))).code());
    assertEquals("PAGE_CONFLICT", assertThrows(PointContractException.class,
        () -> new SourceBatch(source, List.of(first, new Page(1, source, version, 1, 1, 2, List.of(b))))).code());
  }

  @Test
  void memberOrderAcrossProcessesIsIrrelevantButPointOrderStillMatters() {
    var batch = SourceBatch.local(source, version, List.of(point("in"), point("out")));
    String type = "\"kind\":\"primitive\",\"data\":\"FLOAT64\"";
    String reversed = "\"data\":\"FLOAT64\",\"kind\":\"primitive\"";
    String json = batch.body();
    String reordered = json.contains(type) ? json.replace(type, reversed) : json.replace(reversed, type);
    assertNotEquals(json, reordered);
    batch.requireSame(SourceBatch.read(source, reordered));
    var swapped = SourceBatch.local(source, version, List.of(point("out"), point("in")));
    assertEquals("SNAPSHOT_CONFLICT", assertThrows(IllegalArgumentException.class,
        () -> batch.requireSame(swapped)).getMessage());
  }

  @Test
  void onlyExplicitFullResponseCanDeclareEmpty() {
    var empty = new SourceBatch(source, List.of(new Page(1, source, version, 1, 2, 0, List.of())));
    assertTrue(SourceBatch.read(source, empty.body()).entries().isEmpty());
    assertThrows(IllegalArgumentException.class, () -> SourceBatch.local(source, version, List.of()));
    assertThrows(PointContractException.class, () -> new SourceBatch(source, List.of()));
  }
}
