package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.control.application.PartitionDelivery.*;
import io.gewu.platform.control.domain.PointDiagnosis.*;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionHistory;
import io.gewu.platform.control.application.PartitionCoordinator.Grant;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** 控制服务持有本机已接管的正式分区。调度端登记和释放，浏览器只能按当前组织权限读取。 */
public final class PointRunObservations {
  public record Scope(String tenant, String org, String space, String service) {
    public Scope {
      List.of(tenant, org, space, service).forEach(Identity::new);
    }
  }

  public record Run(Scope scope, String operation, String title, Release running, Nodes nodes) {
    public Run {
      new Identity(operation);
      Objects.requireNonNull(nodes);
      if (!scope.space().equals(running.snapshot().ref().spaceId().value()) || title.isBlank()
          || RunStart.isDebugIdentity(operation)) throw new IllegalArgumentException("POINT_RUN_INVALID");
    }

    /** 只从宿主保管的冻结计划和同修订资产正文解析版本、目标及节点，拒绝套用同名新绑定。 */
    public static Run from(Scope scope, String operation, String title, Identity graph,
        ExecutionPlanCodec.Frozen frozen, AssetBindingSnapshot snapshot) {
      var plan = ExecutionPlanCodec.read(frozen);
      PointAdmission.requireTemperatureChain(plan);
      var selection = PointAdmission.scope(plan, scope.space());
      if (!selection.reference().equals(snapshot.ref())
          || !selection.members().equals(snapshot.members().stream().map(Identity::value).toList())) {
        throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
      }
      var specs = new HashMap<String, ExecutionPlan.NodeSpec>();
      plan.nodes().forEach(spec -> specs.put(spec.resolved().operatorType(), spec));
      var input = specs.get("gewu.point.input").resolved();
      var associate = specs.get("gewu.member.association").resolved();
      var mean = specs.get("gewu.set.mean").resolved();
      var output = specs.get("gewu.result.output").resolved();
      var nodes = new Nodes(input.nodeId().value(), associate.nodeId().value(), mean.nodeId().value(), output.nodeId().value());
      var config = output.canonicalConfig().value().values();
      var version = new Identity(((TextValue) config.get("ruleVersion")).value());
      var validity = (DecimalValue) associate.canonicalConfig().value().values().get("validForMillis");
      var targets = ((ListValue) config.get("targets")).values().stream().map(value -> {
        var binding = ((ObjectValue) value).values();
        return new Target(new Identity(((TextValue) binding.get("id")).value()),
            new Revision(((TextValue) binding.get("bindingRevision")).value()));
      }).toList();

      return new Run(scope, operation, title,
          new Release(graph, version, snapshot, validity.value().longValueExact(), targets), nodes);
    }
  }

  private record Key(Scope scope, String operation, String group) {}
  private final Map<Key, Registration> runs = new ConcurrentHashMap<>();
  private final BiFunction<String, String, Viewer> authorize;
  private final AtomicLong sequence = new AtomicLong();

  private final PointSessions sessions;
  private final SamplingLifecycle sampling;
  private final ManagedSamplingObservations managed;
  private final DiagnosticCapture captures;
  private final StageObservations stages;

  public StageObservations stages() { return stages; }

  public PointRunObservations(BiFunction<String, String, Viewer> authorize) {
    this(authorize, null);
  }

  public PointRunObservations(BiFunction<String, String, Viewer> authorize, PointSessions sessions) {
    this(authorize, sessions, null);
  }

  public PointRunObservations(BiFunction<String, String, Viewer> authorize,
                              PointSessions sessions, SamplingLifecycle sampling) {
    this(authorize, sessions, sampling, null);
  }

  public PointRunObservations(BiFunction<String, String, Viewer> authorize, PointSessions sessions,
                              SamplingLifecycle sampling, DiagnosticCapture captures) {
    this(authorize, sessions, sampling, captures, null);
  }

