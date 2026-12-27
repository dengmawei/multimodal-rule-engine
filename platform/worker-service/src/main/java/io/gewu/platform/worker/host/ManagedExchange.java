package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.BusinessKey;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch.StageInput;
import io.gewu.platform.worker.host.ManagedTimeHost.Emission;
import java.util.*;

/**
 * 已准入的同键派生边。只有控制端可授予重发信封的权限，原始测点和严格进度分支不得借此改时。
 * 上游以 producerStart 开独占计算日志，将 send 的结果与产生该输出的工作集放进同一步。
 */
public final class ManagedExchange {
  public enum Publication { ORIGINAL, FIRST_TAKEOVER }

  /** 由受信宿主从控制许可取得，禁止从待转发信封或 trace 读取。 */
  public record Grant(PackageDigest admission, Identity exchange, Partition producer, Partition consumer,
                      PackageDigest archive, PackageDigest config, IngressBranch branch, Publication publication) {
    public Grant { List.of(admission, exchange, producer, consumer, archive, config, branch, publication); }
  }

  private record Output(PackageDigest admission, Identity edge, ManagedFrame.Owner owner,
                        Identity trigger, String port, int ordinal, String original) {}

  private final EventRecordJsonCodec codec = new EventRecordJsonCodec();
  private final Grant grant;
  private final EdgeSpec edge;
  private final ManagedFrame.Owner owner;
  private final ResolvedNode consumer;
  private final Boundary start;
  private final Set<Identity> stages;

  public ManagedExchange(OperatorPlanAdmission.Compiled admitted, Grant grant) {
    this.grant = grant;
    var plan = admitted.graph();
    var exchange = plan.exchanges().stream().filter(e -> e.exchangeId().equals(grant.exchange()))
        .findFirst().orElseThrow(() -> new IllegalArgumentException("DERIVED_EDGE_UNKNOWN"));
    edge = exchange.edge();
    var source = grant.producer();
    var target = grant.consumer();
    var branch = grant.branch();
    var node = plan.nodes().stream().filter(n -> n.resolved().nodeId().equals(edge.from().nodeId()))
        .findFirst().orElseThrow();
    var producer = node.resolved();
    consumer = plan.nodes().stream().filter(n -> n.resolved().nodeId().equals(edge.to().nodeId()))
        .findFirst().orElseThrow().resolved();
    var partition = producer.requirements().partition();
    var key = new BusinessKey(partition.keyDomain(), branch.subject());
    var layout = admitted.partitions();
    stages = new HashSet<>();
    plan.stages().forEach(s -> stages.add(s.stageId()));

    if (!grant.admission().equals(admitted.fingerprint()) || !admitted.space().equals(source.spaceId())
        || !PartitionRoutes.Scope.of(source).equals(PartitionRoutes.Scope.of(target))
        || !branch.stream().spaceId().equals(target.spaceId()) || branch.inputs().size() != 1
        || !exchange.fromStage().equals(source.stageId()) || !exchange.toStage().equals(target.stageId())
        || !layout.request().planFingerprint().equals(plan.planFingerprint())
        || !layout.partition(source.stageId(), key).equals(source.partitionId())
        || !layout.partition(target.stageId(), key).equals(target.partitionId())
        || !partition.equals(consumer.requirements().partition()) || !partition.equals(exchange.targetPartition())
        || node.role() != Role.OPERATOR || !ManagedProfile.requested(producer) || !ManagedProfile.requested(consumer)
        || !grant.archive().equals(producer.packageDigest()) || !grant.config().equals(producer.configFingerprint())
        || !edge.contract().equals(producer.outputContracts().get(edge.from().portId().value()))
        || PlanningContractChecks.compare(consumer.portShape().require(edge.to().portId().value()).requirement(),
            edge.contract()) != null)
      throw new IllegalArgumentException("DERIVED_GRANT_MISMATCH");
    if (grant.publication() == Publication.FIRST_TAKEOVER && branch.policy() != RuntimeWindow.Policy.TIMELY)
      throw new IllegalArgumentException("DERIVED_TIME_POLICY");

    owner = new ManagedFrame.Owner(source.spaceId(), source.runScope(), source.stageId(), producer.nodeId(), key);
    // 起点与所有出边共用，不依赖物理写者、接管时刻或目标消费顺序。
    start = new Boundary(source, 0, 0, PlanningFingerprint.of("managed-stage-v1", List.of(
        admitted.fingerprint(), layout.digest(), WorkerPreparationCodec.write(source))));
  }

