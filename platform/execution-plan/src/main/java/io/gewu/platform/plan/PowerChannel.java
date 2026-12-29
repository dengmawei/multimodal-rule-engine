package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;

/** 正式功率图的预留与派发。预留只核原图，逐设备证明和两阶段写权仅在控制签发后生效。 */
public final class PowerChannel {
  private PowerChannel() {}

  public static Compiled compile(ExecutionPlan plan, BindingSnapshot snapshot,
                                 Map<String, SamplingAdmission.Receipt> receipts,
                                 Target target, SamplingAdmission.Capacity capacity) {
    if (!target.progress().isEmpty() || !target.reliableCutoff().isEmpty())
      throw new IllegalArgumentException("UNEXPECTED_CLOCK_POLICY");
    if (capacity.partitions() != 1 || !receipts.keySet().equals(Set.copyOf(PowerPlan.IDS)))
      throw new IllegalArgumentException("POWER_ADMISSION_MISMATCH");

    var source = PowerSource.restore(plan, snapshot);
    var proofs = new HashMap<Identity, Proof>();
    receipts.forEach((key, receipt) -> proofs.put(new Identity(key), receipt.proof()));
    var strict = new Target(target.capabilities(), target.formats(), target.resourceClasses(),
        Map.of(PowerPlan.INTEGRAL, RuntimeWindow.ProgressSource.VERIFIED_MARKER), Set.of(), target.atomicRecovery());
    return PowerPlan.compile(plan, source, proofs, strict, capacity);
  }

  /** 独立功率通道的完整授权范围。原采样通道的限额不变，整段前缀必须能由本次特批额度覆盖。 */
  public record Route(String spaceId, String operationId, String planFingerprint, String snapshotDigest,
                      String clusterId, String sourceTopic, String sourceTopicId, int sourcePartition,
                      long startOffset, long nextOffset, String journalTopic, String journalId,
                      long validMillis, int maxRecords, long reserveBytes) {
    public Route {
      List.of(new Identity(spaceId), new Identity(operationId), new PackageDigest(planFingerprint),
          new PackageDigest(snapshotDigest), clusterId, sourceTopic, sourceTopicId, journalTopic, journalId);
      if (clusterId.isBlank() || sourceTopic.isBlank() || sourceTopicId.isBlank() || journalTopic.isBlank()
          || journalId.isBlank() || sourceTopic.equals(journalTopic) || sourceTopicId.equals(journalId)
          || sourcePartition < 0 || startOffset < 0 || nextOffset <= startOffset || validMillis <= 0
          || maxRecords < 1 || maxRecords > 64 || nextOffset - startOffset > maxRecords || reserveBytes < 1048576)
        throw new IllegalArgumentException("INVALID_POWER_CHANNEL");
    }
  }

  public record Mark(String member, String device, int partition, long nextOffset, long throughMillis,
                     String issuer, String proofId) {
    public Mark {
      List.of(new Identity(member), new Identity(device), new Identity(issuer), new Identity(proofId));
      if (partition < 0 || nextOffset < 0 || throughMillis < 0) throw new IllegalArgumentException("INVALID_MARKER");
    }
  }

  /** 独立的交付授权同时限定原图修订、目录快照及实际连接器端点，不携带网络地址。 */
  public record Delivery(String graphId, String graphRevision, ExecutionPlan.HttpReceipt target,
                         PackageDigest endpointDigest) {
    public Delivery { List.of(new Identity(graphId), new Revision(graphRevision), target, endpointDigest); }

    public RuntimeCommit.Target payload(Identity event, byte[] content) {
      return new RuntimeCommit.Target(target.targetId(), target.bindingRevision(), event, PackageDigest.ofBytes(content));
    }
  }

