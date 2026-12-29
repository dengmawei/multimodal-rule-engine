package io.gewu.platform.plan;

import com.fasterxml.jackson.annotation.JsonInclude;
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
                        String journalId, long validMillis, String subscriber, int maxRecords, long reserveBytes,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Long endOffsetExclusive,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean resident,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String validitySourceKey) {
    public Storage(String spaceId, String runId, String planFingerprint, String clusterId,
                   String sourceTopic, int sourcePartition, long startOffset, String journalTopic,
                   String journalId, long validMillis, String subscriber, int maxRecords, long reserveBytes,
                   Long endOffsetExclusive, Boolean resident) {
      this(spaceId, runId, planFingerprint, clusterId, sourceTopic, sourcePartition, startOffset, journalTopic,
          journalId, validMillis, subscriber, maxRecords, reserveBytes, endOffsetExclusive, resident, null);
    }

    public Storage(String spaceId, String runId, String planFingerprint, String clusterId,
                   String sourceTopic, int sourcePartition, long startOffset, String journalTopic,
                   String journalId, long validMillis, String subscriber, int maxRecords, long reserveBytes,
                   Long endOffsetExclusive) {
      this(spaceId, runId, planFingerprint, clusterId, sourceTopic, sourcePartition, startOffset, journalTopic,
          journalId, validMillis, subscriber, maxRecords, reserveBytes, endOffsetExclusive, null);
    }

    public boolean continuous() { return Boolean.TRUE.equals(resident); }

    /** 未批准结束位点时保持一次接管，原序列化字节及其他图的截止证明不变。 */
    public Storage(String spaceId, String runId, String planFingerprint, String clusterId,
                   String sourceTopic, int sourcePartition, long startOffset, String journalTopic,
                   String journalId, long validMillis, String subscriber, int maxRecords, long reserveBytes) {
      this(spaceId, runId, planFingerprint, clusterId, sourceTopic, sourcePartition, startOffset, journalTopic,
          journalId, validMillis, subscriber, maxRecords, reserveBytes, null);
    }

    public Storage {
      List.of(new Identity(spaceId), new Identity(runId), new PackageDigest(planFingerprint),
          clusterId, sourceTopic, journalTopic, journalId);
      if (sourceTopic.equals(journalTopic) || sourcePartition < 0 || startOffset < 0 || validMillis < 1
          || Boolean.TRUE.equals(resident) && endOffsetExclusive == null
          || endOffsetExclusive != null && endOffsetExclusive <= startOffset
          || maxRecords < 1 || maxRecords > 32 || reserveBytes < 1048576)
        throw new IllegalArgumentException("INVALID_CHANNEL");
      if (validitySourceKey != null && (!Boolean.TRUE.equals(resident) || subscriber != null
          || !validitySourceKey.matches("[0-9a-f]{64}")))
        throw new IllegalArgumentException("INVALID_VALIDITY_SCOPE");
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

  /** 段号只作幂等键和日志换代依据。起点来自上一收据，仍须与入口持久游标相等。 */
  public record Segment(long number, long from, boolean drain) {}

  public record Start(IdentityProof host, Receipt receipt, Storage storage, List<Writer> writers,
                      List<SamplingActivation.Output> outputs, long until,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Segment segment) {
    public Start(IdentityProof host, Receipt receipt, Storage storage, List<Writer> writers,
                 List<SamplingActivation.Output> outputs, long until) {
      this(host, receipt, storage, writers, outputs, until, null);
    }

    public Start next(Result prior) {
      if (storage.continuous() || segment == null || !digest().equals(prior.request()) || prior.unresolved() < 0
          || prior.nextOffset() < segment.from() || prior.nextOffset() > storage.endOffsetExclusive()
          || segment.drain() && prior.nextOffset() != segment.from())
        throw new IllegalArgumentException("CHANNEL_RECEIPT_MISMATCH");
      return new Start(host, receipt, storage, writers, outputs, until,
          new Segment(Math.incrementExact(segment.number()), prior.nextOffset(), prior.unresolved() != 0));
    }

    /** 代次只标识本次会话。写权仍逐分区、逐交付租约核发。新代只能从已关账的原位置重开。 */
    public Start reopen(Resident stopped) {
      if (!storage.continuous() || !digest().equals(stopped.request()) || stopped.phase() != Phase.STOPPED
          || stopped.generation() != segment.number() || stopped.nextOffset() == null
          || stopped.nextOffset() < segment.from() || stopped.nextOffset() > storage.endOffsetExclusive())
        throw new IllegalArgumentException("CHANNEL_PREFIX_MISMATCH");
      return new Start(host, receipt, storage, writers, outputs, until,
          new Segment(Math.incrementExact(segment.number()), stopped.nextOffset(),
              stopped.nextOffset().equals(storage.endOffsetExclusive())));
    }

    public long deliveryEpoch(Writer writer) {
      return segment == null || writer.deliveryEpoch() == 0 ? writer.deliveryEpoch()
          : Math.addExact(writer.deliveryEpoch(), segment.number() - 1);
    }

    /** 原点和本地归档按首段冻结，不能随段号漂移。 */
    public PackageDigest originDigest() {
      return segment == null ? digest() : new Start(host, receipt, storage, writers, outputs, until,
          new Segment(1, storage.startOffset(), false)).digest();
    }

    public Start {
      List.of(host, receipt, storage);
      if ((segment == null) != (storage.endOffsetExclusive() == null)
          || segment != null && (segment.number() < 1 || segment.from() < storage.startOffset()
              || segment.from() > storage.endOffsetExclusive()
              || segment.from() == storage.endOffsetExclusive() && !segment.drain()
              || segment.number() == 1 && (segment.from() != storage.startOffset() || segment.drain())))
        throw new IllegalArgumentException("INVALID_CHANNEL_SEGMENT");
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
      if (segment != null) return PackageDigest.ofBytes(WorkerPreparationCodec.write(
          List.of("sampling-delivery-v2", digest(), writer, deliveryEpoch(writer))).getBytes(UTF_8));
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
  /** 仅供固定 Worker 与控制端核账。来源位点来自入口原批，责任来自独立交付日志。 */
  public record Settlement(String target, String revision, Boundary scanned, int pending,
                           int inFlight, long confirmed) {}
  public record Seal(PartitionCommit.Boundary ingress, Long lastOffset, List<Settlement> deliveries) {
    public Seal { deliveries = List.copyOf(deliveries); }
  }
  public record ResidentReceipt(Resident view, Seal seal,
      @JsonInclude(JsonInclude.Include.NON_NULL) SamplingValidity.Report validity) {
    public ResidentReceipt(Resident view, Seal seal) { this(view, seal, null); }
  }

  public enum Phase { STARTING, READY, DRAINING, COMPLETED, STOPPING, STOPPED, FAILED }
  public enum Action { START, READ, QUIESCE, REOPEN, VALIDITY }
  public record Destination(String target, String revision, int backlog, long bytes, int inFlight,
                            int active, int unknown, long confirmed, long oldestMillis, boolean blocked) {}
  /** 只投影独立订阅已持久接管的切点和观察状态，原文、写权和业务值不出 Worker。 */
  public record Point(long position, String initial, String state, String sampleTime, long observed) {}
  public record Resident(PackageDigest request, long generation, Phase phase, Long readyAt, long observed,
                         Long nextOffset, long emptyPolls, List<Stage> stages,
                         List<Destination> targets, Point point) {
    public Resident {
      Objects.requireNonNull(request);
      Objects.requireNonNull(phase);
      stages = List.copyOf(stages);
      targets = List.copyOf(targets);
      if (generation <= 0 || emptyPolls < 0 || stages.stream().anyMatch(s -> s.evidence() != null))
        throw new IllegalArgumentException("CHANNEL_RECEIPT_MISMATCH");
    }
  }
  public record Result(PackageDigest request, long nextOffset, List<Stage> stages, List<Effect> effects,
                       Long subscribed, List<String> values, int unresolved, long started, long observed,
                       List<Lane> lanes) {
    public Result summary() {
      return new Result(request, nextOffset, stages.stream().map(s -> new Stage(s.head(), s.next(), null)).toList(),
          effects, subscribed, values, unresolved, started, observed, List.of());
    }
  }
}
