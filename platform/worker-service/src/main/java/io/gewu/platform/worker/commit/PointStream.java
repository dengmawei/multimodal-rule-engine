package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;

/**
 * 单分区点流。索引只随 Kafka 确认头推进，由日志锁保护，接管时按原批重建。
 * 同一批内的后一步可见前一步候选，外部读者只能看到完整的已提交批。
 */
public final class PointStream {
  public record Binding(Identity target, BusinessPointKey point, Revision revision, Identity node,
                        String field, long validMillis, Set<BusinessPointKey> upstream) {
    public Binding {
      List.of(target, point, revision, node);
      new Identity(field);
      upstream = Set.copyOf(upstream);
      if (validMillis < 1 || upstream.stream().anyMatch(p -> !point.spaceId().equals(p.spaceId())))
        throw new IllegalArgumentException("POINT_BINDING_INVALID");
    }
  }

  /** 宿主核验已决定的发布、实时运行门和原订阅的读范围。拒绝或结果未知须抛错。 */
  public interface Access {
    void requireWrite(Permit owner, Binding binding);
    void requireRead(Permit owner, Binding binding, Identity subscriber);
  }

  public enum State { MISSING, VALID, EXPIRED, INVALIDATED }
  public record Initial(Boundary at, long startAfter, State state, String sampleTime, String value,
                        String invalidReason, BusinessPointKey cause) {}
  public record Page(Boundary at, long head, List<PointEvent> events) {}

  private record Publication(String objectId, String nodeId, String outputId, String updateId,
                             String kind, TimestampValue eventTime, TimestampValue resultTime,
                             Map<String, TimestampValue> fieldTimes, Map<String, JsonNode> fields,
                             Map<String, String> units, String invalidReason, BusinessPointKey cause) {}
  private record Route(Identity target, Identity asset) {}
  private record Item(long batch, PointEvent event) {}
  private static final Identity SLOT = new Identity("point-latest-v1");
  private static final Identity CLOCK = new Identity("point-expiry-v1");
  private static final Identity LATE = new Identity("resident-point-late-v1");
  public record Late(String original, long checkedAt) {}
  private final PartitionJournal journal;
  private volatile Permit owner;

  // 只由已核对同一写点及绑定的原分区日志在换权时调用。
  void handover(Permit next) { owner = next; }
  private final Access access;
  private final int retainedEvents;
  private final boolean resident;
  private final Map<Route, Binding> routes = new LinkedHashMap<>();
  private final Map<BusinessPointKey, Binding> bindings = new HashMap<>();
  private final Map<BusinessPointKey, List<Item>> history = new HashMap<>();
  private final Map<Identity, PointUpdate> accepted = new HashMap<>();

  PointStream(PartitionJournal journal, Permit owner, List<Binding> definitions, Access access,
              int retainedEvents, boolean resident) {
    this.resident = resident;
    if (retainedEvents < 1) throw new IllegalArgumentException("POINT_RETENTION_INVALID");
    this.retainedEvents = retainedEvents;
    this.journal = journal;
    this.owner = owner;
    this.access = Objects.requireNonNull(access);
    if (definitions.isEmpty()) throw new IllegalArgumentException("POINT_BINDING_REQUIRED");
    requireAcyclic(definitions);
    var slots = new HashSet<List<Identity>>();
    for (var binding : definitions) {
      var key = binding.point();
      if (!key.spaceId().equals(owner.partition().spaceId())
          || !slots.add(List.of(binding.node(), key.assetId()))
          || routes.put(new Route(binding.target(), key.assetId()), binding) != null
          || bindings.put(key, binding) != null) throw new IllegalArgumentException("POINT_BINDING_CONFLICT");
      history.put(key, new ArrayList<>());
    }
  }

