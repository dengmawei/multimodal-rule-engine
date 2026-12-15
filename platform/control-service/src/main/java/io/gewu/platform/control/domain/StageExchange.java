package io.gewu.platform.control.domain;

import java.util.Objects;

/** 控制面拥有阶段交换接管与已处理前沿。Worker 的 R 仍留在执行帧。 */
public final class StageExchange {
  private StageExchange() {}

  public static final int MAX_RETAINED_RECORDS = 4096;

  public record Lane(String operationId, String exchangeId, long admitted, long settled,
      Long admittedWatermark, Long settledWatermark) {
    public static Lane initial(String operation, String exchange) {
      return new Lane(operation, exchange, 0, 0, null, null);
    }

    public Lane admit(Long watermark) {
      return admit(watermark, MAX_RETAINED_RECORDS);
    }

    public Lane admit(Long watermark, int lifetimePositionLimit) {
      if (admitted >= lifetimePositionLimit) throw new RunStartException("STAGE_EXCHANGE_RETENTION_QUOTA", 429);
      ordered(admittedWatermark, watermark);
      return new Lane(operationId, exchangeId, admitted + 1, settled,
          watermark == null ? admittedWatermark : watermark, settledWatermark);
    }

    public Lane settle(long position, Long watermark) {
      if (position != settled + 1 || position > admitted) throw conflict("STAGE_EXCHANGE_SETTLEMENT_OUT_OF_ORDER");
      ordered(settledWatermark, watermark);
      return new Lane(operationId, exchangeId, admitted, position, admittedWatermark,
          watermark == null ? settledWatermark : watermark);
    }

    private static void ordered(Long previous, Long current) {
      if (previous != null && current != null && current < previous) throw conflict("STAGE_EXCHANGE_WATERMARK_REGRESSION");
    }
  }

  public record Delivery(String operationId, String exchangeId, long position, String deliveryId,
      String producerDigest, String inputDigest, String inputPayload) {}

  public record RevisionHead(String operationId, String exchangeId, String resultKey, long revision, String payloadDigest) {
    public boolean admits(long incoming, String digest) {
      if (incoming < revision || (incoming == revision && !Objects.equals(payloadDigest, digest))) {
        throw conflict("STAGE_EXCHANGE_REVISION_CONFLICT");
      }
      if (incoming > revision && incoming - revision != 1) throw conflict("STAGE_EXCHANGE_REVISION_GAP");
      return incoming > revision;
    }
  }

  public record Terminal(String operationId, String stageId, String effectId, String frameDigest, String payload) {}

  public record Publication(String operationId, String stageId, String causeId, String evidenceDigest,
      long watermarkMillis, int acknowledgedUnits) {}

  /** H 与终结的有限发布时间独立于 W。一个阶段只向每条冻结输出边交接一次终结。 */
  public record TerminalPublication(String operationId, String stageId, String exchangeId, String causeId,
      String evidenceDigest, String deliveryId, long analysisEndMillis, long publicationMillis, long targetMillis,
      int acknowledgedUnits) {
    public TerminalPublication {
      if (publicationMillis < analysisEndMillis || targetMillis < publicationMillis || acknowledgedUnits < 0) {
        throw conflict("STAGE_EXCHANGE_END_PROGRESS_INVALID");
      }
    }
  }

  private static RunStartException conflict(String code) { return new RunStartException(code, 409); }
}
