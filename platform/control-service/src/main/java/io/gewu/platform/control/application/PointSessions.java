package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.control.persistence.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.control.application.PartitionDelivery.Sink;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Input;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionTemplate;

/** 单机均温执行。委托身份只在当前进程内有效，重启必须显式恢复。观测读取不驱动执行。 */
public final class PointSessions implements AutoCloseable {
  private record Session(State state, String bearer) {}

  private final PointRuleMapper db;
  private final TransactionTemplate tx;
  private final PointProtection protection;
  private final KafkaAcquisitionSource source;
  private KafkaAcquisitionSource.Reader reader;
  private String readerOrigin;
  private final String topic;
  private final int batchSize;
  private final Map<Target, Sink> sinks;
  private final String space;
  private final Map<String, Session> active = new ConcurrentHashMap<>();
  private final Map<String, PartitionRun> local = new ConcurrentHashMap<>();

  public PointSessions(PointRuleMapper db, TransactionTemplate tx, PointProtection protection,
                       KafkaAcquisitionSource source, String topic, String space) {
    this(db, tx, protection, source, topic, space, Map.of());
  }

  public PointSessions(PointRuleMapper db, TransactionTemplate tx, PointProtection protection,
                       KafkaAcquisitionSource source, String topic, String space, Map<Target, Sink> sinks) {
    this(db, tx, protection, source, topic, space, sinks, 16);
  }

  public PointSessions(PointRuleMapper db, TransactionTemplate tx, PointProtection protection,
                       KafkaAcquisitionSource source, String topic, String space,
                       Map<Target, Sink> sinks, int batchSize) {
    // 取数和每个目标的交付都有上限，逐帧授权、日志事务和目标交付顺序保持不变。
    if (batchSize < 1 || batchSize > 32) throw new IllegalArgumentException("POINT_BATCH_SIZE_INVALID");
    this.batchSize = batchSize;
    this.sinks = Map.copyOf(sinks);
    this.db = db;
    this.tx = tx;
    this.protection = protection;
    this.source = source;
    this.topic = topic;
    this.space = space;
  }

  public void recover() {
    for (var body : db.runs(space)) {
      var state = ControlJson.read(body.getBytes(UTF_8), State.class);
      if (state.status() == Status.RUNNING) fence(state, "SESSION_EXPIRED");
    }
  }

  private PointRunObservations.Run describe(State state, Material material) {
    return PointProtection.run(state.scope(), state.operation() == null ? material.owner() : state.operation(),
        state.graph(), material.frozen(), material.snapshot(space));
  }

  void checkTargets(State state, Material material) {
    if (!sinks.isEmpty() && !sinks.keySet().containsAll(describe(state, material).running().targets())) {
      throw new RunStartException("TARGET_BINDING_UNAVAILABLE", 409);
    }
  }

  /** 调用者已锁定规则。直接重读事务日志，避免依赖尚未安装到内存的最后一帧。 */
  Segment seal(State state, Material candidate) {
    var current = new PartitionRun(state, false);
    var targets = describe(state, candidate).running().targets();
    for (var partition : current.partitions) {
      for (var status : partition.observe().deliveries()) {
        var progress = status.progress();
        if (progress.state() != ResultDelivery.State.ACKNOWLEDGED && !targets.contains(progress.delivery().target())) {
          throw new RunStartException("PREVIOUS_TARGET_UNSETTLED", 409);
        }
      }
    }
    var observed = current.control.observe();
    return new Segment(state.run().owner(), state.baseEpoch(), state.epoch(), observed.start(), observed.head());
  }

  void grant(State state) {
    var run = new PartitionRun(state, true);
    try (var control = run.control) {
      control.assign(state.epoch() - 1, control.head(), new Identity(state.worker()));
    }
  }

