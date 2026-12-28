package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.PointRunObservations.Scope;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.control.domain.StageProgress.Signal;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

import static io.gewu.platform.control.application.PointRunObservations.*;

/** 运行宿主登记已核实的截面。只缓存有界概况，原事件及回执仍归宿主所有，浏览器不能登记或推进运行。 */
public final class StageObservations {
  /** 只读已固定的证据，不得启动采集、触发交付或补确认。角色集合覆盖原值和派生值。 */
  public interface Archive {
    WorkbenchObservation window(Context context, Branch branch);
    Target attempt(AttemptRef original);
  }

  /** 固定宿主按原登记核验运行门、来源节点和成员归属；只允许在限时窗口内按次读取。 */
  public interface Sampler {
    Captured sample(StageProgress.Window original);
  }
  public record Captured(StageProgress.Window original, DiagnosticCapture.Sample sample) {}

  private record Key(Scope scope, String runId) {}
  private record Stream(String stage, String partition, String source, String object, String node, Branch branch) {
    static Stream of(StageProgress point) {
      var ctx = point.window().context();
      return new Stream(point.compute().stageId(), point.compute().partitionId(), ctx.sourceId(),
          ctx.objectId(), ctx.nodeId(), point.window().branch());
    }
  }
  public record Entry(String sequence, StageProgress progress, Set<Signal> signals) {}
  public record Page(List<Entry> items, String nextAfter, boolean hasMore, boolean truncated) {}

  private final Map<Key, Registration> runs = new ConcurrentHashMap<>();
  private final AtomicLong sequence = new AtomicLong();
  private final BiFunction<String, String, Viewer> authorize;
  private final DiagnosticCapture captures;

  StageObservations(BiFunction<String, String, Viewer> authorize, DiagnosticCapture captures) {
    this.authorize = authorize;
    this.captures = captures;
  }

  public Registration track(Scope scope, GraphRef graph, String runId, String version,
                            Set<String> roles, Archive archive) {
    return track(scope, graph, runId, version, roles, archive, null);
  }

  public synchronized Registration track(Scope scope, GraphRef graph, String runId, String version,
                                         Set<String> roles, Archive archive, Sampler sampler) {
    new Identity(runId);
    new Identity(version);
    if (!scope.space().equals(graph.spaceId()) || RunStart.isDebugIdentity(runId) || roles.size() > 32)
      throw new IllegalArgumentException("INVALID_OBSERVATION_SCOPE");
    roles.forEach(Identity::new);
    var key = new Key(scope, runId);
    var registration = new Registration(key, graph, version, Set.copyOf(roles), archive, sampler);
    if (runs.size() >= 128) throw new RunStartException("OBSERVATION_LIMIT", 503);
    if (runs.putIfAbsent(key, registration) != null) throw new IllegalStateException("RUN_ALREADY_TRACKED");
    return registration;
  }

  public final class Registration implements AutoCloseable {
    private final Key key;
    private final GraphRef graph;
    private final String version;
    private final Set<String> roles;
    private final Archive archive;
    private final Sampler sampler;
    private final Deque<Entry> history = new ArrayDeque<>();
    private long droppedThrough;
    private volatile java.util.function.Supplier<List<StageProgress>> pending;
    private volatile java.util.function.BooleanSupplier current = () -> true;

    void guard(java.util.function.BooleanSupplier current) { this.current = Objects.requireNonNull(current); }

    void pending(java.util.function.Supplier<List<StageProgress>> read) { pending = read; }

    private Registration(Key key, GraphRef graph, String version, Set<String> roles, Archive archive, Sampler sampler) {
      this.key = key;
      this.graph = graph;
      this.version = version;
      this.roles = roles;
      this.archive = archive;
      this.sampler = sampler;
    }

    /** 同一次观察重放不增加点数，异文拒绝。保留原时刻，不按页面轮询时间改写。 */
    public synchronized void record(StageProgress progress) {
      requireCurrent();
      var window = progress.window();
      var context = window.context();
      if (!graph.equals(context.graph()) || !key.runId().equals(context.runId())
          || !version.equals(progress.compute().version()) || context.observedAtMillis() > System.currentTimeMillis())
        throw new IllegalArgumentException("RUN_PROGRESS_MISMATCH");
      for (var item : history) {
        var previous = item.progress().window();
        if (previous.context().equals(context) && previous.branch() == window.branch()) {
          if (!item.progress().equals(progress)) throw new IllegalArgumentException("EVENT_EVIDENCE_CONFLICT");
          return;
        }
      }
      if (WorkerPreparationCodec.write(progress).getBytes(StandardCharsets.UTF_8).length > 32_768)
        throw new RunStartException("OBSERVATION_LIMIT", 503);

      history.addLast(new Entry(Long.toString(sequence.incrementAndGet()), progress,
          Collections.unmodifiableSet(progress.signals())));
      if (history.size() > 128) droppedThrough = Long.parseLong(history.removeFirst().sequence());
    }

