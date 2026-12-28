package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 固定 Worker 有界接管。日志由部署方事先独占分配。每个分区的计算和交付使用不同物理日志。 */
public final class SamplingChannel {
  private SamplingChannel() {}

  public record Storage(String spaceId, String runId, String planFingerprint, String clusterId,
                        String sourceTopic, int sourcePartition, long startOffset, String journalTopic,
                        String journalId, long validMillis, String subscriber, int maxRecords, long reserveBytes) {
    public Storage {
      List.of(new Identity(spaceId), new Identity(runId), new PackageDigest(planFingerprint),
          clusterId, sourceTopic, journalTopic, journalId);
      if (sourceTopic.equals(journalTopic) || sourcePartition < 0 || startOffset < 0 || validMillis < 1
          || maxRecords < 1 || maxRecords > 32 || reserveBytes < 1048576)
        throw new IllegalArgumentException("INVALID_CHANNEL");
      if (subscriber != null && new Identity(subscriber).value().equals(runId))
        throw new IllegalArgumentException("INDEPENDENT_SUBSCRIBER_REQUIRED");
    }
  }

  public record Writer(Boundary origin, long epoch, Identity permit, CodecRef format,
                       int index, long deliveryEpoch) {
    public Authority authority() {
      if (origin.commitSeq() != 0 || index < 0 || deliveryEpoch < 0)
        throw new IllegalArgumentException("INVALID_INITIAL_GRANT");
      return new Authority(origin, epoch, permit, Map.of(new Identity("input"), 0L), format, null);
    }
  }

  public record Start(IdentityProof host, Receipt receipt, Storage storage, List<Writer> writers,
                      List<SamplingActivation.Output> outputs, long until) {
    public Start {
      List.of(host, receipt, storage);
      writers = List.copyOf(writers);
      outputs = List.copyOf(outputs);
      if (writers.isEmpty() || writers.size() > 32 || outputs.size() > 1
          || (storage.subscriber() == null) != outputs.isEmpty())
        throw new IllegalArgumentException("UNSUPPORTED_CHANNEL_LAYOUT");
    }
    public PackageDigest digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(UTF_8));
    }

    /** 附着到本次完整计划、分区、交付代次、物理日志和已核准的点发布。 */
    public PackageDigest binding(Writer writer) {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(
          List.of("sampling-delivery-v1", host, receipt, storage, writer, outputs, until)).getBytes(UTF_8));
    }
  }

  /** 原帧及交付原件仅供控制端核账，不得从面向用户的状态接口外发。 */
  public record Evidence(String frame, String target, String revision, long scanned, long backlog,
                         long inFlight, long unknown, long confirmed, List<String> attempts, Detail detail) {
    public Evidence(String frame, String target, String revision, long scanned, long backlog,
                    long inFlight, long unknown, long confirmed, List<String> attempts) {
      this(frame, target, revision, scanned, backlog, inFlight, unknown, confirmed, attempts, null);
    }
  }
  public record Lane(String branch, int partition, String device, long next, Long firstReceivedAt,
                     Long progress, boolean idle, boolean blocking) {}
  /** 临时队列只传归属和计量，不传原报。请求摘要覆盖固定会话和分区租约。 */
  public record Pending(Boundary head, long next, String object, String trigger, long items, long oldestMillis,
                        String target, String revision, long inFlight, long unknown, long confirmed) {}
  public record Snapshot(PackageDigest request, long started, long observed, List<Pending> pending) {
    public Snapshot { pending = List.copyOf(pending); }
  }

  /** 控制端仅核验已提交结果，保留原报角色和实际参与成员，不读取旁路最新值。 */
  public record Input(String reading, String member, String event, Map<String, Double> roles) {
    public Input { roles = Map.copyOf(roles); }
  }
  public record Detail(Input trigger, String field, double value, String resultKey, List<Input> participants) {
    public Detail { participants = List.copyOf(participants); }
  }
  public record Stage(Boundary head, long next, Evidence evidence) {}
  public record Effect(String target, String operation, String effect, String attempt,
                       String payloadDigest, long elapsedNanos, int confirmed) {}
  public record Result(PackageDigest request, long nextOffset, List<Stage> stages, List<Effect> effects,
                       Long subscribed, List<String> values, int unresolved, long started, long observed,
                       List<Lane> lanes) {
    public Result summary() {
      return new Result(request, nextOffset, stages.stream().map(s -> new Stage(s.head(), s.next(), null)).toList(),
          effects, subscribed, values, unresolved, started, observed, List.of());
    }
  }
}