  /** 宿主可传入控制面已决定的跨规则依赖闭包。打开点流时另核本地边，不能替代目录并发写权检查。 */
  public static void requireAcyclic(Collection<Binding> definitions) {
    var incoming = new HashMap<BusinessPointKey, Integer>();
    var children = new HashMap<BusinessPointKey, List<BusinessPointKey>>();
    for (var binding : definitions) {
      if (incoming.put(binding.point(), 0) != null) throw new IllegalArgumentException("POINT_BINDING_CONFLICT");
    }
    for (var binding : definitions) {
      for (var source : binding.upstream()) {
        if (!incoming.containsKey(source)) continue;
        children.computeIfAbsent(source, ignored -> new ArrayList<>()).add(binding.point());
        incoming.merge(binding.point(), 1, Integer::sum);
      }
    }

    var ready = new ArrayDeque<BusinessPointKey>();
    incoming.forEach((point, count) -> { if (count == 0) ready.add(point); });
    int remaining = incoming.size();
    while (!ready.isEmpty()) {
      remaining--;
      for (var child : children.getOrDefault(ready.remove(), List.of()))
        if (incoming.merge(child, -1, Integer::sum) == 0) ready.add(child);
    }
    if (remaining != 0) throw new IllegalArgumentException("POINT_DEPENDENCY_CYCLE");
  }

  private Binding route(Step step, PointUpdate update) {
    var binding = routes.get(new Route(update.point(), step.trigger().groupId()));
    if (binding == null || !binding.revision().value().equals(update.binding().value()))
      throw new IllegalArgumentException("POINT_BINDING_MISMATCH");
    return binding;
  }

  void authorize(PartitionBatch batch) {
    var checked = new HashSet<Binding>();
    for (var step : batch.steps()) {
      for (var update : step.points()) {
        var binding = route(step, update);
        if (checked.add(binding)) access.requireWrite(owner, binding);
      }
    }
  }

  private PointEvent latest(BusinessPointKey key) {
    var items = history.get(key);
    return items.isEmpty() ? null : items.get(items.size() - 1).event();
  }

  private static String encode(Object value) {
    return PartitionUpdate.encode(WorkerPreparationCodec.write(value).getBytes(UTF_8));
  }

  private PointEvent decode(PointUpdate update, Binding b, PointEvent before, Map<Identity, PointUpdate> seen) {
    var body = WorkerPreparationCodec.read(PartitionUpdate.decode(update.payload()), Publication.class);
    boolean valid = "VALUE".equals(body.kind());
    if (!valid && !"INVALIDATED".equals(body.kind())) throw new IllegalArgumentException("POINT_KIND_INVALID");
    var id = PlanningFingerprint.of("publication-point-v1", List.of(new Identity(body.outputId()),
        b.node(), b.target(), b.revision(), body.kind()));
    if (!id.value().equals(body.updateId()) || !b.node().value().equals(body.nodeId())
        || !b.point().assetId().value().equals(body.objectId()) || body.eventTime() == null)
      throw new IllegalArgumentException("POINT_SOURCE_MISMATCH");

    // 先核对原更新身份，迟到和连续失效也不能掩盖同身份异文。
    var eventId = new Identity(id.value());
    var old = accepted.get(eventId);
    if (old == null) old = seen.putIfAbsent(eventId, update);
    if (old != null) {
      if (!old.equals(update)) throw new IllegalArgumentException("POINT_EVENT_CONFLICT");
      return null;
    }

    long next = before == null ? 1 : Math.incrementExact(before.position());
    var at = body.eventTime().instant();
    String sample;
    String expiry;
    String value = null;
    String reason = null;
    if (valid) {
      var scalar = body.fields() == null ? null : body.fields().get(b.field());
      if (scalar == null || body.fields().size() != 1 || scalar.isNull() || scalar.isContainer()
          || body.cause() != null || body.invalidReason() != null
          || body.fieldTimes() != null && !Map.of(b.field(), body.eventTime()).equals(body.fieldTimes()))
        throw new IllegalArgumentException("POINT_VALUE_INVALID");
      value = scalar.isString() ? scalar.stringValue() : scalar.toString();
      sample = at.toString();
      expiry = at.plusMillis(b.validMillis()).toString();
    } else {
      if (body.fields() != null || body.cause() != null && !b.upstream().contains(body.cause()))
        throw new IllegalArgumentException("POINT_CAUSE_UNKNOWN");
      if (before == null || before.value() == null) return null;
      reason = Objects.requireNonNullElse(body.invalidReason(), "INVALIDATED");
      sample = before.sampleTime();
      expiry = before.expiresAt();
    }

    // 晚到旧值不能回滚最新时间，也不能让已经到期或撤回的样本再次生效。
    if (before != null && at.isBefore(Instant.parse(before.effectiveAt()))) return null;
    return new PointEvent(b.point(), b.revision(), next, eventId,
        sample, at.toString(), expiry, value, reason, body.cause());
  }