  void changed(State state, Action action, String bearer) {
    active.compute(state.graph(), (graph, previous) -> {
      if (previous != null && previous.state().revision() >= state.revision()) return previous;
      if (state.status() != Status.RUNNING) return null;
      var current = PointLifecycle.decode(db.state(space, graph), state.scope());
      if (current.revision() != state.revision()) return previous;
      if (action == Action.PUBLISH) return previous == null ? null : new Session(state, previous.bearer());
      return new Session(state, bearer);
    });
  }

  private void fence(State state, String reason) {
    var paused = state.pause(reason);
    tx.executeWithoutResult(status -> {
      if (db.lock(space, state.graph()) == state.revision()) {
        db.update(space, state.graph(), state.operation(), paused.revision(), ControlJson.write(paused));
      }
    });
    active.computeIfPresent(state.graph(), (key, session) ->
        session.state().revision() == state.revision() ? null : session);
  }

  private PartitionRun local(State state) {
    return local.compute(state.graph(), (key, run) ->
        run != null && run.state.revision() == state.revision() ? run : new PartitionRun(state, false));
  }

  /** 客户端只归串行驱动所有。规则全部退出、进度异常或容器销毁时释放，不由观测线程关闭。 */
  @Override public synchronized void close() {
    var current = reader;
    reader = null;
    readerOrigin = null;
    if (current != null) current.close();
  }

  public synchronized void advance() {
    if (active.isEmpty()) {
      close();
      return;
    }
    for (var session : active.values()) {
      var state = session.state();
      try {
        var cached = local.get(state.graph());
        if (cached != null && cached.state.revision() == state.revision() && cached.idle()) continue;
        if (PointLifecycle.decode(db.state(space, state.graph()), state.scope()).revision() != state.revision()) continue;
        var run = local(state);
        run.consume(session);
      } catch (RuntimeException failure) {
        local.remove(state.graph());
        String reason = failure instanceof RunStartException known ? known.code()
            : failure instanceof SecurityException ? "SCOPE_DENIED" : "POINT_PROGRESS_UNKNOWN";
        try {
          fence(state, reason);
        } finally {
          close();
        }
      }
    }
  }

  Map<String,Object> progress(State state) {
    return local(state).transferReport();
  }

  public List<Map<String,Object>> observations(String bearer, PointRunObservations.Scope location) {
    if (!space.equals(location.space())) return List.of();
    var scope = new Scope(location.tenant(), location.org(), space, location.service());
    boolean permitted;
    try {
      permitted = scope.equals(Scope.of(protection.authorize(bearer, space)));
    } catch (RunStartException denied) {
      permitted = false;
    }
    var rows = new ArrayList<Map<String,Object>>();
    for (var body : db.runs(space)) {
      var state = PointLifecycle.decode(body, scope);
      var partition = local(state);
      var row = partition.view.snapshot();
      row.put("transfer", partition.transferReport());
      for (var action : state.actions()) {
        if (action.transfer()) {
          row.put(action.name(), io.gewu.platform.control.domain.PointCompatibility.compare(
              state.run(), state.destination(action), space));
        }
      }
      row.put("instance", state.status().name());
      row.put("controlRevision", Long.toString(state.revision()));
      row.put("actions", permitted ? state.actions() : List.of());
      if (state.reason() != null) row.put("reason", "规则已暂停 · " + state.reason());
      rows.add(row);
    }
    return rows;
  }

  private final class PartitionRun implements PartitionCoordinator.Access {
    private final State state;
    private final PartitionCoordinator control;
    private final List<PartitionCoordinator> partitions = new ArrayList<>();
    private final PointRunView view;
    private final PointRunObservations.Run run;
    private final Map<Integer, Long> positions = new HashMap<>();
    private final DataStreamJsonCodec codec = new DataStreamJsonCodec();
    private PointGroup group;
    private Input accepted;
    private long expiry = Long.MAX_VALUE;
    private final PointDelivery delivery = new PointDelivery(System::nanoTime);
    private long lastPoll;
    private int idleMillis;

    boolean idle() {
      return idleMillis > 0 && System.nanoTime() - lastPoll < TimeUnit.MILLISECONDS.toNanos(idleMillis);
    }