  public PointRunObservations(BiFunction<String, String, Viewer> authorize, PointSessions sessions,
                              SamplingLifecycle sampling, DiagnosticCapture captures,
                              ManagedSamplingObservations managed) {
    this.managed = managed;
    this.captures = captures;
    this.stages = new StageObservations(authorize, captures);
    this.sampling = sampling;
    this.sessions = sessions;
    this.authorize = authorize;
  }

  /** latest 只接同一规则的发布读取端口，无发布证据时返回 null。登记不授予生命周期或发送权限。 */
  public Registration track(Run run, PartitionCoordinator control, Supplier<Release> latest, List<Sink> sinks) {
    var key = new Key(run.scope(), run.operation(), run.running().snapshot().ref().groupId().value());
    var registration = new Registration(key, run, control, latest, sinks);
    if (runs.putIfAbsent(key, registration) != null) throw new IllegalStateException("POINT_RUN_ALREADY_TRACKED");
    return registration;
  }

  /** 宿主实测的有界阶段队列。等待时长是入队后的单调时钟差，和采样有效期独立。 */
  public record StageQueue(String stageId, int depth, int capacity, long waitMillis) {
    public StageQueue {
      new Identity(stageId);
      if (depth < 0 || depth > capacity || capacity < 1 || waitMillis < 0) {
        throw new IllegalArgumentException("INVALID_STAGE_QUEUE");
      }
    }
  }

  public final class Registration implements AutoCloseable {
    private final Key key;
    private final PointRunView view;
    private final Map<Target, Sink> sinks = new HashMap<>();

    private Registration(Key key, Run run, PartitionCoordinator control, Supplier<Release> latest, List<Sink> targets) {
      this.key = key;
      view = new PointRunView(run, control, latest);
      for (var sink : targets) {
        if (!run.running().targets().contains(sink.target()) || sinks.put(sink.target(), sink) != null) {
          throw new IllegalArgumentException("POINT_SINK_MISMATCH");
        }
      }
    }

    public void failed(Identity worker, Permit permit, Boundary before, Input input, Failure reason) {
      view.failed(worker, permit, before, input, reason);
    }

    // 只有持有登记的宿主能提供观测。浏览器读取不会采样、暂停或确认提交。
    public void sample(Grant owner, Boundary head) {
      requireCurrent();
      view.sample(owner, head);
    }

    public void queues(Grant owner, Boundary head, List<StageQueue> queues) {
      requireCurrent();
      view.queues(owner, head, queues);
    }

    public void recovery(Grant owner, Boundary head, Boundary checkpoint, PartitionHistory.Pause gap) {
      requireCurrent();
      view.recovery(owner, head, checkpoint, gap);
    }

    public void unconfirmed(Grant owner, PartitionCommit original) {
      requireCurrent();
      view.unconfirmed(owner, original);
    }

    /** 不关闭协调器。分区日志及目标由运行宿主管理，迟到释放不得移除后继。 */
    @Override public void close() { runs.remove(key, this); }

    private void requireCurrent() {
      if (runs.get(key) != this) throw missing();
    }
  }

  static Scope scope(Viewer viewer, String space) {
    if (!space.equals(viewer.spaceId()) || viewer.validUntilMillis() <= System.currentTimeMillis()) {
      throw new RunStartException("SCOPE_DENIED", 403);
    }
    return new Scope(viewer.tenantId(), viewer.orgId(), space, viewer.serviceActor());
  }

  public record Snapshot(String spaceId, String observedAt, String sequence, boolean fresh,
                         List<Map<String, Object>> items) {}