  /** 常驻点端的未生效原件。保留原更新以便按同一绑定核权，但不产生点序号或投影。 */
  public static Step late(Step input, long checkedAt) {
    var at = input.trigger();
    return new Step(input.position(), input.kind(),
        new Trigger(LATE, at.sourcePartition(), at.offset(), at.itemId(), at.groupId()),
        encode(new Late(input.source(), checkedAt)), input.changes(), input.points(), input.downstream(), input.deliveries());
  }

  public Late lateRecord(Step step) {
    return resident && LATE.equals(step.trigger().sourceInstance())
        ? WorkerPreparationCodec.read(PartitionUpdate.decode(step.source()), Late.class) : null;
  }

  private Identity verifyLate(Step step, Late late) {
    if (step.kind() != Kind.INPUT || step.points().size() != 1 || !step.changes().isEmpty()
        || !step.deliveries().isEmpty() || !step.downstream().isEmpty()
        || !step.source().equals(encode(late)) || PartitionUpdate.decode(late.original()).length == 0)
      throw new IllegalArgumentException("POINT_LATE_INVALID");
    var update = step.points().get(0);
    var binding = route(step, update);
    var items = history.get(binding.point());
    var last = latest(binding.point());
    var body = WorkerPreparationCodec.read(PartitionUpdate.decode(update.payload()), Publication.class);
    var id = new Identity(body.updateId());
    // 必须是本绑定原日志提交的计时动作。声明 EXPIRED 的业务撤回或仅按墙钟推算都不够。
    if (items.size() < 2 || !"VALUE".equals(body.kind()) || accepted.containsKey(id)
        || items.get(items.size() - 2).event().value() == null
        || !expired(items.get(items.size() - 2).event()).equals(last)
        || decode(update, binding, last, new HashMap<>()) != null)
      throw new IllegalArgumentException("POINT_LATE_UNPROVEN");
    var sample = body.eventTime().instant();
    if (!sample.isAfter(Instant.parse(last.sampleTime())) || !sample.isBefore(Instant.parse(last.effectiveAt()))
        || sample.plusMillis(binding.validMillis()).isAfter(Instant.ofEpochMilli(late.checkedAt())))
      throw new IllegalArgumentException("POINT_LATE_UNPROVEN");
    return id;
  }

