package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 同一表底原批派生两条独立报告链。进度与两个截止均由控制端逐点核验，禁止以墙钟或另一分支代替。 */
public final class MeterChannel {
  private MeterChannel() {}

  public record Reserve(IdentityProof host, Command command, Identity version, CodecRef format,
                        PackageDigest fingerprint, PackageDigest partitionDigest, String partitionPayload,
                        Map<String, SamplingAdmission.Receipt> proofs, AssetBindingSnapshot.SnapshotRef ref,
                        String snapshot, OperatorPlanAdmission.Target target, SamplingAdmission.Capacity capacity) {
    public Reserve {
      List.of(host, command, version, format, fingerprint, partitionDigest, partitionPayload, ref, snapshot,
          target, capacity);
      proofs = Map.copyOf(proofs);
      // 线上的 Target 不传 Identity 键对象，进度由本协议的固定规则绑定。
      if (!target.progress().isEmpty() || !target.reliableCutoff().isEmpty())
        throw new IllegalArgumentException("UNEXPECTED_CLOCK_POLICY");
    }

    public AssetBindingSnapshot assets() {
      var scope = new AssetBindingSnapshot.ReadScope(new Identity(command.spaceId()), Set.of(ref.groupId()));
      if (!(new AssetBindingSnapshotJsonCodec().readAny(snapshot, ref, scope) instanceof AssetBindingSnapshot single))
        throw new IllegalArgumentException("METER_SOURCE_MISMATCH");
      return single;
    }

    public OperatorPlanAdmission.Compiled compile(Set<String> capabilities) {
      if (!target.capabilities().equals(capabilities))
        throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");
      var result = new MeterAdmission(proofs).compile(command.plan(), assets(), profile(target), capacity);
      if (!result.fingerprint().equals(fingerprint) || !result.partitions().digest().equals(partitionDigest)
          || !result.partitions().payload().equals(partitionPayload))
        throw new IllegalArgumentException("GRAPH_ADMISSION_MISMATCH");
      return result;
    }
  }

  /** 计划只声明所需进度类型，预留阶段不生成任何进度。 */
  public static OperatorPlanAdmission.Target profile(OperatorPlanAdmission.Target profile) {
    var required = new HashMap<Identity, RuntimeWindow.ProgressSource>();
    required.put(new Identity("delta"), RuntimeWindow.ProgressSource.VERIFIED_MARKER);
    return new OperatorPlanAdmission.Target(profile.capabilities(), profile.formats(), profile.resourceClasses(),
        required, Set.of(new Identity("shift"), new Identity("day")), profile.atomicRecovery());
  }

  /** 证明须来自独立授权来源并通过控制回调，不能由原报、空轮询、时间流逝或其他设备补齐。 */
  public record Mark(String member, String device, int partition, long nextOffset, long throughMillis,
                     String issuer, String proofId) {
    public Mark {
      List.of(new Identity(member), new Identity(device), new Identity(issuer), new Identity(proofId));
      if (partition < 0 || nextOffset < 0 || throughMillis < 0) throw new IllegalArgumentException("INVALID_MARKER");
    }
  }

  /** nextOffset 为已接管来源右端。截止只封闭本支，不替代差值覆盖证明和每条派生原件的首次接管时间。 */
  public record Cutoff(String stage, String member, long nextOffset, long throughMillis,
                       long plannedMillis, String issuer, String proofId) {
    public Cutoff {
      List.of(new Identity(member), new Identity(issuer), new Identity(proofId));
      if (!Set.of("shift", "day").contains(stage) || nextOffset < 0 || plannedMillis < throughMillis)
        throw new IllegalArgumentException("INVALID_METER_CUTOFF");
    }
  }