    PartitionRun(State state, boolean granting) {
      this.state = state;
      var material = state.run();
      var snapshot = material.snapshot(space);
      this.run = describe(state, material);
      var release = run.running();
      var ref = snapshot.ref();
      var partition = new Partition(ref.spaceId(), new Identity(state.operation()), release.version(),
          new Identity(run.nodes().associate()), ref.groupId());
      var digest = PlanningFingerprint.of("point-group-mean-v1", List.of(List.of(ref, release.validityMillis())));
      var previous = state.previous();
      var start = previous == null ? new Boundary(partition, 0, 0, digest)
          : new Boundary(partition, 0, previous.end().nextPosition(),
              PlanningFingerprint.of("point-transfer-v1", List.of(digest, material.digest(),
                  previous.end().frameDigest(), previous.end().nextPosition(), previous.epoch())));
      this.control = new PartitionCoordinator(start, this, new PointPartitionJournal(db, tx, state), state.baseEpoch());
      // 首次接管还没有可观察的许可，只有控制决定提交后才能创建读投影。
      if (granting) {
        view = null;
        return;
      }
      var published = state.published();
      var latest = PointProtection.run(state.scope(), published.owner(), state.graph(), published.frozen(),
          published.snapshot(space)).running();
      if (control.owner() == null || control.owner().permit().ownerEpoch() != state.epoch()
          || !control.owner().worker().value().equals(state.worker())) {
        throw new RunStartException("POINT_OWNER_UNKNOWN", 409);
      }

      // 封存段按原许可和前驱逐帧校验，只恢复贡献及来源游标，不重新执行算子或生成输出。
      group = new PointGroup(snapshot, release.validityMillis());
      for (var segment : state.history()) {
        var archived = new PartitionCoordinator(segment.start(), new SettlementAccess(segment),
            new PointPartitionJournal(db, tx, state, segment.journal()), segment.baseEpoch());
        if (!archived.head().equals(segment.end()) || archived.owner().permit().ownerEpoch() != segment.epoch()
            || segment.start().nextPosition() != group.state().sequence()) {
          throw new RunStartException("POINT_BOUNDARY_MISMATCH", 409);
        }
        restore(archived);
        partitions.add(archived);
      }
      this.view = new PointRunView(run, control, () -> latest, previous == null ? null : start, group.state().latest());
      restore(control);
      partitions.add(control);
    }

    private void restore(PartitionCoordinator journal) {
      for (long n = 1; n <= journal.head().commitSeq(); n++) {
        var update = journal.committed(n).update();
        var sample = WorkerPreparationCodec.read(PartitionUpdate.decode(update.delta()), PointGroup.Sample.class);
        var trigger = update.input().trigger();
        if (sample.position() != trigger.offset() || sample.partition() != trigger.sourcePartition()
            || sample.position() < positions.getOrDefault(sample.partition(), 0L)
            || !trigger.sourceInstance().equals(run.running().snapshot().stream().ref().sourceInstanceId())) {
          throw new RunStartException("POINT_SOURCE_MISMATCH", 409);
        }
        group.replace(group.restore(sample));
        positions.put(sample.partition(), sample.position() + 1);
      }
    }

    // 旧版只有交付结算权。当前会话复核目标许可，日志层禁止向旧段追加计算和授权。
    private final class SettlementAccess implements PartitionCoordinator.Access {
      private final Segment segment;
      SettlementAccess(Segment segment) { this.segment = segment; }
      public boolean canRead(Identity worker, Partition partition) {
        return segment.end().partition().equals(partition) && state.operation().equals(partition.runScope().value());
      }
      public boolean canWrite(Identity worker, Permit permit) {
        return state.status() == Status.RUNNING && permit.ownerEpoch() == segment.epoch()
            && System.currentTimeMillis() < expiry;
      }
      public Input accepted(Boundary predecessor) { return null; }
    }

