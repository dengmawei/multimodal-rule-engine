package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.KafkaIngress;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface KafkaIngressMapper {
  List<Checkpoint> list(@Param("operation") String operation);
  Checkpoint find(@Param("operation") String operation, @Param("source") String source);
  int insert(Checkpoint checkpoint);
  int advance(@Param("before") Checkpoint before, @Param("after") Checkpoint after);

  record Checkpoint(String operationId, String sourceId, String clusterId, String topicId, String topic,
      int partitionNumber, String laneId, long startOffset, long nextOffset, long admitted, Integer leaderEpoch) {
    static Checkpoint from(KafkaIngress.Cursor cursor) {
      var partition = cursor.partition();
      return new Checkpoint(cursor.operationId(), partition.sourceId(), partition.clusterId(), partition.topicId(),
          partition.topic(), partition.number(), cursor.laneId(), cursor.startOffset(), cursor.nextOffset(),
          cursor.admitted(), cursor.leaderEpoch());
    }

    KafkaIngress.Cursor cursor() {
      var partition = new KafkaIngress.Partition(clusterId, topicId, topic, partitionNumber);
      if (!partition.sourceId().equals(sourceId)) throw new IllegalStateException("KAFKA_SOURCE_CHECKPOINT_CORRUPT");
      return new KafkaIngress.Cursor(operationId, partition, laneId, startOffset, nextOffset, admitted, leaderEpoch);
    }
  }
}
