package io.gewu.platform.control.application;

import static io.gewu.platform.control.application.ManagedRunSample.*;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.TransferChecks.Reservation;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.*;
import java.time.Clock;
import java.util.*;

/** 仅合成已准入的五阶段材料、机组事件和计算结论。许可由新 START 产生，绝不由旧控制行重建见证。 */
final class AlarmMysqlSample {
  final Scope run;
  final Identity request = id("original");
  final ManagedRunHost.Policy policy;
  final ManagedRunHost host;
  final Command command;
  final AlarmDispatch.Approval approval;
  private final String cluster;
  private final ExecutionPlan.HttpReceipt target = new ExecutionPlan.HttpReceipt(id("http"), new Revision("1"),
      digest("resource"));
  private final BusinessKey group = new BusinessKey(id("groups"), id("U01"));
  private final AlarmChannel.Delivery delivery = new AlarmChannel.Delivery(request.value(), "graph", "1",
      group.value(), target, digest("endpoint"));

  AlarmMysqlSample(String operation, String cluster) {
    this.cluster = cluster;
    run = new Scope(id("plant"), AlarmPlan.RULE, id(operation));
    policy = new ManagedRunHost.Policy("tenant", "org", "plant", "service",
        actor.value(), run.rules().value(), operation, Long.MAX_VALUE, Set.of(Operation.START));
    host = new ManagedRunHost(() -> new ManagedRunHost.Policy[]{policy}, Clock.systemUTC());
    command = new Command(run, request, 0, Operation.START, id("v1"), digest("alarm-plan"),
        first, null, null, true);
    approval = new AlarmDispatch.Approval("plant", operation,
        command.fingerprint().value(), digest("snapshot").value(), "raw-id", 1, Map.of("D1", "issuer"),
        List.of(new AlarmChannel.Mark("P1", "D1", 0, 1, 1000, "issuer", "proof")), Long.MAX_VALUE,
        new AlarmDispatch.DeliveryApproval("tenant", "org", "service", actor.value(), delivery));
  }

  /** 只提供控制事务所需的封存计划形状和空分区。未调用目录、真实算子、Worker 或目标端。 */
  AutoCloseable prepare() {
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var partition = new NodeRequirements.Partition(group.domain(), AlarmPlan.deliveryContract().keySemantics());
    var demands = new NodeRequirements(partition,
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, id("event-ms"), false, false),
        id("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
        id("append"), id("default"));
    var nodes = new ArrayList<ExecutionPlan.NodeSpec>();
    var stages = new ArrayList<ExecutionPlan.StageSpec>();
    var layout = new ArrayList<PartitionPlanner.Stage>();
    var images = new HashMap<Slot, Image>();
    for (String name : AlarmPlan.IDS) {
      var stageId = id(name);
      var node = new ResolvedNode(stageId, AlarmPlan.TYPES.get(nodes.size()), zip, new ConfigView(config.value()),
          config.fingerprint(), new PortShape(List.of()), Map.of(), List.of(), demands, Map.of(), Set.of(), List.of());
      var role = nodes.isEmpty() ? ExecutionPlan.Role.SOURCE : ExecutionPlan.Role.OPERATOR;
      nodes.add(new ExecutionPlan.NodeSpec(node, new Revision("1"), id("sample"), role, null, digest(name)));
      stages.add(new ExecutionPlan.StageSpec(stageId, List.of(stageId), role, demands, List.of(), List.of(), List.of()));
      layout.add(new PartitionPlanner.Stage(stageId, partition, demands.orderingProfile(), List.of(),
          List.of(new PartitionPlanner.Budget(64, 1, List.of())), null,
          List.of(new PartitionPlanner.Member(group.value(), 64, 1, null))));
      var slot = new Slot(stageId, id("p0"));
      var head = new Boundary(slot.at(run, command.version()), 0, 0, digest(name));
      images.put(slot, new Image(head, Map.of("input", 0L), codec, digest("state"), digest("inbox"),
          digest("delivery"), List.of(new Cell(group, digest("cell"))), List.of(), Set.of(), Set.of(), false, false));
    }
    var graph = new ExecutionPlan(run.rules(), digest("graph"), digest("input"), command.fingerprint(),
        nodes, stages, List.of(), List.of(), target);
    var plan = LogicalPartitionPlan.freeze(new PartitionPlanner.Request(command.fingerprint(),
        PartitionPlanner.Preference.BALANCED, 1, 1, layout, List.of()), PartitionPlanner.Strategy.STABLE);
    var compiled = new OperatorPlanAdmission.Compiled(run.space(), graph, plan, command.fingerprint(), List.of());
    var frozen = Plan.freeze(run, command.version(), compiled, sdk, codec, List.of());
    var reservation = new Reservation(first, command.fingerprint(), frozen.packages(), layout.size(), 1024, 32, 4096);
    var evidence = new ManagedRunLifecycle.Evidence(compiled, sdk, codec, List.of(), reservation, Map.of(), images, 0);
    return host.prepare(actor, command, evidence, () -> true);
  }

  AlarmChannel.Start channel(io.gewu.platform.control.domain.RunTransfer.Decision decision) {
    assertEquals("START", decision.result());
    assertEquals(command, decision.command());
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var name : AlarmPlan.IDS) {
      var slot = new Slot(id(name), id("p0"));
      var grant = decision.state().grants().stream().filter(g -> g.slot().equals(slot)).findFirst().orElseThrow();
      assertEquals(first, grant.worker());
      int index = writers.size();
      writers.add(new SamplingChannel.Writer(grant.origin().head(), grant.epoch(), grant.permit(), codec, index,
          index == 2 ? decision.state().revision() : 0));
    }
    var storage = new SamplingChannel.Storage("plant", run.run().value(), command.fingerprint().value(), cluster,
        "raw", 0, 0, "journal", "log", 15000, null, 32, 16777216);
    var receipt = new WorkerPreparation.Receipt("command", first.workerId(), first.sessionId(), storage.runId(),
        digest("cmd").value(), WorkerPreparation.Receipt.OPERATORS_PREPARED);
    return new AlarmChannel.Start(first, receipt, storage, writers, Long.MAX_VALUE, approval.sourceTopicId(),
        approval.nextOffset(), approval.marks(), delivery);
  }

  RuntimeCommit frame(Authority writer, int count, String payload) {
    var results = new ArrayList<Result>();
    var routes = new ArrayList<Handoff>();
    long position = writer.head().commitSeq();
    for (int i = 0; i < count; i++) {
      var body = digest(payload + i);
      var key = position + "-" + i;
      var item = new Target(target.targetId(), target.bindingRevision(), id(digest("event" + key).value()), body);
      results.add(new Result(id("sustained-alarm"), id("out"), id("envelope-" + key),
          new Revision("1"), 1000, 1001L, List.of(item)));
      routes.add(new Handoff(0, id("mapping"), id("p0"), group, body));
    }
    return new RuntimeCommit(2, writer.head(), writer.ownerEpoch(), writer.permitId(), position + 1,
        List.of(new Input(id("input"), position, position + 1, digest("input" + position))), codec, digest("state"),
        List.of(), List.of(new Calculation(group, null, id("trigger"), results)), routes);
  }

  static Lookup proof(RuntimeCommit frame, Outcome outcome) {
    return new Lookup(2, new RuntimeJsonCodec().reference(frame), outcome);
  }
}