    private Page page(long after, int limit) {
      // 轮询只返回当前截面，不向已结清历史追加瞬态条目。远程读取不能占用注销锁。
      var read = pending;
      if (read == null) return settled(after, limit);
      synchronized (this) {
        if (after != 0 && !history.isEmpty() && Long.parseLong(history.getLast().sequence()) > after)
          return settled(after, limit);
      }
      var points = read.get();
      for (var point : points) {
        var context = point.window().context();
        if (!graph.equals(context.graph()) || !key.runId().equals(context.runId())
            || !version.equals(point.compute().version()) || context.observedAtMillis() > System.currentTimeMillis())
          throw missing();
        if (WorkerPreparationCodec.write(point).getBytes(StandardCharsets.UTF_8).length > 32_768)
          throw new RunStartException("OBSERVATION_LIMIT", 503);
      }

      // 同一批分页复用序号。下一次首屏只保留新截面，绝不把已领取的责任累计到新读数。
      synchronized (this) {
        if (runs.get(key) != this) throw missing();
        history.clear();
        if (points.isEmpty()) throw missing();
        for (var point : points) {
          history.addLast(new Entry(Long.toString(sequence.incrementAndGet()), point,
              Collections.unmodifiableSet(point.signals())));
        }
        return settled(after, limit);
      }
    }

    private synchronized Page settled(long after, int limit) {
      var entries = history.stream().filter(e -> Long.parseLong(e.sequence()) > after).limit(limit + 1L).toList();
      var items = entries.subList(0, Math.min(limit, entries.size()));
      var next = items.isEmpty() ? Long.toString(after) : items.get(items.size() - 1).sequence();
      return new Page(items, next, entries.size() > limit, after < droppedThrough);
    }

    private synchronized List<Entry> snapshot() { return List.copyOf(history); }

    /** 各分区和对象独立收敛，健康端的新事件不能清除另一端的未决提示。 */
    private synchronized Collection<Entry> latest() {
      var result = new HashMap<Stream, Entry>();
      for (var item : history) {
        var key = Stream.of(item.progress());
        var prior = result.get(key);
        if (prior == null || prior.progress().window().context().observedAtMillis()
            <= item.progress().window().context().observedAtMillis()) result.put(key, item);
      }
      return result.values();
    }

    private void requireCurrent() {
      if (runs.get(key) != this) throw missing();
      if (!current.getAsBoolean()) {
        close();
        throw missing();
      }
      if (runs.get(key) != this) throw missing();
    }

    @Override public synchronized void close() {
      if (runs.remove(key, this) && captures != null) captures.invalidate(key.scope(), key.runId());
      history.clear();
    }
  }

  /** 只有未登记的旧运行可交回原采样宿主。命中后禁止降级或按同名新事件取值。 */
  DiagnosticCapture.Sample capture(Scope scope, DiagnosticCapture.Target target) {
    var registration = runs.get(new Key(scope, target.operationId()));
    if (registration == null) return null;
    if (registration.sampler == null || !target.runScope().equals(target.operationId())
        || !registration.graph.graphId().equals(target.graphId()) || !registration.version.equals(target.version()))
      throw missing();
    if (registration.roles.isEmpty()) throw denied();
    registration.roles.forEach(captures::requireField);

    var matches = registration.latest().stream().map(Entry::progress).filter(item -> {
      var context = item.window().context();
      return target.groupId().equals(context.objectId()) && target.nodeId().equals(context.nodeId())
          && target.eventId().equals(context.eventId());
    }).toList();
    if (matches.size() != 1 || !matches.get(0).compute().ownerEpoch().equals(target.ownerEpoch())) throw missing();
    var original = matches.get(0).window();
    registration.requireCurrent();

    var captured = registration.sampler.sample(original);
    registration.requireCurrent();
    if (captured == null || !original.equals(captured.original())
        || registration.latest().stream().noneMatch(item -> item.progress().equals(matches.get(0)))) throw missing();
    if (!registration.roles.containsAll(captured.sample().row().values().keySet())) throw denied();
    return captured.sample();
  }

  public Page progress(String bearer, String space, String run, long after, int limit) {
    if (after < 0 || limit < 1 || limit > 16) throw new RunStartException("INVALID_OBSERVATION_QUERY", 400);
    return read(bearer, space, run, false, registration -> registration.page(after, limit));
  }

