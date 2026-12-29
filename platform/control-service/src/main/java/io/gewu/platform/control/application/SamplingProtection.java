package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.*;
import java.util.*;
import java.util.function.Supplier;

/** 图、快照、包和目标分别由工作台、资产与包服务掌握。控制侧只保管已核实的引用。 */
public final class SamplingProtection {
  record Evidence(List<SnapshotRef> snapshots, Publication publication) {}

  private final HttpRunPreparationAuthority authority;
  private final AssetCatalog catalog;
  private final PointDependencyGuard guard;
  private final PointProduction production;
  private final Supplier<String> grant;

  public SamplingProtection(HttpRunPreparationAuthority authority, AssetCatalog catalog, AssetManagement assets,
                            PointDependencyGuard guard, Supplier<String> grant) {
    this.authority = authority;
    this.catalog = catalog;
    this.guard = guard;
    this.production = assets.production();
    this.grant = grant;
  }

  Actor authorize(String bearer, String space) {
    var actor = authority.authorize(bearer, space);
    if (!actor.spaceId().equals(space) || actor.validUntilMillis() <= System.currentTimeMillis())
      throw new RunStartException("SCOPE_DENIED", 403);
    return actor;
  }

  Access access(String bearer, String space) {
    var access = authority.authorizeAssets(bearer, space);
    if (!space.equals(access.space().value())) throw new SecurityException();
    access.check(false);
    return access;
  }

  static Evidence evidence(Material material) {
    return read(material.snapshotBody().getBytes(UTF_8), Evidence.class);
  }

  /** 首次建点后新表单可省去建点意图。除此之外，不允许改写原生产依赖。 */
  private static Write existing(Write w) {
    return new Write(w.point(), w.pointCode(), w.type(), w.unit(), false, w.nodeId(), w.field(),
        w.bindingRevision(), w.inputs());
  }

  /** 父采样运行没有点输出和搬移写权。功率终点另走原图绑定的独立交付日志。 */
  static boolean auditOnly(ExecutionPlan plan) {
    return EventPlan.uses(plan) || AlarmPlan.uses(plan) || MeterPlan.uses(plan) || PowerPlan.uses(plan);
  }

  Material candidate(String bearer, Actor actor, Command command, State before, Access access) {
    var export = authority.sampling(bearer, actor, command, false);
    Spec.from(command, export.frozen());
    var plan = ExecutionPlanCodec.read(export.frozen());
    // 事件图不得继承点写者或覆盖活跃采样图。功率 HTTP 终点随原计划冻结，写权只在派发时独立核准。
    if (auditOnly(plan)) {
      var refs = export.resources().snapshots();
      if (before.published() != null && !plan.rules().equals(ExecutionPlanCodec.read(before.published().frozen()).rules())
          || before.run() != null || refs.size() != 1 || !export.resources().outputs().isEmpty())
        throw new RunStartException("WINDOW_SCOPE_MISMATCH", 409);
      var ref = refs.get(0);
      access.scope(ref);
      if (PowerPlan.uses(plan)) {
        if (!actor.spaceId().equals(ref.spaceId().value())
            || !ref.contentDigest().equals(plan.nodes().get(0).connector().descriptorDigest()))
          throw new RunStartException("POWER_SOURCE_MISMATCH", 409);
      } else if (AlarmPlan.uses(plan) || MeterPlan.uses(plan)) {
        if (!ref.contentDigest().equals(plan.nodes().get(0).connector().descriptorDigest()))
          throw new RunStartException(MeterPlan.uses(plan) ? "METER_SOURCE_MISMATCH" : "ALARM_SOURCE_MISMATCH", 409);
      } else {
        var relation = plan.nodes().get(2).resourceSnapshots().values().iterator().next();
        if (!ref.contentDigest().equals(relation.contentDigest()) || !relation.permittedActions().contains("readMembers"))
          throw new RunStartException("WINDOW_RELATION_MISMATCH", 409);
      }
      return new Material("release-" + UUID.randomUUID(), actor.actorId(), command.graphId(),
          command.graphRevision(), command.planFingerprint(), export.frozen().digest().value(),
          export.frozen().payload(), write(new Evidence(refs, null)), "V" + command.graphRevision());
    }
    if (before.published() != null && auditOnly(ExecutionPlanCodec.read(before.published().frozen())))
      throw new RunStartException("WINDOW_SCOPE_MISMATCH", 409);
    var nodes = SamplingPlan.compile(plan).nodes();
    if (nodes.stream().noneMatch(n -> !n.writes().isEmpty())) throw new RunStartException("POINT_TARGET_REQUIRED", 409);

    var sources = new HashSet<String>();
    var points = new HashSet<String>();
    for (var node : nodes) {
      for (var item : node.reads()) if (item.action().equals("readPoints")) sources.add(item.digest());
      for (var item : node.writes()) if (item.action().equals("point.write")) points.add(node.nodeId());
    }
    var refs = export.resources().snapshots();
    var digests = new HashSet<String>();
    for (var ref : refs) {
      access.scope(ref);
      digests.add(ref.contentDigest().value());
    }
    if (sources.isEmpty() || !sources.equals(digests) || !points.equals(export.resources().outputs().keySet()))
      throw new RunStartException("POINT_SCOPE_MISMATCH", 409);

    var prior = before.published() == null ? null : evidence(before.published()).publication();
    boolean live = before.status() == Status.RUNNING || before.status() == Status.PAUSED;
    if (prior != null && points.isEmpty())
      throw new RunStartException("POINT_PRODUCER_CONFLICT", 409);

    Publication owner = null;
    if (!points.isEmpty()) {
      var selections = new TreeMap<String, PointDependencyGuard.Selection>();
      var revisions = new HashSet<String>();
      export.resources().outputs().forEach((node, output) -> {
        revisions.add(output.directoryRevision());
        selections.put(node, new PointDependencyGuard.Selection(output.targetJson(),
            Set.copyOf(output.excluded()), Set.copyOf(output.create())));
      });
      if (revisions.size() != 1) throw new RunStartException("STALE_DIRECTORY", 409);
      var proposal = new PointDependencyGuard.Proposal(command.graphId(), command.graphRevision(),
          revisions.iterator().next(), export.frozen(), selections, prior == null ? null : prior.requestId());
      owner = guard.prepare(access, command.requestId(), proposal);
      if (live && prior != null) {
        // 运行中发布不能替换生产者。只有同一图、原点位、输入依赖和绑定完全相同时才沿用原责任。
        if (!prior.plan().graphId().equals(owner.plan().graphId())
            || !owner.plan().writes().stream().map(SamplingProtection::existing).toList()
                .equals(production.boundWrites(access, prior).stream().map(SamplingProtection::existing).toList()))
          throw new RunStartException("POINT_PRODUCER_CONFLICT", 409);
        owner = prior;
      } else {
        var issues = production.previewChange(access, owner.change()).issues();
        if (!issues.isEmpty()) throw new RunStartException(issues.get(0), 409);
      }
    }

    return new Material("release-" + UUID.randomUUID(), actor.actorId(), command.graphId(),
        command.graphRevision(), command.planFingerprint(), export.frozen().digest().value(),
        export.frozen().payload(), write(new Evidence(refs, owner)), "V" + command.graphRevision());
  }