  public record Start(IdentityProof host, Receipt receipt, SamplingChannel.Storage storage,
                      List<SamplingChannel.Writer> writers, long until, String sourceTopicId,
                      long nextOffset, List<Mark> marks, List<Cutoff> cutoffs) {
    public Start {
      writers = List.copyOf(writers);
      marks = List.copyOf(marks);
      cutoffs = List.copyOf(cutoffs);
      if (!host.workerId().equals(receipt.workerId()) || !host.sessionId().equals(receipt.sessionId())
          || !storage.runId().equals(receipt.runId()) || sourceTopicId.isBlank()
          || storage.subscriber() != null || writers.size() != MeterPlan.IDS.size() || marks.isEmpty()
          || nextOffset <= storage.startOffset() || nextOffset - storage.startOffset() > storage.maxRecords())
        throw new IllegalArgumentException("INVALID_METER_CHANNEL");
      var proofs = new HashSet<String>();
      var clocks = new HashMap<String, Long>();
      long previous = storage.startOffset();
      for (var mark : marks) {
        if (mark.partition() != storage.sourcePartition() || mark.nextOffset() < previous
            || mark.nextOffset() > nextOffset || !proofs.add(mark.proofId())
            || mark.throughMillis() <= clocks.getOrDefault(mark.member(), -1L))
          throw new IllegalArgumentException("INVALID_MARKER");
        previous = mark.nextOffset();
        clocks.put(mark.member(), mark.throughMillis());
      }
      var ends = new HashMap<List<String>, Long>();
      previous = storage.startOffset();
      for (var cutoff : cutoffs) {
        var key = List.of(cutoff.stage(), cutoff.member());
        if (!proofs.add(cutoff.proofId()) || !clocks.containsKey(cutoff.member())
            || cutoff.nextOffset() < previous || cutoff.nextOffset() > nextOffset
            || cutoff.throughMillis() <= ends.getOrDefault(key, -1L))
          throw new IllegalArgumentException("INVALID_METER_CUTOFF");
        previous = cutoff.nextOffset();
        ends.put(key, cutoff.throughMillis());
      }
      if (ends.size() != clocks.size() * 2) throw new IllegalArgumentException("METER_CUTOFF_REQUIRED");
    }

    public void requireSource(AssetBindingSnapshot snapshot) {
      MeterSource.requireSource(snapshot);
      var ref = snapshot.stream().ref();
      if (!ref.spaceId().value().equals(storage.spaceId()) || !ref.sourceInstanceId().value().equals(
          "kafka." + storage.clusterId() + "." + sourceTopicId))
        throw new SecurityException("METER_SOURCE_MISMATCH");
      var members = new HashSet<>(snapshot.members());
      for (var mark : marks) {
        var member = new Identity(mark.member());
        var binding = snapshot.bindings().get(member);
        if (binding == null || !binding.deviceId().value().equals(mark.device()))
          throw new SecurityException("MARKER_DEVICE_MISMATCH");
        members.remove(member);
      }
      if (!members.isEmpty()) throw new SecurityException("TRUSTED_PROGRESS_REQUIRED");
    }

    public PackageDigest digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(UTF_8));
    }
  }

  /** 空队列没有首次接管时间。未结计数只能来自末帧保管的派生原件，不能从统计结果反推。 */
  public record Queue(String stage, String member, long entries, Long firstTakenAtMillis,
                      Long earliestTakeover, Long latestTakeover, Long lastSealed) {
    /** 兼容只提供未结信息的原件。旧回执无完整接管时刻，禁止计为按时结算。 */
    public Queue(String stage, String member, long entries, Long firstTakenAtMillis) {
      this(stage, member, entries, firstTakenAtMillis, null, null, null);
    }

    public Queue {
      new Identity(member);
      if (!Set.of("shift", "day").contains(stage) || entries < 0 || (entries == 0) != (firstTakenAtMillis == null)
          || (earliestTakeover == null) != (latestTakeover == null)
          || earliestTakeover != null && (earliestTakeover > latestTakeover || firstTakenAtMillis != null
              && (firstTakenAtMillis < earliestTakeover || firstTakenAtMillis > latestTakeover)))
        throw new IllegalArgumentException("METER_QUEUE_MISMATCH");
    }
  }

  /** 原区间、班报与日报各自保留提交顺序。不得将唯一未分配或逾期量重复加到统计量。 */
  public record Result(PackageDigest request, long nextOffset, List<SamplingChannel.Stage> stages,
                       List<SamplingChannel.Lane> lanes, List<String> intervals,
                       List<String> shifts, List<String> days, List<Queue> pending,
                       long late, long started, long observed) {}
}