  public Snapshot read(String bearer, String space) {
    var viewer = authorize.apply(bearer, space);
    var scope = scope(viewer, space);

    var rows = new ArrayList<Map<String, Object>>();
    for (var entry : runs.entrySet()) {
      if (!scope.equals(entry.getKey().scope())) continue;
      if (rows.size() >= 128) throw new RunStartException("OBSERVATION_LIMIT", 503);
      var registration = entry.getValue();
      rows.add(registration.view.snapshot());
      registration.requireCurrent();
    }
    if (sessions != null) rows.addAll(sessions.observations(bearer, scope));
    if (sampling != null) rows.addAll(sampling.observations(bearer, scope,
        captures != null && captures.allowed(bearer, viewer),
        managed == null ? null : managed.batch(viewer)));
    if (rows.size() > 128) throw new RunStartException("OBSERVATION_LIMIT", 503);
    rows.sort(Comparator.comparing((Map<String, Object> item) -> item.get("operationId").toString())
        .thenComparing(item -> item.get("groupId").toString()));

    var now = Instant.now();
    var seq = sequence.updateAndGet(last -> Math.max(last + 1, now.toEpochMilli()));
    var response = new Snapshot(space, now.toString(), Long.toString(seq), true, rows);
    if (WorkerPreparationCodec.write(response).getBytes(StandardCharsets.UTF_8).length > 1_048_576) {
      throw new RunStartException("OBSERVATION_LIMIT", 503);
    }
    scope(viewer, space);
    return response;
  }

  /** 只按原责任查证。网络调用在分区锁外执行，查到实效也不代替协调器持久化确认。 */
  public Map<String, String> inspect(String bearer, String space, String operation, Map<String, String> query) {
    var viewer = authorize.apply(bearer, space);
    var key = new Key(scope(viewer, space), operation, query.get("groupId"));
    var registration = runs.get(key);
    Map<String,String> result;
    if (registration != null) {
      result = lookup(registration.view, registration.sinks, query);
      registration.requireCurrent();
    } else {
      result = sessions == null ? null : sessions.inspect(key.scope(), operation, query);
      if (result == null && sampling != null) result = sampling.inspect(key.scope(), operation, query);
      if (result == null) throw missing();
    }
    scope(viewer, space);
    return result;
  }

  static Map<String,String> lookup(PointRunView view, Map<Target,Sink> sinks, Map<String,String> query) {
    var status = view.unconfirmed(query);
    var attempt = status.progress().attempt();
    var sink = sinks.get(attempt.target());
    if (sink == null || !status.endpoint().equals(sink.endpoint())) throw missing();

    var reply = sink.query(attempt);
    if (!status.equals(view.unconfirmed(query))) throw missing();

    var result = new HashMap<>(query);
    if (reply.finding() == Finding.APPLIED) {
      var proof = status.progress().acknowledge(reply.receipt());
      result.put("state", proof.state().name());
      result.put("receiptId", proof.receiptId().value());
    } else result.put("state", reply.finding().name());
    return result;
  }

  public Map<String, String> inspectFrame(String bearer, String space, String operation, Map<String, String> query) {
    var viewer = authorize.apply(bearer, space);
    var key = new Key(scope(viewer, space), operation, query.get("groupId"));
    var registration = runs.get(key);
    if (registration == null) throw missing();

    var result = registration.view.inspectFrame(query);
    registration.requireCurrent();
    scope(viewer, space);
    return result;
  }

  public DiagnosticCapture.Reply capture(String bearer, String space, DiagnosticCapture.Request request) {
    Viewer viewer;
    Scope scope;
    try {
      viewer = authorize.apply(bearer, space);
      scope = scope(viewer, space);
    } catch (RuntimeException denied) {
      // 首次观测鉴权失败时尚未进入 poll。销毁同一凭据的旧窗口，恢复权限也不能续取。
      if (captures != null) captures.revoke(bearer, space, request);
      throw denied;
    }
    if (captures == null) throw missing();

    return captures.poll(bearer, viewer, scope, request, () -> {
      var sample = stages.capture(scope, request.target());
      if (sample == null) {
        if (sampling == null) throw missing();
        sample = sampling.capture(scope, request.target());
      }
      // 固定会话读取可能跨越撤权。返回前同时复核观测身份和样本字段权限。
      var current = authorize.apply(bearer, space);
      if (!scope.equals(scope(current, space)) || !viewer.actorId().equals(current.actorId()))
        throw new RunStartException("SCOPE_DENIED", 403);
      return sample;
    });
  }

  static RunStartException missing() { return new RunStartException("POINT_OBSERVATION_NOT_FOUND", 404); }
}
