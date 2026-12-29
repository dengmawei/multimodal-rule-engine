package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.worker.commit.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 一个原分区只服务一个定义、机组和目标。已提交索引直接使用 EventPartition 的已核原帧，
 * 保留期与计算前缀相同。候选只在本批存在，提交未知、回滚或重开都不能提前占用业务身份。
 */
final class AlarmEventIndex {
  private record Entry(Identity envelope, Identity sample, Identity trigger, Target target) {}
  record Pending(AlarmBatch.Output output, Target target) {}
  private final Partition part;
  private final Identity group;
  private final ResolvedNode node;
  private final ExecutionPlan.HttpReceipt receipt;
  private final RuntimeArchive archive;

  AlarmEventIndex(Partition part, Identity group, ResolvedNode node, ExecutionPlan.HttpReceipt receipt,
                  RuntimeArchive archive) {
    if (!part.stageId().equals(node.nodeId()) || !"sustained-alarm".equals(part.stageId().value())
        || !"p0".equals(part.partitionId().value())
        || !AlarmPlan.deliveryContract().equals(node.outputContracts().get("out")))
      throw new SecurityException("ALARM_DELIVERY_DENIED");
    this.part = part;
    this.group = group;
    this.node = node;
    this.receipt = receipt;
    this.archive = archive;
  }

  private Target target(EventRecord event) {
    EventPartition.EVENTS.requireContract(event, node.outputContracts().get("out"));
    var fields = event.payload().values();
    var config = node.canonicalConfig().value().values();
    if (!event.trace().isEmpty() || !(event.change() instanceof RecordChange.Append)
        || !event.quality().flags().equals(Set.of("DERIVED"))
        || !new TextValue(group.value()).equals(event.entityKey())
        || !new TextValue(part.runScope().value()).equals(fields.get("runScope"))
        || !event.eventTime().equals(fields.get("effectiveTime"))
        || !(fields.get("eventId") instanceof TextValue id) || !id.value().matches("sha256:[0-9a-f]{64}")
        || !(fields.get("episodeId") instanceof TextValue episode) || !episode.value().matches("sha256:[0-9a-f]{64}"))
      throw new SecurityException("ALARM_OUTPUT_MISMATCH");
    for (var name : List.of("definitionId", "definitionVersion", "ruleVersion"))
      if (!fields.get(name).equals(config.get(name))) throw new SecurityException("ALARM_OUTPUT_MISMATCH");
    return new Target(receipt.targetId(), receipt.bindingRevision(), new Identity(id.value()),
        PackageDigest.ofBytes(EventPartition.EVENTS.encode(event).getBytes(UTF_8)));
  }

  EventRecord read(Target expected) {
    var event = EventPartition.EVENTS.decode(new String(archive.read(expected.payloadDigest()), UTF_8));
    if (!expected.equals(target(event))) throw new IllegalStateException("ALARM_EVENT_CONFLICT");
    return event;
  }

  /** 同一业务号与信封双向唯一。相同的原输出只计一次，换信封、换触发或异文必须拒绝整批。 */
  List<Pending> select(List<RuntimeCommit> history, List<AlarmBatch.Output> outputs) {
    if (outputs.size() > 1024) throw new IllegalStateException("EVENT_STATE_LIMIT");
    if (outputs.isEmpty()) return List.of();
    var candidates = new LinkedHashMap<Identity, Pending>();
    var envelopes = new HashMap<Identity, Identity>();
    for (var output : outputs) {
      var target = target(output.event());
      var item = new Pending(output, target);
      var previous = candidates.putIfAbsent(target.payloadRef(), item);
      var envelope = envelopes.putIfAbsent(output.event().eventId(), target.payloadRef());
      if (previous != null && !previous.equals(item) || envelope != null && !envelope.equals(target.payloadRef()))
        throw new IllegalStateException("ALARM_EVENT_CONFLICT");
    }

    Target last = null;
    for (var frame : history) {
      for (var calc : frame.calculations()) {
        for (var row : calc.results()) {
          last = row.targets().get(0);
          var prior = candidates.get(last.payloadRef());
          if (prior == null && !envelopes.containsKey(row.resultKey())) continue;
          if (prior == null || !new Entry(row.resultKey(), calc.sampleGroupId(), calc.triggerId(), last).equals(
              new Entry(prior.output().event().eventId(), prior.output().sample(), prior.output().trigger(), prior.target())))
            throw new IllegalStateException("ALARM_EVENT_CONFLICT");
          read(last);
          candidates.remove(last.payloadRef());
        }
      }
    }

    // 同一对象一次只有一个未闭合事件。恢复必须引用原触发，不能把未知回执当成未触发。
    var prior = last == null ? null : read(last).payload().values();
    for (var candidate : candidates.values()) {
      var fields = candidate.output().event().payload().values();
      boolean active = prior != null && new TextValue("TRIGGERED").equals(prior.get("transition"));
      if (!new TextValue(active ? "RECOVERED" : "TRIGGERED").equals(fields.get("transition"))
          || active && (!prior.get("episodeId").equals(fields.get("episodeId"))
              || !prior.get("triggeredAt").equals(fields.get("triggeredAt"))))
        throw new IllegalStateException("ALARM_EPISODE_CONFLICT");
      prior = fields;
    }
    return List.copyOf(candidates.values());
  }

  /** 原交接、计算结果、状态镜像及责任须逐项同文同序。旧审计前缀不能补发。 */
  void verify(List<RuntimeCommit> history, RuntimeCommit frame, List<String> image) {
    var outputs = new ArrayList<AlarmBatch.Output>();
    var key = new BusinessKey(new Identity("groups"), group);
    if (!frame.predecessor().partition().equals(part) || frame.commitSeq() != history.size() + 1L
        || image.size() != frame.handoffs().size()) throw new IllegalStateException("ALARM_PREFIX_MISMATCH");
    for (int i = 0; i < frame.calculations().size(); i++) {
      var calc = frame.calculations().get(i);
      if (!calc.key().equals(key)) throw new SecurityException("ALARM_DELIVERY_DENIED");
      for (var row : calc.results()) {
        int ordinal = outputs.size();
        if (ordinal >= image.size() || row.targets().size() != 1 || !"1".equals(row.revision().value())
            || !row.nodeId().equals(part.stageId()) || !"out".equals(row.portId().value()))
          throw new IllegalStateException("ALARM_PREFIX_MISMATCH");
        var route = frame.handoffs().get(ordinal);
        var target = row.targets().get(0);
        var event = read(target);
        if (!row.resultKey().equals(event.eventId()) || route.calculationIndex() != i
            || !route.destinationStage().value().equals("mapping") || !route.destinationKey().equals(key)
            || !route.destinationPartition().equals(part.partitionId()) || !route.payloadDigest().equals(target.payloadDigest())
            || row.effectiveAtMillis() != event.eventTime().instant().toEpochMilli()
            || !image.get(ordinal).equals(EventPartition.EVENTS.encode(event)))
          throw new IllegalStateException("ALARM_PREFIX_MISMATCH");
        outputs.add(new AlarmBatch.Output(calc.sampleGroupId(), calc.triggerId(), event));
      }
    }
    if (outputs.size() != image.size() || select(history, outputs).size() != outputs.size())
      throw new IllegalStateException("ALARM_PREFIX_MISMATCH");
  }
}
