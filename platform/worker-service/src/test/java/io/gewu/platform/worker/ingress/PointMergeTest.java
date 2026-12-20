package io.gewu.platform.worker.ingress;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.DataStreamContract;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PointMergeTest {
  private final Path fixtures = Path.of("../build-verification/src/test/resources");
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();
  private final List<String> messages = Files.readAllLines(fixtures.resolve("group-temperature/v1/readings.jsonl"));
  private final DataStreamContract stream =
      codec.readStream(Files.readString(fixtures.resolve("point-contracts/v1/stream.json")));

  PointMergeTest() throws Exception {}

  private PointRouter.Message row(int partition, int offset, int index) {
    return new PointRouter.Message(codec.parse(stream, partition, offset, messages.get(index)));
  }

  @Test void everySplitOfTheTwoPumpLogsPreservesTriggerOrder() {
    var left = List.of(row(0, 0, 0), row(0, 1, 2), row(0, 2, 3), row(0, 3, 4), row(0, 4, 5), row(0, 5, 6));
    var right = List.of(row(1, 0, 1), row(1, 1, 7));
    // 左侧五个可切分位置，右侧一个。每轮都先给出第二台泵的队首。
    for (int mask = 0; mask < 64; mask++) {
      var merge = new PointMerge(Map.of(0, 6L, 1, 2L));
      var ordered = new ArrayList<PointRouter.Message>();
      int split = (mask & 32) == 0 ? 1 : 2;
      merge.append(1, right.subList(0, split), split);
      int start = 0;
      for (int end = 1; end <= left.size(); end++) {
        if (end < left.size() && (mask & (1 << (end - 1))) == 0) continue;
        merge.append(0, left.subList(start, end), end);
        ordered.addAll(merge.drain());
        if (merge.needsInput(1)) {
          merge.append(1, right.subList(split, 2), 2);
          ordered.addAll(merge.drain());
        }
        start = end;
      }
      assertTrue(merge.finished());
      assertEquals(List.of(left.get(0), right.get(0), left.get(1), left.get(2),
          left.get(3), left.get(4), left.get(5), right.get(1)), ordered, "mask=" + mask);
    }
  }

  @Test void waitsForEachNextHeadAndUsesOffsetsIncludingInvisiblePositions() {
    var merge = new PointMerge(Map.of(0, 8L, 1, 4L, 2, 0L));
    var first = row(0, 2, 0);
    var second = row(0, 4, 0);
    var third = row(1, 0, 1);
    var fourth = row(0, 6, 2);
    var last = row(1, 3, 7);

    merge.append(1, List.of(third, last), 4);
    merge.append(2, List.of(), 0);
    merge.append(0, List.of(), 2);
    assertTrue(merge.drain().isEmpty());
    assertFalse(merge.needsInput(1));
    assertFalse(merge.needsInput(2));
    merge.append(0, List.of(first), 3);
    assertEquals(List.of(first), merge.drain());
    assertTrue(merge.needsInput(0));
    merge.append(0, List.of(second, fourth), 7);
    assertEquals(List.of(second, third, fourth), merge.drain());
    assertFalse(merge.finished());
    merge.append(0, List.of(), 8);
    assertEquals(List.of(last), merge.drain());
    assertTrue(merge.finished());
  }
}
