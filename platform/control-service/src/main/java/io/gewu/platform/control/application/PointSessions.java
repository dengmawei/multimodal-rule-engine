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
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Input;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.transaction.support.TransactionTemplate;

/** 单机均温执行。委托身份只在当前进程内有效，重启必须显式恢复。观测读取不驱动执行。 */
public final class PointSessions {
  private record Session(State state, String bearer) {}

  private final PointRuleMapper db;
  private final TransactionTemplate tx;
  private final PointProtection protection;
  private final KafkaAcquisitionSource source;
  private final String topic;
  private final String space;
  private final Map<String, Session> active = new ConcurrentHashMap<>();
  private final Map<String, PartitionRun> local = new ConcurrentHashMap<>();

  public PointSessions(PointRuleMapper db, TransactionTemplate tx, PointProtection protection,
                       KafkaAcquisitionSource source, String topic, String space) {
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

  public void advance() {
    for (var session : active.values()) {
      var state = session.state();
      try {
        if (PointLifecycle.decode(db.state(space, state.graph()), state.scope()).revision() != state.revision()) continue;
        var run = local(state);
        run.consume(session);
      } catch (RuntimeException failure) {
        local.remove(state.graph());
        String reason = failure instanceof RunStartException known ? known.code()
            : failure instanceof SecurityException ? "SCOPE_DENIED" : "POINT_PROGRESS_UNKNOWN";
        fence(state, reason);
      }
    }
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
      var row = local(state).view.snapshot();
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
    private final PointRunView view;
    private final PointRunObservations.Run run;
    private final Map<Integer, Long> positions = new HashMap<>();
    private final DataStreamJsonCodec codec = new DataStreamJsonCodec();
    private PointGroup group;
    private Input accepted;
    private long expiry = Long.MAX_VALUE;

    PartitionRun(State state, boolean granting) {
      this.state = state;
      var material = state.run();
      var snapshot = material.snapshot(space);
      this.run = PointProtection.run(state.scope(), material.owner(), state.graph(), material.frozen(), snapshot);
      var release = run.running();
      var ref = snapshot.ref();
      var partition = new Partition(ref.spaceId(), new Identity(state.operation()), release.version(),
          new Identity(run.nodes().associate()), ref.groupId());
      var digest = PlanningFingerprint.of("point-group-mean-v1", List.of(List.of(ref, release.validityMillis())));
      var start = new Boundary(partition, 0, 0, digest);
      this.control = new PartitionCoordinator(start, this, new PointPartitionJournal(db, tx, state));
      // 首次接管还没有可观察的许可，只有控制决定提交后才能创建读投影。
      if (granting) {
        view = null;
        return;
      }
      var published = state.published();
      var latest = PointProtection.run(state.scope(), published.owner(), state.graph(), published.frozen(),
          published.snapshot(space)).running();
      this.view = new PointRunView(run, control, () -> latest);

      // 只从已提交增量恢复泵贡献和各来源位置，不能由浏览器或消费组的游标覆盖。
      group = new PointGroup(snapshot, release.validityMillis());
      for (long n = 1; n <= control.head().commitSeq(); n++) {
        var update = control.committed(n).update();
        var sample = WorkerPreparationCodec.read(PartitionUpdate.decode(update.delta()), PointGroup.Sample.class);
        group.replace(group.restore(sample));
        positions.put(sample.partition(), sample.position() + 1);
      }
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
      var origin = source.inspect(topic);
      if (!origin.sourceInstanceId().equals(sourceId)) throw new RunStartException("SOURCE_INSTANCE_CHANGED", 409);

      for (int partition : origin.partitions()) {
        // 规则行锁覆盖本次有界取数，暂停回执返回后旧任务不能再取下一批。
        var batch = tx.execute(status -> {
          if (db.lock(space, state.graph()) != state.revision()) throw conflict();
          return source.sample(topic, sourceId, partition, positions.getOrDefault(partition, 0L), 16);
        });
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
    }
  }
}