    Map<String,Object> transferReport() {
      var rows = new ArrayList<Map<String,Object>>();
      for (int i = 0; i < state.history().size(); i++) {
        var segment = state.history().get(i);
        var end = segment.end();
        var deliveries = partitions.get(i).observe().deliveries().stream()
            .map(item -> PointRunView.deliveryIdentity(item)).toList();
        rows.add(Map.of("version", end.partition().version().value(), "epoch", Long.toString(segment.epoch()),
            "commitSeq", Long.toString(end.commitSeq()), "nextPosition", Long.toString(end.nextPosition()),
            "frameDigest", end.frameDigest().value(), "deliveries", deliveries));
      }
      var head = control.head();
      return Map.of("segments", rows, "commitSeq", Long.toString(head.commitSeq()),
          "nextPosition", Long.toString(head.nextPosition()), "frameDigest", head.frameDigest().value());
    }

    @Override public boolean canRead(Identity worker, Partition partition) {
      return worker.value().equals(state.worker()) && state.operation().equals(partition.runScope().value());
    }

    @Override public boolean canWrite(Identity worker, Permit permit) {
      return state.status() == Status.RUNNING && state.epoch() == permit.ownerEpoch()
          && state.worker().equals(worker.value()) && System.currentTimeMillis() < expiry;
    }

    @Override public Input accepted(Boundary predecessor) { return accepted; }

    private void verify(Session session) {
      var actor = protection.authorize(session.bearer(), space);
      if (!Scope.of(actor).equals(state.scope())) throw new SecurityException();
      var proof = protection.check(session.bearer(), actor, state.run(), PointProtection.Check.ACTIVE);
      if (!proof.workerId().equals(state.worker()) || !proof.sessionId().equals(state.session())) {
        throw new RunStartException("WORKER_SESSION_CHANGED", 409);
      }
      expiry = actor.validUntilMillis();
    }

    void consume(Session session) {
      verify(session);
      var snapshot = run.running().snapshot();
      String sourceId = snapshot.stream().ref().sourceInstanceId().value();
      // 同名主题重建后不能复用旧来源的预取缓存。每轮仍向 broker 核对实际来源。
      if (!sourceId.equals(readerOrigin)) {
        close();
        reader = source.open(batchSize);
        readerOrigin = sourceId;
      }
      var origin = reader.inspect(topic);
      if (!origin.sourceInstanceId().equals(sourceId)) throw new RunStartException("SOURCE_INSTANCE_CHANGED", 409);

      boolean received = false;
      for (int partition : origin.partitions()) {
        // 规则行锁覆盖本次有界取数，暂停回执返回后旧任务不能再取下一批。
        var batch = tx.execute(status -> {
          if (db.lock(space, state.graph()) != state.revision()) throw conflict();
          return reader.sample(topic, sourceId, partition, positions.getOrDefault(partition, 0L));
        });
        received |= !batch.isEmpty();
        for (var sample : batch) {
          long offset = Long.parseLong(sample.position());
          var readings = codec.parse(snapshot.stream(), partition, offset, sample.rawJson());
          if (snapshot.bindings().values().stream().anyMatch(b -> b.deviceId().equals(readings.get(0).deviceId()))) {
            var copy = group.copy();
            var head = control.head();
            var update = PointUpdate.freeze(head.partition(), head.nextPosition(), sample.rawJson().getBytes(UTF_8),
                copy.evaluate(readings), run.running().targets());

            // 取数后撤权也必须拦截。先复核当前授权，再由日志事务锁定原修订和持有代次。
            verify(session);
            accepted = update.input();
            var grant = control.owner();
            control.submit(grant.worker(), update.prepare(grant.permit(), head));
            group = copy;
          }
          positions.put(partition, offset + 1);
        }
      }
      boolean advanced = delivery.drain(partitions, run.running().targets(), sinks, batchSize, () -> verify(session));
      // 空轮逐步退让，降低无输入时的远程鉴权和元数据请求频率。有进展立即恢复快轮。
      idleMillis = received || advanced ? 0 : Math.min(500, Math.max(40, idleMillis * 2));
      lastPoll = System.nanoTime();
    }
  }
}
