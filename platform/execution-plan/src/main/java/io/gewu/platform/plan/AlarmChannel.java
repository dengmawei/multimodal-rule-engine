package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 严格事件进度与及时截止分开签发。只有已核验的上游提交能产生告警映射的来源字段。 */
public final class AlarmChannel {
  private AlarmChannel() {}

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
        throw new IllegalArgumentException("ALARM_SOURCE_MISMATCH");
      return single;
    }

    public OperatorPlanAdmission.Compiled compile(Set<String> capabilities) {
      if (!target.capabilities().equals(capabilities))
        throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");
      var result = new AlarmAdmission(proofs).compile(command.plan(), assets(), strict(target), capacity);
      if (!result.fingerprint().equals(fingerprint) || !result.partitions().digest().equals(partitionDigest)
          || !result.partitions().payload().equals(partitionPayload))
        throw new IllegalArgumentException("GRAPH_ADMISSION_MISMATCH");
      return result;
    }
  }

  /** 计划只声明所需进度类型，预留阶段不生成任何进度。 */
  public static OperatorPlanAdmission.Target strict(OperatorPlanAdmission.Target profile) {
    var required = new HashMap<Identity, RuntimeWindow.ProgressSource>();
    AlarmPlan.IDS.forEach(id -> required.put(new Identity(id), RuntimeWindow.ProgressSource.VERIFIED_MARKER));
    return new OperatorPlanAdmission.Target(profile.capabilities(), profile.formats(), profile.resourceClasses(),
        required, Set.of(), profile.atomicRecovery());
  }

  /** 证明须来自独立授权来源并通过控制回调，不能由原报、空轮询、时间流逝或其他设备补齐。 */
  public record Mark(String member, String device, int partition, long nextOffset, long throughMillis,
                     String issuer, String proofId) {
    public Mark {
      List.of(new Identity(member), new Identity(device), new Identity(issuer), new Identity(proofId));
      if (partition < 0 || nextOffset < 0 || throughMillis < 0) throw new IllegalArgumentException("INVALID_MARKER");
    }
  }

  /** 固定命令、机组、图修订和经目录审批的单个回执端点。地址和凭据不进入签发消息。 */
  public record Delivery(String requestId, String graphId, String graphRevision, Identity groupId,
                         ExecutionPlan.HttpReceipt target, PackageDigest endpointDigest) {
    public Delivery {
      List.of(new Identity(requestId), new Identity(graphId), new Revision(graphRevision), groupId, target,
          endpointDigest);
    }
  }

  public record Start(IdentityProof host, Receipt receipt, SamplingChannel.Storage storage,
                      List<SamplingChannel.Writer> writers, long until, String sourceTopicId,
                      long nextOffset, List<Mark> marks,
                      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                      Delivery delivery,
                      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                      Long continueAt) {
    public Start(IdentityProof host, Receipt receipt, SamplingChannel.Storage storage,
                 List<SamplingChannel.Writer> writers, long until, String sourceTopicId,
                 long nextOffset, List<Mark> marks, Delivery delivery) {
      this(host, receipt, storage, writers, until, sourceTopicId, nextOffset, marks, delivery, null);
    }

    public Start(IdentityProof host, Receipt receipt, SamplingChannel.Storage storage,
                 List<SamplingChannel.Writer> writers, long until, String sourceTopicId,
                 long nextOffset, List<Mark> marks) {
      this(host, receipt, storage, writers, until, sourceTopicId, nextOffset, marks, null);
    }

    public Start {
      writers = List.copyOf(writers);
      marks = List.copyOf(marks);
      if (!host.workerId().equals(receipt.workerId()) || !host.sessionId().equals(receipt.sessionId())
          || !storage.runId().equals(receipt.runId()) || sourceTopicId.isBlank()
          || storage.subscriber() != null || writers.size() != AlarmPlan.IDS.size() || marks.isEmpty()
          || !EventChannel.approvedRange(storage, continueAt, nextOffset))
        throw new IllegalArgumentException("INVALID_ALARM_CHANNEL");
      for (int index = 0; index < writers.size(); index++) {
        var writer = writers.get(index);
        if (delivery == null) {
          if (writer.deliveryEpoch() != 0) throw new SecurityException("ALARM_DELIVERY_DENIED");
          continue;
        }
        var part = writer.origin().partition();
        var origin = writers.get(0).origin().partition();
        if (writer.index() != index || writer.permit() == null || writer.epoch() <= 0 || writer.origin().commitSeq() != 0
            || !part.spaceId().value().equals(storage.spaceId()) || !part.runScope().equals(origin.runScope())
            || !part.version().equals(origin.version()) || !part.partitionId().value().equals("p0")
            || !part.stageId().value().equals(AlarmPlan.IDS.get(index))
            || (index == 2 ? writer.deliveryEpoch() <= 0 : writer.deliveryEpoch() != 0))
          throw new SecurityException("ALARM_DELIVERY_DENIED");
      }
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
    }

    public void requireSource(AssetBindingSnapshot snapshot) {
      GroupTemperatureSnapshot.requireSource(snapshot);
      var ref = snapshot.stream().ref();
      if (!ref.spaceId().value().equals(storage.spaceId()) || !ref.sourceInstanceId().value().equals(
          "kafka." + storage.clusterId() + "." + sourceTopicId))
        throw new SecurityException("ALARM_SOURCE_MISMATCH");
      var members = new HashSet<>(snapshot.members());
      var boundary = new HashSet<>(members);
      for (var mark : marks) {
        var member = new Identity(mark.member());
        var binding = snapshot.bindings().get(member);
        if (binding == null || !binding.deviceId().value().equals(mark.device()))
          throw new SecurityException("MARKER_DEVICE_MISMATCH");
        if (continueAt != null && mark.nextOffset() == continueAt) boundary.remove(member);
        if (delivery == null && continueAt == null || mark.nextOffset() == nextOffset) members.remove(member);
      }
      // 分段只承认全部设备在交接位置和末端的原证明，时间前沿仍由各设备独立决定。
      if (!members.isEmpty() || continueAt != null && !boundary.isEmpty()) throw new SecurityException("TRUSTED_PROGRESS_REQUIRED");
    }

    public PackageDigest digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(UTF_8));
    }

    /** 按原包预留逐项核对命令、目标与快照，旧图不能借新审批取得交付权。 */
    public void requirePlan(Command command, AssetBindingSnapshot snapshot) {
      receipt.require(command);
      var plan = command.plan();
      if (!AlarmPlan.uses(plan) || !command.spaceId().equals(storage.spaceId())
          || !plan.planFingerprint().value().equals(storage.planFingerprint())
          || !plan.nodes().get(0).connector().descriptorDigest().equals(snapshot.ref().contentDigest())
          || !Objects.equals(plan.alarmDelivery(), delivery == null ? null : delivery.target())
          || delivery != null && (!command.graphId().equals(delivery.graphId())
              || !command.graphRevision().equals(delivery.graphRevision())
              || !command.runScope().equals(deliveryWriter().origin().partition().runScope().value())
              || !snapshot.ref().groupId().equals(delivery.groupId())
              || !Receipt.OPERATORS_PREPARED.equals(receipt.state())))
        throw new SecurityException("ALARM_DELIVERY_DENIED");
      requireSource(snapshot);
    }

    public SamplingChannel.Writer deliveryWriter() {
      if (delivery == null) throw new SecurityException("ALARM_DELIVERY_DENIED");
      return writers.get(2);
    }

    /** 按原交接序号逐笔绑定同批正文。信封键留给 mapping，payloadRef 单独标识载荷中的业务事件。 */
    public void requireTargets(RuntimeCommit frame) {
      var partition = frame.predecessor().partition();
      boolean publish = delivery != null && partition.equals(deliveryWriter().origin().partition());
      int ordinal = 0;
      var events = new HashSet<Identity>();
      for (int i = 0; i < frame.calculations().size(); i++) {
        var calculation = frame.calculations().get(i);
        for (var row : calculation.results()) {
          if (!publish) {
            if (!row.targets().isEmpty()) throw new SecurityException("ALARM_DELIVERY_DENIED");
            continue;
          }
          if (!row.nodeId().equals(partition.stageId()) || !row.portId().value().equals("out")
              || !row.revision().value().equals("1") || row.targets().size() != 1
              || !calculation.key().equals(new RuntimeCommit.BusinessKey(new Identity("groups"), delivery.groupId()))
              || ordinal >= frame.handoffs().size()) throw new SecurityException("ALARM_DELIVERY_DENIED");
          var target = row.targets().get(0);
          var route = frame.handoffs().get(ordinal++);
          if (!delivery.target().targetId().equals(target.targetId())
              || !delivery.target().bindingRevision().equals(target.bindingVersion())
              || !events.add(target.payloadRef()) || !target.payloadRef().value().matches("sha256:[0-9a-f]{64}")
              || route.calculationIndex() != i || !route.destinationStage().value().equals("mapping")
              || !route.destinationPartition().equals(partition.partitionId())
              || !route.destinationKey().equals(calculation.key()) || !route.payloadDigest().equals(target.payloadDigest()))
            throw new SecurityException("ALARM_DELIVERY_DENIED");
        }
      }
      if (publish && ordinal != frame.handoffs().size()) throw new SecurityException("ALARM_DELIVERY_DENIED");
    }
  }

  /** mapping.in 必须读取交接摘要对应的原始事件字节。调用者从原分区日志查证，不接收外部 Lookup。 */
  public static EventRecord mapping(Reserve request, Partition destination, RuntimeCommit frame, Lookup committed,
                                    int ordinal, byte[] payload) {
    var plan = request.command().plan();
    AlarmPlan.verify(plan);
    var transfer = new RuntimeJsonCodec().transfer(frame, committed, ordinal);
    var origin = transfer.upstream().partition();
    var edge = plan.exchanges().get(2);
    var group = new BusinessKey(new Identity("groups"), request.ref().groupId());
    if (!origin.spaceId().equals(request.ref().spaceId()) || !origin.version().equals(request.version())
        || !origin.runScope().value().equals(request.command().runScope())
        || !origin.stageId().equals(edge.fromStage()) || !origin.partitionId().value().equals("p0")
        || !destination.equals(new Partition(origin.spaceId(), origin.runScope(), origin.version(),
            edge.toStage(), origin.partitionId()))
        || !transfer.route().destinationStage().equals(destination.stageId())
        || !transfer.route().destinationPartition().equals(destination.partitionId())
        || !group.equals(transfer.originalKey()) || !group.equals(transfer.route().destinationKey())
        || !PackageDigest.ofBytes(payload).equals(transfer.route().payloadDigest()))
      throw new SecurityException("ALARM_TRANSFER_MISMATCH");

    var events = new EventRecordJsonCodec();
    var event = events.decode(new String(payload, UTF_8));
    events.requireContract(event, edge.edge().contract());
    var owner = edge.edge().from();
    var calculation = frame.calculations().get(transfer.route().calculationIndex());
    if (!Arrays.equals(payload, events.encode(event).getBytes(UTF_8))
        || !(event.change() instanceof RecordChange.Append)
        || !new PublicValue.TextValue(origin.runScope().value()).equals(event.payload().values().get("runScope"))
        || !new PublicValue.TextValue(group.value().value()).equals(event.entityKey())
        || calculation.results().stream().filter(result -> result.nodeId().equals(owner.nodeId())
            && result.portId().equals(owner.portId()) && result.resultKey().equals(event.eventId())
            && event.eventTime().instant().toEpochMilli() == result.effectiveAtMillis()).count() != 1)
      throw new SecurityException("ALARM_OUTPUT_MISMATCH");
    return new EventRecord(event.eventId(), event.value(),
        Map.of("sourceNodeId", owner.nodeId(), "sourcePortId", owner.portId()));
  }

  public record Result(PackageDigest request, long nextOffset, List<SamplingChannel.Stage> stages,
                       List<SamplingChannel.Lane> lanes, List<String> alarms, List<String> values, long late,
                       long started, long observed) {}
}
