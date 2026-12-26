package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import java.util.*;

/**
 * 同对象逐报计算。数据通道按分区顺序提供来源或已提交的上游交接、该键的最后确认状态。
 * 每次只生成本阶段候选。调用者须等原批确认后才可安装状态、转发下一阶段及投递。
 */
public final class PreparedSamplingRun implements AutoCloseable {
  public record Input(long position, long clockMillis, SamplingEvent event, List<InputEvent> readings,
                      List<StageInput> upstream, Change previous) {
    public Input {
      readings = List.copyOf(readings);
      upstream = List.copyOf(upstream);
      if (clockMillis < 0 || position < 0 || event.rule().policy() != SamplingEvent.Policy.PER_REPORT)
        throw new IllegalArgumentException("SAMPLING_INPUT_MISMATCH");
    }
  }

  private static final Identity STATE = new Identity("sampling-state-v1");
  private final ExecutionPlan plan;
  private final Map<Identity, Object> nodes;
  private final AutoCloseable resources;
  private boolean closed;

  PreparedSamplingRun(ExecutionPlan plan, Map<Identity, Object> nodes, AutoCloseable resources) {
    this.plan = plan;
    this.nodes = nodes;
    this.resources = resources;
  }

  /** 与释放互斥，不持有整个 Worker 账本锁调用算子。仅接收单节点阶段及每端口一个结果的资产图。 */
  public synchronized Step evaluate(SamplingActivation grant, Permit permit, Input input) {
    if (closed || System.currentTimeMillis() >= grant.validUntilMillis() || !grant.permits().contains(permit))
      throw new SecurityException("EXECUTION_PERMIT_REVOKED");
    var part = permit.partition();
    var stage = plan.stages().stream().filter(s -> s.stageId().equals(part.stageId())).findFirst().orElseThrow();
    if (stage.nodeIds().size() != 1) throw new IllegalArgumentException("SAMPLING_STAGE_UNSUPPORTED");
    var id = stage.nodeIds().get(0);
    var spec = plan.nodes().stream().filter(n -> n.resolved().nodeId().equals(id)).findFirst().orElseThrow();
    var event = input.event();
    var subject = event.rule().subjectId();
    if (!grant.routes(permit, subject)) throw new IllegalArgumentException("SAMPLING_PARTITION_MISMATCH");
    var report = event.reports().get(0);
    var offset = report.position();
    var trigger = new Trigger(offset.stream().sourceInstanceId(), offset.partition(), offset.position(),
        SamplingEventJsonCodec.sampleGroupId(event), subject);
    var source = encode(new SamplingEventJsonCodec().writeEvent(event));
    var prior = input.previous();
    if (prior != null && (!prior.node().equals(id) || !prior.key().equals(subject) || prior.store() != Store.STATE))
      throw new IllegalArgumentException("SAMPLING_SNAPSHOT_MISMATCH");

    // 仅从冻结边推导业务结果身份。缺角色可以等待，错分区、重复交接或跨泵原文不能推进。
    var incoming = plan.exchanges().stream().filter(e -> e.toStage().equals(stage.stageId())).toList();
    var inputs = new ArrayList<InputEvent>();
    var records = new EventRecordJsonCodec();
    var seen = new HashSet<Identity>();
    for (var message : input.upstream()) {
      if (!part.stageId().equals(message.stage()) || !part.partitionId().equals(message.partition())
          || !seen.add(message.messageId())) throw new IllegalArgumentException("SAMPLING_HANDOFF_MISMATCH");
      var edge = incoming.stream().map(ExchangeSpec::edge)
          .filter(e -> result(part, trigger, e.from()).outputId().equals(message.messageId())).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("SAMPLING_HANDOFF_MISMATCH"));
      var row = records.decode(new String(PartitionUpdate.decode(message.payload()), UTF_8));
      if (!message.messageId().equals(row.eventId()) || !new TextValue(subject.value()).equals(row.entityKey()))
        throw new IllegalArgumentException("SAMPLING_ENTITY_MISMATCH");
      inputs.add(new InputEvent(edge.to().portId().value(), row));
    }
    boolean first = spec.role() == Role.SOURCE;
    if (first != inputs.isEmpty() || first == input.readings().isEmpty())
      throw new IllegalArgumentException("SAMPLING_INPUT_MISMATCH");