  /** 由控制端在 START 原号下冻结。进度来自各设备已核权的来源证明，读数时间不能代替证明。 */
  public record Start(IdentityProof host, Receipt receipt, String requestId, Route route,
                      List<SamplingChannel.Writer> writers, List<Mark> marks, long until,
                      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                      Delivery delivery) {
    public Start(IdentityProof host, Receipt receipt, String requestId, Route route,
                 List<SamplingChannel.Writer> writers, List<Mark> marks, long until) {
      this(host, receipt, requestId, route, writers, marks, until, null);
    }

    public Start {
      new Identity(requestId);
      writers = List.copyOf(writers);
      marks = List.copyOf(marks);
      if (!host.workerId().equals(receipt.workerId()) || !host.sessionId().equals(receipt.sessionId())
          || writers.size() != PowerPlan.IDS.size() || marks.isEmpty() || marks.size() > 128 || until <= 0)
        throw new IllegalArgumentException("INVALID_POWER_CHANNEL");
      if (writers.get(0).deliveryEpoch() != 0 || (delivery == null
          ? writers.get(1).deliveryEpoch() != 0 : writers.get(1).deliveryEpoch() <= 0))
        throw new SecurityException("POWER_DELIVERY_DENIED");
      var ids = new HashSet<String>();
      var progress = new HashMap<String, Long>();
      long previous = route.startOffset();
      for (var mark : marks) {
        if (mark.partition() != route.sourcePartition() || mark.nextOffset() <= route.startOffset()
            || mark.nextOffset() < previous || mark.nextOffset() > route.nextOffset() || !ids.add(mark.proofId())
            || mark.throughMillis() <= progress.getOrDefault(mark.member(), -1L))
          throw new IllegalArgumentException("INVALID_MARKER");
        previous = mark.nextOffset();
        progress.put(mark.member(), mark.throughMillis());
      }
    }

    public PowerSource requireSource(Command command, MultiRoleSnapshot snapshot) {
      receipt.require(command);
      var plan = command.plan();
      if (!Objects.equals(PowerPlan.receipt(plan), delivery == null ? null : delivery.target())
          || delivery != null && (!command.graphId().equals(delivery.graphId())
              || !command.graphRevision().equals(delivery.graphRevision())))
        throw new SecurityException("POWER_DELIVERY_DENIED");
      var source = PowerSource.restore(plan, snapshot);
      var ref = source.stream().ref();
      if (!command.spaceId().equals(route.spaceId()) || !route.operationId().equals(command.runScope())
          || !plan.planFingerprint().value().equals(route.planFingerprint())
          || !ref.spaceId().value().equals(route.spaceId())
          || !snapshot.ref().contentDigest().value().equals(route.snapshotDigest())
          || !ref.sourceInstanceId().value().equals("kafka." + route.clusterId() + "." + route.sourceTopicId()))
        throw new SecurityException("POWER_SOURCE_MISMATCH");
      var pending = new HashSet<>(snapshot.content().members().keySet());
      for (var mark : marks) {
        var member = new Identity(mark.member());
        var bindings = snapshot.content().bindings().get(member);
        if (bindings == null || !bindings.get(new Identity("power")).point().deviceId().value().equals(mark.device()))
          throw new SecurityException("MARKER_DEVICE_MISMATCH");
        if (mark.nextOffset() == route.nextOffset()) pending.remove(member);
      }
      if (!pending.isEmpty()) throw new SecurityException("TRUSTED_PROGRESS_REQUIRED");
      var ttl = (PublicValue.DecimalValue) plan.nodes().get(1).resolved().canonicalConfig().value()
          .values().get("validForMillis");
      if (route.validMillis() != ttl.value().longValueExact()) throw new SecurityException("POWER_VALIDITY_MISMATCH");
      return source;
    }

    public PackageDigest digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 来源无写权，积分每笔只能绑定原图的单一目标，原件引用必须指向同一事件。 */
    public void requireTargets(RuntimeCommit frame) {
      boolean publish = delivery != null && frame.predecessor().partition().equals(writers.get(1).origin().partition());
      for (var calculation : frame.calculations()) for (var result : calculation.results()) {
        if (!publish) {
          if (!result.targets().isEmpty()) throw new SecurityException("POWER_DELIVERY_DENIED");
          continue;
        }
        if (!PowerPlan.INTEGRAL.equals(result.nodeId()) || !"out".equals(result.portId().value())
            || result.targets().size() != 1) throw new SecurityException("POWER_DELIVERY_DENIED");
        var target = result.targets().get(0);
        if (!delivery.target().targetId().equals(target.targetId())
            || !delivery.target().bindingRevision().equals(target.bindingVersion())
            || !result.resultKey().equals(target.payloadRef())) throw new SecurityException("POWER_DELIVERY_DENIED");
      }
    }
  }

  /** 仅供控制端逐笔核销。每个效果均携带原计算帧，未领取的责任没有尝试。 */
  public record Settlement(String frame, String attempt) {}

  /** 计算原件和独立交付证据分列。审计计划始终没有交付证据。 */
  public record Result(PackageDigest request, long nextOffset, List<SamplingChannel.Stage> stages,
                       List<SamplingChannel.Lane> lanes, List<String> values, long late,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                       List<Settlement> settlements) {
    public Result(PackageDigest request, long nextOffset, List<SamplingChannel.Stage> stages,
                  List<SamplingChannel.Lane> lanes, List<String> values, long late) {
      this(request, nextOffset, stages, lanes, values, late, List.of());
    }

    public Result {
      settlements = settlements == null ? List.of() : List.copyOf(settlements);
      stages = List.copyOf(stages);
      lanes = List.copyOf(lanes);
      values = List.copyOf(values);
    }
  }

  public record Reserve(IdentityProof host, Command command, Identity version, CodecRef format,
                        PackageDigest fingerprint, PackageDigest partitionDigest, String partitionPayload,
                        Map<String, SamplingAdmission.Receipt> proofs, AssetBindingSnapshot.SnapshotRef ref,
                        String snapshot, Target target, SamplingAdmission.Capacity capacity) {
    public Reserve {
      List.of(host, command, version, format, fingerprint, partitionDigest, partitionPayload, ref, snapshot,
          target, capacity);
      proofs = Map.copyOf(proofs);
      if (!host.workerId().equals(command.workerId()) || !host.sessionId().equals(command.sessionId())
          || !host.sdkDigest().equals(format.packageDigest().value())
          || !version.value().equals("V" + command.graphRevision())
          || command.selectedStageId() != null || command.recoveryPoint() != null)
        throw new IllegalArgumentException("POWER_RESERVATION_MISMATCH");
    }

    public MultiRoleSnapshot assets() {
      var scope = new AssetBindingSnapshot.ReadScope(new Identity(command.spaceId()), Set.of(ref.groupId()));
      if (!(new AssetBindingSnapshotJsonCodec().readAny(snapshot, ref, scope) instanceof MultiRoleSnapshot roles))
        throw new IllegalArgumentException("POWER_SOURCE_MISMATCH");
      return roles;
    }

    public Compiled compile(Set<String> capabilities) {
      if (!target.capabilities().equals(capabilities))
        throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");

      var result = PowerChannel.compile(command.plan(), assets(), proofs, target, capacity);
      if (!result.fingerprint().equals(fingerprint) || !result.partitions().digest().equals(partitionDigest)
          || !result.partitions().payload().equals(partitionPayload))
        throw new IllegalArgumentException("GRAPH_ADMISSION_MISMATCH");
      return result;
    }
  }
}
