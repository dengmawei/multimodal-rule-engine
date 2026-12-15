package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionRound.Kind;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KafkaIngressTest {
  private static final KafkaIngress.Partition PARTITION =
      new KafkaIngress.Partition("cluster-a", "topic-instance-a", "telemetry", 2);
  private static final Revision DEPENDENCIES = new Revision("1");
  private static final KafkaIngress.Body DATA = KafkaIngress.Body.data(new EventRecordJsonCodec().encode(
      new EventRecord(new Identity("sample"), new OutputRecord("measurement", new TextValue("D42"),
          new TimestampValue(1, 0), new ObjectValue(Map.of()), new Quality(Set.of("GOOD"), null, List.of()),
          new RecordChange.Append()), Map.of())));

  @Test
  void brokerOffsetsAndDenseLanePositionsAdvanceIndependently() {
    var cursor = KafkaIngress.Cursor.initial("operation", PARTITION, "lane", 40);

    var first = cursor.prepare(PARTITION, 40, 40, 7, DATA, DEPENDENCIES);
    var next = first.checkpoint();
    var second = next.prepare(PARTITION, 41, 46, 7, DATA, DEPENDENCIES);

    assertEquals(1, first.input().input().position().laneSequence());
    assertEquals(2, second.input().input().position().laneSequence());
    assertEquals(2, second.input().input().position().sourcePosition());
    assertEquals(47, second.checkpoint().nextOffset());
    assertEquals(7, second.checkpoint().leaderEpoch());
    assertNotEquals(first.input().input().deliveryId(), second.input().input().deliveryId());
  }

  @Test
  void anUncertainReplyReadsBackAnAlreadyCoveredOffsetWithoutASecondDelivery() {
    var cursor = KafkaIngress.Cursor.initial("operation", PARTITION, "lane", 0);
    var admitted = cursor.prepare(PARTITION, 0, 0, 2, DATA, DEPENDENCIES);

    var retryAfterRestart = admitted.checkpoint().prepare(
        PARTITION, 0, 0, 2, DATA, DEPENDENCIES);
    assertNull(retryAfterRestart.input());
    assertEquals(admitted.checkpoint(), retryAfterRestart.checkpoint());
    assertEquals(PARTITION.deliveryId(0), admitted.input().input().deliveryId());
  }

  @Test
  void oldConsumerAndRecreatedTopicCannotAdvanceTheCheckpoint() {
    var cursor = KafkaIngress.Cursor.initial("operation", PARTITION, "lane", 12);
    var replacement = new KafkaIngress.Partition("cluster-a", "topic-instance-b", "telemetry", 2);

    assertEquals("KAFKA_SOURCE_PARTITION_CHANGED", assertThrows(RunStartException.class,
        () -> cursor.prepare(replacement, 12, 12, 1, DATA, DEPENDENCIES)).code());
    var advanced = cursor.prepare(PARTITION, 12, 12, 1, DATA, DEPENDENCIES).checkpoint();
    assertEquals("KAFKA_SOURCE_CURSOR_STALE", assertThrows(RunStartException.class,
        () -> advanced.prepare(PARTITION, 12, 13, 1, DATA, DEPENDENCIES)).code());
    assertNotEquals(PARTITION.deliveryId(12), replacement.deliveryId(12));
  }

  @Test
  void sourceEndCarriesNoDataAndIsOrderedInTheSameLane() {
    var cursor = KafkaIngress.Cursor.initial("operation", PARTITION, "lane", 0);
    var body = new KafkaIngress.Body(Kind.INPUT_END, null, null);

    var end = cursor.prepare(PARTITION, 0, 0, 1, body, DEPENDENCIES);
    assertEquals(Kind.INPUT_END, end.input().input().kind());
    assertNull(end.input().input().eventPayload());
    assertEquals(1, end.checkpoint().nextOffset());
  }
}