  /** 只冻结候选。投影槽和点更新必须随原步骤进入同一事务，不能由外部补写。 */
  PartitionBatch prepare(PartitionBatch batch, boolean verify) {
    var pending = new HashMap<BusinessPointKey, PointEvent>();
    var seen = new HashMap<Identity, PointUpdate>();
    var steps = new ArrayList<Step>();
    for (var step : batch.steps()) {
      var late = lateRecord(step);
      if (late != null) {
        if (batch.steps().size() != 1) throw new IllegalArgumentException("POINT_LATE_INVALID");
        verifyLate(step, late);
        steps.add(step);
        continue;
      }
      var changes = new ArrayList<Change>();
      var points = new ArrayList<PointUpdate>();
      for (var change : step.changes()) {
        if (!SLOT.equals(change.slot())) changes.add(change);
        else if (!verify) throw new IllegalArgumentException("POINT_SLOT_RESERVED");
      }
      boolean timer = step.kind() == Kind.TIMER && isExpiry(step.trigger());
      if (timer && step.points().size() != 1) throw new IllegalArgumentException("POINT_TIMER_INVALID");
      for (var update : step.points()) {
        var binding = route(step, update);
        var key = binding.point();
        var previous = pending.getOrDefault(key, latest(key));
        PointEvent event;
        if (timer) {
          if (previous == null || previous.value() == null
              || !expiry(binding, previous, step.position()).equals(new Step(step.position(), step.kind(),
                  step.trigger(), step.source(), changes, step.points(), step.downstream(), step.deliveries())))
            throw new IllegalArgumentException("POINT_TIMER_STALE");
          event = expired(previous);
        } else {
          event = decode(update, binding, previous, seen);
          if (event == null) continue;
        }

        pending.put(key, event);
        points.add(update);
        changes.add(new Change(Store.STATE, binding.node(), key.assetId(), SLOT, encode(event)));
      }
      steps.add(new Step(step.position(), step.kind(), step.trigger(), step.source(), changes,
          points, step.downstream(), step.deliveries()));
    }
    var result = new PartitionBatch(batch.writer(), batch.predecessor(), batch.attemptId(), batch.stateVersion(), steps);
    if (verify && !batch.equals(result)) throw new IllegalArgumentException("POINT_HISTORY_MISMATCH");
    return result;
  }

  void install(PartitionBatch batch) {
    for (var step : batch.steps()) {
      var late = lateRecord(step);
      if (late != null) {
        accepted.put(verifyLate(step, late), step.points().get(0));
        continue;
      }
      int index = 0;
      for (var cell : step.changes()) {
        if (!SLOT.equals(cell.slot())) continue;
        var event = WorkerPreparationCodec.read(PartitionUpdate.decode(cell.replacement()), PointEvent.class);
        history.get(event.point()).add(new Item(batch.predecessor().commitSeq() + 1, event));
        accepted.put(event.eventId(), step.points().get(index++));
      }
    }
  }

  private static PointEvent expired(PointEvent previous) {
    var id = PlanningFingerprint.of("point-expiry-v1", List.of(previous.eventId(), previous.expiresAt()));
    return new PointEvent(previous.point(), previous.binding(), previous.position() + 1, new Identity(id.value()),
        previous.sampleTime(), previous.expiresAt(), previous.expiresAt(), null, "EXPIRED", null);
  }

  private static Step expiry(Binding binding, PointEvent previous, long position) {
    var event = expired(previous);
    var update = new PointUpdate(binding.target(), new Identity(binding.revision().value()), encode(event));
    var trigger = new Trigger(CLOCK, 0, previous.position(), event.eventId(), binding.point().assetId());
    return new Step(position, Kind.TIMER, trigger, encode(update), List.of(), List.of(update), List.of(), List.of());
  }

  static boolean isExpiry(Trigger trigger) { return CLOCK.equals(trigger.sourceInstance()); }

  /** 排队期间若原样本被替换，丢弃本地唤醒。实际提交时还会逐字核对定时动作。 */
  boolean currentTimer(Trigger trigger, PointUpdate update) {
    var binding = routes.get(new Route(update.point(), trigger.groupId()));
    if (binding == null) throw new IllegalArgumentException("POINT_BINDING_MISMATCH");
    var last = latest(binding.point());
    return last != null && last.value() != null && last.position() == trigger.offset();
  }

  /** 无输入时也按原时间结算。未确认前不能撤销旧定时责任。 */
  public Optional<Step> due(Instant now) {
    synchronized (journal) {
      var head = journal.recoveryHead(owner);
      for (var binding : routes.values()) {
        var last = latest(binding.point());
        if (last != null && last.value() != null && !now.isBefore(Instant.parse(last.expiresAt()))) {
          access.requireWrite(owner, binding);
          return Optional.of(expiry(binding, last, head.nextPosition()));
        }
      }
      return Optional.empty();
    }
  }

