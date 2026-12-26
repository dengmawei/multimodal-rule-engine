package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.PointCompatibility;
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
  private record Receipt(String sourceId, long at) {}
  private volatile Receipt latest;

  /** 单空间单主题的最后一批非空 Kafka 取数。只表示收到原文，解析和计算有独立回执。 */
  public Long lastReceived(String requestedSpace, String sourceId) {
    var receipt = latest;
    return space.equals(requestedSpace) && receipt != null && receipt.sourceId().equals(sourceId)
        ? receipt.at() : null;
  }
  private final String topic;
  private final int batchSize;
  private final int backlogLimit;
  private final PointDelivery delivery;
  private volatile boolean closed;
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
    this(db, tx, protection, source, topic, space, sinks, batchSize, 4, 32, 128);
  }

  public PointSessions(PointRuleMapper db, TransactionTemplate tx, PointProtection protection,
                       KafkaAcquisitionSource source, String topic, String space,
                       Map<Target, Sink> sinks, int batchSize, int concurrency, int capacity, int backlogLimit) {
    if (backlogLimit < 32 || backlogLimit > 65536) {
      throw new IllegalArgumentException("POINT_DELIVERY_BACKLOG_INVALID");
    }
    this.backlogLimit = backlogLimit;
    this.delivery = new PointDelivery(System::nanoTime, concurrency, capacity);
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
  Segment seal(State state, Material candidate, Action action) {
    var current = new PartitionRun(state, false);
    var targets = describe(state, candidate).running().targets();
    for (var partition : current.partitions) {
      for (var status : partition.observe().deliveries()) {
        var progress = status.progress();
        // 核对页打开后仍可能丢失回执。逆向交接必须等原尝试查清，正向保留目标时仍可移交旧责任。
        if (action == Action.ROLLBACK && progress.state() == ResultDelivery.State.UNKNOWN) {
          throw new RunStartException("PREVIOUS_TARGET_UNSETTLED", 409);
        }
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
    // 迟到的观测不得替换新修订的可写索引，否则同一修订可能出现两个日志追加者。
    var current = local.compute(state.graph(), (key, run) ->
        run != null && run.state.revision() >= state.revision() ? run : new PartitionRun(state, false));
    return current.state.revision() == state.revision() ? current : new PartitionRun(state, false);
  }

  /** 客户端只归串行驱动所有。规则全部退出、进度异常或容器销毁时释放，不由观测线程关闭。 */
  @Override public synchronized void close() {
    closed = true;
    delivery.close();
    closeReader();
  }

  private void closeReader() {
    var current = reader;
    reader = null;
    readerOrigin = null;
    if (current != null) current.close();
  }

  /** 只扫描由取数端完成首次核源的实例。观测端创建的读投影不能触发交付。 */
  public void dispatch() {
    if (closed || sinks.isEmpty()) return;
    var ready = new ArrayList<PointDelivery.Work>();
    for (var session : active.values()) {
      var state = session.state();
      var run = local.get(state.graph());
      if (run == null || run.state.revision() != state.revision() || !run.verifiedSource) continue;
      try {
        run.collect(session, ready);
      } catch (RuntimeException failure) {
        fail(state, failure);
      }
    }
    delivery.schedule(ready);
  }

  private void fail(State state, RuntimeException failure) {
    String reason = failure instanceof RunStartException known ? known.code()
        : failure instanceof SecurityException ? "SCOPE_DENIED" : "POINT_PROGRESS_UNKNOWN";
    fence(state, reason);
    local.computeIfPresent(state.graph(), (key, run) -> run.state.revision() == state.revision() ? null : run);
  }

  public synchronized void advance() {
    if (closed) return;
    if (active.isEmpty()) {
      closeReader();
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
        try {
          fail(state, failure);
        } finally {
          closeReader();
        }
      }
    }
  }

  Map<String,Object> progress(State state) {
    return local(state).transferReport();
  }

  /** 只查原操作对应的运行和冻结绑定。网络读取后再次核对控制修订，禁止查新目标替代旧责任。 */
  Map<String,String> inspect(PointRunObservations.Scope location, String operation, Map<String,String> query) {
    if (!space.equals(location.space())) return null;
    var body = db.byOperation(space, operation);
    if (body == null) return null;

    var scope = new Scope(location.tenant(), location.org(), space, location.service());
    var state = PointLifecycle.decode(body, scope);
    if (!operation.equals(state.operation())) throw PointRunObservations.missing();
    var result = PointRunObservations.lookup(local(state).view, sinks, query);
    if (!body.equals(db.byOperation(space, operation))) throw PointRunObservations.missing();
    return result;
  }

  // 逆向差异只比较实际运行与上一次封存版本，不能用最新发布替代回退目标。
  PointCompatibility comparison(State state, Action action) {
    var destination = state.destination(action);
    var report = PointCompatibility.compare(state.run(), destination, space);
    if (!report.compatible()) return report;
    var changes = local(state).run.running().changes(describe(state, destination).running());
    return new PointCompatibility(report.from(), report.to(), report.affected(), changes);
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
          row.put(action.name(), comparison(state, action));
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

  /** 只读分区证据，按观测时的精确帧号读取，不使用另一次读取的最新头。 */
  static Map<String, Object> partitionProgress(PartitionCoordinator control, PartitionCoordinator.Observation observed) {
    var head = observed.head();
    var progress = new LinkedHashMap<String, Object>();
    progress.put("stageId", head.partition().stageId().value());
    progress.put("partitionId", head.partition().partitionId().value());
    progress.put("startPosition", Long.toString(observed.start().nextPosition()));
    progress.put("nextPosition", Long.toString(head.nextPosition()));
    progress.put("commitSeq", Long.toString(head.commitSeq()));
    progress.put("frameDigest", head.frameDigest().value());
    if (head.commitSeq() > 0) {
      var last = control.committed(head.commitSeq()).frame();
      progress.put("lastPosition", Long.toString(last.input().position()));
      progress.put("stateOnly", last.outbox().isEmpty());
    }
    return progress;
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
    // 取数和不同目标各持有本次授权期限，慢请求不能借用其它线程续期后的身份。
    private final ThreadLocal<Long> expiry = new ThreadLocal<>();
    private final boolean granting;
    private volatile boolean verifiedSource;
    private long lastPoll;
    private int idleMillis;

    boolean idle() {
      return idleMillis > 0 && System.nanoTime() - lastPoll < TimeUnit.MILLISECONDS.toNanos(idleMillis);
    }

    PartitionRun(State state, boolean granting) {
      this.state = state;
      this.granting = granting;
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
            && authorized();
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
      // 同一观测内取提交头和队首责任。仅状态帧由原帧证明，不能根据待交付列表为空推断。
      var observed = control.observe();
      var head = observed.head();
      return Map.of("segments", rows, "commitSeq", Long.toString(head.commitSeq()),
          "partitions", List.of(partitionProgress(control, observed)),
          "deliveries", observed.deliveries().stream().map(PointRunView::deliveryIdentity).toList(),
          "nextPosition", Long.toString(head.nextPosition()), "frameDigest", head.frameDigest().value());
    }

    @Override public boolean canRead(Identity worker, Partition partition) {
      return worker.value().equals(state.worker()) && state.operation().equals(partition.runScope().value());
    }

    @Override public boolean canWrite(Identity worker, Permit permit) {
      return state.status() == Status.RUNNING && state.epoch() == permit.ownerEpoch()
          && state.worker().equals(worker.value()) && authorized();
    }

    @Override public Input accepted(Boundary predecessor) { return accepted; }

    private void verify(Session session) {
      var actor = protection.authorize(session.bearer(), space);
      if (!Scope.of(actor).equals(state.scope())) throw new SecurityException();
      var proof = protection.check(session.bearer(), actor, state.run(), PointProtection.Check.ACTIVE);
      if (!proof.workerId().equals(state.worker()) || !proof.sessionId().equals(state.session())) {
        throw new RunStartException("WORKER_SESSION_CHANGED", 409);
      }
      expiry.set(actor.validUntilMillis());
    }

    private boolean authorized() {
      var until = expiry.get();
      return !closed && (granting || until != null && System.currentTimeMillis() < until);
    }

    void collect(Session session, List<PointDelivery.Work> ready) {
      for (var target : run.running().targets()) {
        var key = new PointDelivery.Key(state.graph(), target.targetId());
        for (var partition : partitions) {
          var head = partition.pending(key.target());
          if (head == null) continue;
          if (head.hold() == PartitionDelivery.Hold.NONE) {
            ready.add(new PointDelivery.Work(key, () -> deliver(session, key)));
          }
          break;
        }
      }
    }

    private void deliver(Session session, PointDelivery.Key key) {
      try {
        delivery.drain(key, partitions, sinks, batchSize, () -> {
          if (closed || active.get(state.graph()) != session) throw conflict();
          verify(session);
        }, () -> tx.executeWithoutResult(status -> {
          // 与暂停、恢复和换版在同一规则行上裁定出网许可。网络等待不持有行锁。
          if (db.lock(space, state.graph()) != state.revision() || !authorized()) throw conflict();
        }));
      } catch (RuntimeException failure) {
        if (!closed && active.get(state.graph()) == session) fail(state, failure);
      } finally {
        expiry.remove();
      }
    }

    private boolean hasCapacity() {
      if (sinks.isEmpty()) return true;
      // 每个输入至多为每个目标产生一笔。整批预留空间，不截断已取回的数据。
      for (var target : run.running().targets()) {
        long outstanding = partitions.stream().mapToLong(p -> p.outstanding(target.targetId())).sum();
        if (outstanding + batchSize > backlogLimit) return false;
      }
      return true;
    }

    void consume(Session session) {
      try {
        poll(session);
      } finally {
        expiry.remove();
      }
    }

    private void poll(Session session) {
      verify(session);
      var snapshot = run.running().snapshot();
      String sourceId = snapshot.stream().ref().sourceInstanceId().value();
      // 同名主题重建后不能复用旧来源的预取缓存。每轮仍向 broker 核对实际来源。
      if (!sourceId.equals(readerOrigin)) {
        closeReader();
        reader = source.open(batchSize);
        readerOrigin = sourceId;
      }
      var origin = reader.inspect(topic);
      if (!origin.sourceInstanceId().equals(sourceId)) throw new RunStartException("SOURCE_INSTANCE_CHANGED", 409);

      verifiedSource = true;
      boolean received = false;
      for (int partition : origin.partitions()) {
        if (!hasCapacity()) break;

        // 规则行锁覆盖本次有界取数，暂停回执返回后旧任务不能再取下一批。
        var batch = tx.execute(status -> {
          if (db.lock(space, state.graph()) != state.revision()) throw conflict();
          return reader.sample(topic, sourceId, partition, positions.getOrDefault(partition, 0L));
        });
        if (!batch.isEmpty()) {
          latest = new Receipt(sourceId, System.currentTimeMillis());
          received = true;
        }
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
            // 已提交的计算不受诊断失败影响。丢弃本次历史点，实时读取仍从日志核对。
            try {
              view.sample(grant, control.head());
            } catch (RuntimeException unavailable) {
              org.slf4j.LoggerFactory.getLogger(PointSessions.class).warn("POINT_HISTORY_UNAVAILABLE");
            }
          }
          positions.put(partition, offset + 1);
        }
      }
      // 空轮逐步退让，降低无输入时的远程鉴权和元数据请求频率。有进展立即恢复快轮。
      idleMillis = received ? 0 : Math.min(500, Math.max(40, idleMillis * 2));
      lastPoll = System.nanoTime();
    }
  }
}