  /** 首页只显示最新截面中的诊断入口，详细进度保留完整序列。 */
  public Home alert(String bearer, String space) {
    var viewer = authorize.apply(bearer, space);
    var scope = scope(viewer, space);
    Entry latest = null;
    Registration owner = null;
    for (var registration : runs.values()) {
      if (!registration.key.scope().equals(scope)) continue;
      for (var entry : registration.latest()) {
        if (entry.signals().isEmpty()) continue;
        if (latest == null || entry.progress().window().context().observedAtMillis()
            > latest.progress().window().context().observedAtMillis()) {
          latest = entry;
          owner = registration;
        }
      }
    }
    if (latest == null) throw missing();

    recheck(bearer, space, viewer);
    owner.requireCurrent();
    var impact = latest.signals().stream().map(Signal::description).toList();
    return new Home(latest.progress().window().context(), String.join("，", impact), "OPEN_NODE");
  }

  public WorkbenchObservation window(String bearer, String space, String run, String event, long start,
                                     Branch branch, Long observedAt) {
    return read(bearer, space, run, true, registration -> {
      var matches = registration.snapshot().stream().map(e -> e.progress().window()).filter(window -> {
        var context = window.context();
        return window.branch() == branch && event.equals(context.eventId()) && start == context.startMillis()
            && (observedAt == null || context.observedAtMillis() == observedAt);
      }).toList();
      if (matches.isEmpty()) throw missing();
      if (matches.size() != 1) throw new RunStartException("AMBIGUOUS_OBSERVATION", 409);

      var original = matches.get(0);
      var evidence = registration.archive.window(original.context(), branch);
      if (evidence == null || !original.equals(StageProgress.Window.of(evidence))) throw missing();
      if (evidence.samples().size() > 128 || evidence.members().size() > 128)
        throw new RunStartException("OBSERVATION_LIMIT", 503);
      return evidence;
    });
  }

  public Target attempt(String bearer, AttemptRef ref) {
    return read(bearer, ref.spaceId(), ref.runId(), false, registration -> {
      var pinned = registration.snapshot().stream().flatMap(e -> e.progress().window().attempts().stream())
          .filter(t -> t.original().equals(ref)).toList();
      if (pinned.isEmpty()) throw missing();
      var last = pinned.get(pinned.size() - 1);
      // 迟到的未知不能覆盖同一尝试已经核实的确认。互相矛盾的确认也不能任选其一。
      var confirmed = pinned.stream().filter(t -> t.receipt() == Delivery.CONFIRMED).distinct().toList();
      if (confirmed.size() > 1 || pinned.stream().anyMatch(t -> t.sendCount() != last.sendCount()))
        throw new RunStartException("ATTEMPT_EVIDENCE_CONFLICT", 409);
      if (!confirmed.isEmpty()) return confirmed.get(0);
      if (registration.archive == null) return last;
      if (last.allowedAction() != Permission.LOOKUP_ATTEMPT) throw denied();

      var result = registration.archive.attempt(ref);
      if (result == null || !ref.equals(result.original()) || result.sendCount() != last.sendCount()
          || result.confirmedAtMillis() != null && result.confirmedAtMillis() > System.currentTimeMillis())
        throw new RunStartException("ATTEMPT_EVIDENCE_UNKNOWN", 503);
      return result;
    });
  }

  /** 远程读取可能跨越撤权、换主或注销。返回前复核原调用人、空间、服务和字段授权。 */
  private <T> T read(String bearer, String space, String run, boolean sensitive, Function<Registration, T> action) {
    var viewer = authorize.apply(bearer, space);
    var registration = runs.get(new Key(scope(viewer, space), run));
    if (registration == null) throw missing();
    registration.requireCurrent();
    if (sensitive) requireFields(bearer, viewer, registration);

    var result = action.apply(registration);

    if (sensitive) requireFields(bearer, viewer, registration);
    recheck(bearer, space, viewer);
    registration.requireCurrent();
    return result;
  }

  private void requireFields(String bearer, Viewer viewer, Registration registration) {
    if (captures == null || registration.archive == null || registration.roles.isEmpty()
        || !captures.allowed(bearer, viewer)) throw denied();
    registration.roles.forEach(captures::requireField);
  }

  private void recheck(String bearer, String space, Viewer viewer) {
    var current = authorize.apply(bearer, space);
    if (!scope(viewer, space).equals(scope(current, space)) || !viewer.actorId().equals(current.actorId()))
      throw denied();
  }

  private static RunStartException denied() { return new RunStartException("SCOPE_DENIED", 403); }
}