    if (spec.role() == Role.SINK) {
      if (inputs.size() != 1) throw new IllegalArgumentException("OUTPUT_SINGLE_EDGE_REQUIRED");
      return publish(grant, part, input, trigger, source, spec, incoming.get(0).edge(), inputs.get(0).event());
    }

    var runner = (SamplingGroupRunner) nodes.get(id);
    var clock = new TimestampValue(input.clockMillis() / 1000, (int) (input.clockMillis() % 1000) * 1_000_000);
    if (prior != null && !STATE.equals(prior.slot())) throw new IllegalArgumentException("SAMPLING_SNAPSHOT_MISMATCH");
    var snapshot = Optional.ofNullable(prior).map(change -> WorkerPreparationCodec.read(
        PartitionUpdate.decode(change.replacement()), SamplingGroupRunner.Snapshot.class));
    var candidate = first ? runner.source(event, input.readings(), clock, snapshot)
        : runner.invoke(event, inputs, clock, snapshot);
    var state = new Change(Store.STATE, id, subject, STATE, encode(WorkerPreparationCodec.write(candidate.state())));
    var downstream = new ArrayList<StageInput>();
    var ports = new HashSet<String>();
    for (var output : candidate.outputs()) {
      if (!ports.add(output.portId())) throw new IllegalArgumentException("SAMPLING_MULTIPLE_ROWS_UNSUPPORTED");
      var port = new PortRef(id, new Identity(output.portId()));
      var message = result(part, trigger, port).outputId();
      var row = new EventRecord(message, output.value(), Map.of());
      if (!new TextValue(subject.value()).equals(row.entityKey()))
        throw new IllegalArgumentException("SAMPLING_ENTITY_MISMATCH");
      for (var route : plan.exchanges()) {
        if (!route.edge().from().equals(port)) continue;
        var destination = grant.permits().stream().filter(p -> grant.routes(p, subject)).map(Permit::partition)
            .filter(p -> p.stageId().equals(route.toStage())).findFirst().orElseThrow();
        downstream.add(new StageInput(destination.stageId(), destination.partitionId(), message, encode(records.encode(row))));
      }
    }
    return new Step(input.position(), Kind.INPUT, trigger, source, List.of(state), List.of(), downstream, List.of());
  }

  private Step publish(SamplingActivation grant, Partition part, Input input, Trigger trigger,
                       String source, NodeSpec spec, EdgeSpec edge, EventRecord row) {
    var node = spec.resolved();
    var id = node.nodeId();
    var binding = spec.resourceSnapshots().values().iterator().next();
    var subject = trigger.groupId();
    if (binding.permittedActions().contains("point.write") && grant.outputs().stream().noneMatch(out ->
        out.node().equals(id) && out.stage().equals(part.stageId()) && out.target().equals(binding.resourceId())
            && out.point().assetId().equals(subject))) throw new SecurityException("POINT_WRITE_DENIED");
    if (node.requirements().publicationProfile().value().equals("PERIODIC"))
      throw new IllegalArgumentException("SAMPLING_TIMER_REQUIRED");

    var upstream = new InputContracts.Binding(edge.edgeId(), edge.from().nodeId(), edge.from().portId().value(),
        edge.contract());
    var branch = new OutputBranches.Branch(node, binding, (ReceiptOutput) nodes.get(id));
    var origin = grant.origins() == null ? null : grant.origins().stream()
        .filter(o -> o.node().equals(id)).findFirst().orElseThrow();
    var output = new OutputBranches(part, upstream, List.of(branch), subject, origin);
    var policy = output.policy(id);
    var previous = input.previous() == null ? policy.initial() : policy.restore(input.previous());
    var decision = output.accept(Map.of(id, previous), result(part, trigger, edge.from()), row, input.clockMillis());
    return new Step(input.position(), Kind.INPUT, trigger, source, decision.changes(), decision.points(),
        List.of(), decision.deliveries());
  }

  private static Result result(Partition part, Trigger trigger, PortRef port) {
    return new Result(part.spaceId(), part.runScope(), port.nodeId(), trigger, port.portId(), 0);
  }

  private static String encode(String value) { return PartitionUpdate.encode(value.getBytes(UTF_8)); }

  @Override public synchronized void close() throws Exception {
    closed = true;
    resources.close();
  }
}