  void acquire(String bearer, Scope scope, Access access, Material material, boolean publish) {
    var evidence = evidence(material);
    for (var ref : evidence.snapshots())
      catalog.retain(access.scope(ref), ref, holder(ref, material));
    var row = material.row(scope);
    for (var reference : material.references()) authority.acquire(bearer, row, reference);

    if (publish && evidence.publication() != null
        && !"RESERVED".equals(production.reserve(access, evidence.publication())))
      throw new RunStartException("POINT_PRODUCER_CONFLICT", 409);
  }

  void release(Scope scope, Material material) {
    var row = material.row(scope);
    for (var reference : material.references()) authority.close(row, reference);
    for (var ref : evidence(material).snapshots()) catalog.release(ref, holder(ref, material));
  }

  private AssetCatalog.Holder holder(SnapshotRef ref, Material material) {
    return new AssetCatalog.Holder(ref.spaceId(), new Identity(material.owner()));
  }

  void decide(Access access, Publication owner, Decision decision) {
    production.decide(access, owner, decision);
  }

  void check(String bearer, Actor actor, Access access, Material material, boolean publish) {
    check(bearer, actor, access, material, publish, publish);
  }

  void check(String bearer, Actor actor, Access access, Material material, boolean publish, boolean reserve) {
    var export = authority.sampling(bearer, actor, material.command(), !publish);
    verify(actor, access, material, reserve, export);
  }

  record Inputs(BindingSnapshot binding, SamplingAdmission admission) {
    MultiRoleSnapshot snapshot() {
      if (binding instanceof MultiRoleSnapshot roles) return roles;
      throw new RunStartException("SAMPLING_SNAPSHOT_REQUIRED", 409);
    }
  }

  /** 只为有持有者的正式运行取回完整包证明，重新核实已绑定写者。 */
  Inputs admission(String bearer, Actor actor, Access access, Material material) {
    var export = authority.admission(bearer, actor, material.command());
    var held = verify(actor, access, material, false, export);
    var plan = ExecutionPlanCodec.read(material.frozen());
    boolean singleRole = auditOnly(plan) && !PowerPlan.uses(plan);
    if (held.size() != 1 || export.admission() == null
        || !(singleRole ? held.get(0) instanceof AssetBindingSnapshot : held.get(0) instanceof MultiRoleSnapshot))
      throw new RunStartException("SAMPLING_SNAPSHOT_REQUIRED", 409);
    return new Inputs(held.get(0), export.admission());
  }