  void requireConsumer(RuntimeCommit.Partition actual, ResolvedNode node) {
    var target = grant.consumer();
    if (!new RuntimeCommit.Partition(target.spaceId(), target.runScope(), target.version(), target.stageId(),
        target.partitionId()).equals(actual) || !consumer.equals(node))
      throw new IllegalArgumentException("DERIVED_CONSUMER_MISMATCH");
  }

  public Grant grant() { return grant; }
  public Boundary producerStart() { return start; }

  public Boundary inboxStart(Partition inbox) {
    if (stages.contains(inbox.stageId())
        || !PartitionRoutes.Scope.of(grant.consumer()).equals(PartitionRoutes.Scope.of(inbox)))
      throw new IllegalArgumentException("DERIVED_INBOX_SCOPE");
    return new Boundary(inbox, 0, 0, PlanningFingerprint.of("derived-inbox-v1",
        List.of(start.frameDigest(), WorkerPreparationCodec.write(grant), WorkerPreparationCodec.write(inbox))));
  }

  /** ordinal 是该触发在源端口内的输出序号。仅接受宿主真实回调所有者，不开放外部 EventRecord 自报来源。 */
  public StageInput send(Emission emission, int ordinal) {
    if (!owner.equals(emission.owner()) || !edge.from().portId().value().equals(emission.port()) || ordinal < 0
        || !new PublicValue.TextValue(owner.key().value().value()).equals(emission.value().entityKey()))
      throw new IllegalArgumentException("DERIVED_PRODUCER_MISMATCH");

    var identity = new Identity(PlanningFingerprint.of("managed-output-v1", List.of(owner.spaceId(), owner.runScope(),
        grant.producer().version(), owner.stageId(), owner.nodeId(), owner.key().domain(), owner.key().value(),
        emission.trigger(), emission.port(), ordinal)).value());
    var original = new EventRecord(identity, emission.value(), Map.of());
    codec.requireContract(original, edge.contract());
    var output = new Output(grant.admission(), grant.exchange(), owner, emission.trigger(), emission.port(), ordinal,
        codec.encode(original));
    var message = new Identity(PlanningFingerprint.of("derived-message-v1", List.of(identity, grant.exchange())).value());
    return new StageInput(grant.consumer().stageId(), grant.consumer().partitionId(), message,
        PartitionUpdate.encode(WorkerPreparationCodec.write(output).getBytes(UTF_8)));
  }

  /** 只能由已确认上游批的扫描器调用。精确重建整个交接，拒绝同名 trace、伪造端口和错版材料。 */
  EventRecord verify(StageInput item) {
    var output = WorkerPreparationCodec.read(PartitionUpdate.decode(item.payload()), Output.class);
    var original = codec.decode(output.original());
    var emission = new Emission(output.owner(), output.trigger(), output.port(), original.value());
    if (!item.equals(send(emission, output.ordinal()))) throw new IllegalArgumentException("DERIVED_OUTPUT_CONFLICT");
    return original;
  }

  InputEvent deliver(EventRecord original, long takenAt) {
    var trace = new TreeMap<String, Identity>();
    trace.put("sourceNodeId", owner.nodeId());
    trace.put("sourcePortId", edge.from().portId());
    var value = original.value();
    var time = value.eventTime().instant();
    if (time.getNano() % 1_000_000 != 0) throw new IllegalArgumentException("DERIVED_TIME_PRECISION");
    var identity = original.eventId();
    if (grant.publication() == Publication.FIRST_TAKEOVER && takenAt > time.toEpochMilli()) {
      trace.put("original", identity);
      identity = new Identity(PlanningFingerprint.of("derived-publication-v1", List.of(identity, grant.exchange(),
          grant.branch().branchId(), takenAt)).value());
      value = new OutputRecord(value.recordKind(), value.entityKey(), SamplingTopology.time(takenAt),
          value.payload(), value.quality(), value.change());
    }
    var event = new EventRecord(identity, value, trace);
    codec.requireContract(event, edge.contract());
    return new InputEvent(edge.to().portId().value(), event);
  }
}