  /** 按完整提交边界二分查找，Redis 可能领先、丢键或损坏，不能用它推断订阅起点。 */
  private int through(BusinessPointKey key, Identity subscriber, Boundary at) {
    var head = journal.recoveryHead(owner);
    var binding = bindings.get(key);
    if (binding == null) throw new IllegalArgumentException("POINT_BINDING_MISMATCH");
    access.requireRead(owner, binding, Objects.requireNonNull(subscriber));
    if (at.commitSeq() > head.commitSeq() || !journal.contains(at))
      throw new IllegalStateException("POINT_BOUNDARY_MISMATCH");

    var items = history.get(key);
    int low = 0, high = items.size();
    while (low < high) {
      int middle = (low + high) >>> 1;
      if (items.get(middle).batch() <= at.commitSeq()) low = middle + 1;
      else high = middle;
    }
    return low;
  }

  public Initial initialize(BusinessPointKey key, Identity subscriber, Boundary at, Instant now) {
    synchronized (journal) {
      int n = through(key, subscriber, at);
      if (n == 0) return new Initial(at, 0, State.MISSING, null, null, null, null);
      var last = history.get(key).get(n - 1).event();
      if (now.isBefore(Instant.parse(last.effectiveAt()))) throw new IllegalArgumentException("POINT_TIME_MISMATCH");
      var reason = last.invalidReason();
      if (reason == null && !now.isBefore(Instant.parse(last.expiresAt()))) reason = "EXPIRED";
      var state = reason == null ? State.VALID : "EXPIRED".equals(reason) ? State.EXPIRED : State.INVALIDATED;
      return new Initial(at, n, state, last.sampleTime(), reason == null ? last.value() : null, reason, last.cause());
    }
  }

  /** 同一分区内核实原切点再取新头。即使最新位置相同，也不能切到另一份来源历史。 */
  Boundary cut(PointSubscription.Route route, Identity reader, PointSubscription.Progress prior) {
    synchronized (journal) {
      if (prior == null && !owner.partition().equals(route.producer()))
        throw new IllegalArgumentException("POINT_BINDING_MISMATCH");
      requireRead(route, reader);
      var head = journal.recoveryHead(owner);
      if (prior != null && (!journal.contains(prior.initial().at())
          || through(route.point(), reader, prior.at()) != prior.head()))
        throw new IllegalStateException("POINT_BOUNDARY_MISMATCH");
      return head;
    }
  }

  // 绑定在构造后不可变。消费者事务复核读权时不能反向获取生产者日志锁。
  void requireRead(PointSubscription.Route route, Identity reader) {
    var binding = bindings.get(route.point());
    var current = owner;
    var key = current.partition();
    var original = route.producer();
    if (!key.spaceId().equals(original.spaceId()) || !key.runScope().equals(original.runScope())
        || !key.stageId().equals(original.stageId()) || !key.partitionId().equals(original.partitionId())
        || binding == null
        || !binding.revision().equals(route.binding()))
      throw new IllegalArgumentException("POINT_BINDING_MISMATCH");
    access.requireRead(current, binding, reader);
  }

  /** 左开右闭。调用方在消费成功后自行保存确认，不因读取、恢复或初始化推进。 */
  public Page read(BusinessPointKey key, Identity subscriber, Boundary at, long after, int limit) {
    synchronized (journal) {
      int n = through(key, subscriber, at);
      if (after < 0 || after > n || limit < 1 || limit > 1000) throw new IllegalArgumentException("POINT_CURSOR_INVALID");
      // 保留线取当前已提交头。旧分页切点不能延长保留期，也不能越过缺口。
      long removed = (long) history.get(key).size() - retainedEvents;
      if (after < n && after < removed)
        throw new PointSubscription.Gap(key, after + 1, Math.min(n, removed));
      var page = history.get(key).subList((int) after, (int) Math.min(n, after + limit));
      return new Page(at, n, page.stream().map(Item::event).toList());
    }
  }
}