  private List<BindingSnapshot> verify(Actor actor, Access access, Material material, boolean reserve,
                                       HttpRunPreparationAuthority.SamplingExport export) {
    var evidence = evidence(material);
    if (!material.frozen().equals(export.frozen()) || !evidence.snapshots().equals(export.resources().snapshots()))
      throw new RunStartException("GRAPH_PLAN_CHANGED", 409);

    var held = new ArrayList<BindingSnapshot>();
    for (var ref : evidence.snapshots()) held.add(catalog.heldAny(access.scope(ref), ref, holder(ref, material)));
    var plan = ExecutionPlanCodec.read(material.frozen());
    if (PowerPlan.uses(plan)) {
      // 正式图只能读回原持有者的四点快照，禁止借用同名成员或为审计终点增加写者。
      if (held.size() != 1 || !actor.actorId().equals(material.actor())
          || !actor.spaceId().equals(held.get(0).ref().spaceId().value())
          || !held.get(0).ref().equals(evidence.snapshots().get(0))
          || evidence.publication() != null || !export.resources().outputs().isEmpty())
        throw new RunStartException("POWER_SOURCE_MISMATCH", 409);
      PowerSource.restore(plan, held.get(0));
    }
    var row = material.row(Scope.of(actor));
    for (var reference : material.references()) {
      if (!authority.acquired(row, reference)) throw new RunStartException("RUN_PACKAGE_REFERENCE_INACTIVE", 409);
    }
    var owner = evidence.publication();
    if (owner != null) {
      if (reserve) {
        if (!"RESERVED".equals(production.query(access, owner)))
          throw new RunStartException("POINT_PRODUCER_CONFLICT", 409);
      } else if (!owner.plan().writes().equals(production.boundWrites(access, owner))) {
        throw new RunStartException("POINT_WRITE_DENIED", 403);
      }
    }
    access.check(owner != null);
    return held;
  }

  void host(String space, Material material, PointAdmission.Host host, boolean capacity) {
    var id = host.identity();
    var expected = space + "/" + id.workerId() + "/";
    var current = grant.get();
    if (!current.startsWith(expected)) throw new RunStartException("SCOPE_DENIED", 403);
    if (!current.equals(expected + id.sdkDigest())) throw new RunStartException("SDK_MISMATCH", 409);
    for (var node : ExecutionPlanCodec.read(material.frozen()).nodes())
      if (!host.capabilities().containsAll(node.resolved().requiredCapabilities()))
        throw new RunStartException("CAPABILITY_MISSING", 409);
    if (capacity && host.availableSlots() < 1) throw new RunStartException("WAITING_CAPACITY", 409);
  }

  static List<SamplingActivation.Output> outputs(Material material) {
    return outputs(material, null);
  }

  static List<SamplingActivation.Output> outputs(Material material, ExecutionPlan decoded) {
    var owner = evidence(material).publication();
    if (owner == null) return List.of();
    var nodes = new HashMap<String, SamplingPlan.Node>();
    var plan = decoded == null ? ExecutionPlanCodec.read(material.frozen()) : decoded;
    SamplingPlan.compile(plan).nodes().forEach(node -> nodes.put(node.nodeId(), node));
    var space = new Identity(owner.spaceId());
    return owner.plan().writes().stream().map(write -> {
      var node = nodes.get(write.nodeId());
      var target = new Identity(node.writes().get(0).resourceId());
      var upstream = write.inputs().stream().map(input -> point(space, input.point())).distinct().toList();
      return new SamplingActivation.Output(new Identity(node.stageId()), new Identity(write.nodeId()),
          target, new Revision(write.bindingRevision()), point(space, write.point()), write.field(), upstream);
    }).toList();
  }

  private static MultiRoleSnapshot.BusinessPointKey point(Identity space, Key key) {
    return new MultiRoleSnapshot.BusinessPointKey(space, new Identity(key.assetId()), new Identity(key.businessPointId()));
  }

  static Map<String, Object> summary(Material material) {
    if (material == null) return null;
    var ref = evidence(material).snapshots().get(0);
    var plan = ExecutionPlanCodec.read(material.frozen());
    var members = new TreeSet<String>();
    for (var node : plan.nodes()) if (node.role() == ExecutionPlan.Role.SOURCE)
      node.resourceSnapshots().values().forEach(resource -> members.addAll(resource.description().values().keySet()));
    if (EventPlan.uses(plan)) {
      var relation = plan.nodes().get(2).resourceSnapshots().values().iterator().next();
      var group = (PublicValue.ObjectValue) relation.description().values().get("members");
      members.addAll(group.values().keySet());
    }
    var targets = auditOnly(plan) ? List.<String>of()
        : SamplingPlan.compile(plan).nodes().stream().flatMap(node -> node.writes().stream())
        .map(item -> item.resourceId() + " R" + item.bindingRevision()).toList();
    // 发布及运行回读只展示原修订冻结的目标。告警旁路不改变计数审计终点，也不授予点写权。
    var target = PowerPlan.uses(plan) ? PowerPlan.receipt(plan) : plan.alarmDelivery();
    if (target != null) {
      targets = List.of(target.targetId().value() + " R" + target.bindingRevision().value());
    }
    return Map.of("groupId", ref.groupId().value(), "id", material.owner(), "version", material.version(),
        "graphRevision", material.revision(), "planFingerprint", material.fingerprint(),
        "snapshotRevision", ref.revision().value(), "members", members, "targets", targets, "changes", List.of());
  }
}
