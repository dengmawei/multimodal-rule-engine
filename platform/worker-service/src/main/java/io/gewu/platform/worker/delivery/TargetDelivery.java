package io.gewu.platform.worker.delivery;

import static io.gewu.platform.worker.commit.DeliveryJournal.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.worker.commit.DeliveryJournal;
import java.util.*;

/**
 * 单一来源分区的交付会话，独占已重放的交付日志。宿主分别调度各绑定的发送和查证。
 * 锁内只串行裁决领取、预算及日志变更。慢目标的原文读取和对端请求不占用其他目标的执行槽。
 */
public final class TargetDelivery {
  public interface Access {
    /** 读取受保护原文的可信长度元数据及不可变快照。原文由计算日志持有者保护。 */
    int size(Target target);
    byte[] read(Target target);

    /** 复核冻结端点、当前租户授权以及有序前驱交接。撤权时抛异常，包括查证。 */
    void requireDelivery(Binding binding, DeliveryEndpoint endpoint, Operation operation);

    /** 在当前计算写权内核实真实存储余量、保留期和排空预留。逻辑确认不等于磁盘释放。 */
    void requireStorage(RuntimeCommit frame, Usage additions);
  }

  /** 仅需独立持有外发前证据的宿主实现。预检、空领取和查证均不写入持有者。 */
  public interface GuardedSend extends Access {
    void beforeSend(Binding binding, RuntimeDelivery attempt, Anchor reserved);
  }

  public enum Operation { SEND, LOOKUP }
  public record Limits(int items, long bytes) {
    public Limits {
      if (items < 1 || bytes < 1) throw new IllegalArgumentException("DELIVERY_LIMIT_INVALID");
    }

    boolean accepts(Usage used, Usage extra) {
      return extra.items <= items - used.items && extra.bytes <= bytes - used.bytes;
    }
  }

  public record Usage(int items, long bytes) {
    static final Usage ZERO = new Usage(0, 0);
    Usage plus(Usage other) {
      return new Usage(Math.addExact(items, other.items), Math.addExact(bytes, other.bytes));
    }
    Usage minus(Usage other) { return new Usage(items - other.items, bytes - other.bytes); }
  }

  public record Route(DeliveryEndpoint endpoint, Limits inFlight, Limits backlog) {
    public Route { List.of(endpoint, inFlight, backlog); }
  }

  /** 未知计入在途和积压，查证复用原额度。active 表示正在处理的调用数。 */
  public record Status(Usage backlog, Usage inFlight, int active, int unknown, long confirmed) {}
  public record Result(RuntimeDelivery attempt, Evidence evidence) {}
  /** 单调时钟只在本次进程内比较。含授权、出网和回执持久化，批量调用按一轮计时。 */
  public record Timing(Binding binding, Operation operation, long elapsedNanos,
                       List<RuntimeDelivery> attempts, int confirmed, boolean interrupted) {}
  public record Reservation(Boundary original, Map<Binding, Usage> targets, Usage total) {}

  public static final class Full extends IllegalStateException {
    private final Binding binding;

    Full(Binding binding) {
      super(binding == null ? "DELIVERY_SHARED_FULL" : "DELIVERY_TARGET_FULL");
      this.binding = binding;
    }

    /** 空值表示分区共享上限。 */
    public Binding binding() { return binding; }
  }

  private final DeliveryJournal journal;
  private final Access access;
  private final Limits shared;
  private final java.util.function.Consumer<Timing> timings;
  private final Map<Binding, TargetQueue> queues = new HashMap<>();
  private Usage backlog = Usage.ZERO;
  private Reservation reserved;
  private boolean stopped;

  /** shared 为宿主从共享池独占划给该来源分区的份额，禁止多个分区各用一次总余量。 */
  public TargetDelivery(DeliveryJournal journal, Access access, Limits shared, Map<Binding, Route> routes) {
    this(journal, access, shared, routes, ignored -> {});
  }

  public TargetDelivery(DeliveryJournal journal, Access access, Limits shared, Map<Binding, Route> routes,
                        java.util.function.Consumer<Timing> timings) {
    this.timings = Objects.requireNonNull(timings);
    this.journal = Objects.requireNonNull(journal);
    this.access = Objects.requireNonNull(access);
    this.shared = Objects.requireNonNull(shared);
    var partition = journal.scanned().partition();
    routes.forEach((binding, route) -> {
      var target = route.endpoint.target();
      if (!partition.equals(binding.partition()) || !binding.targetId().equals(target.targetId())
          || !binding.bindingVersion().equals(target.bindingVersion()))
        throw new IllegalArgumentException("DELIVERY_BINDING_MISMATCH");
      queues.put(binding, new TargetQueue(route));
    });
    refresh();
  }

  private TargetQueue queue(Binding binding) {
    var queue = queues.get(binding);
    if (queue == null) throw new IllegalArgumentException("DELIVERY_BINDING_MISSING");
    return queue;
  }

  private void requireLive() {
    if (stopped) throw new IllegalStateException("DELIVERY_REPLAY_REQUIRED");
    journal.scanned();
  }

  private Usage size(Target target) {
    int bytes = access.size(target);
    if (bytes < 0) throw new IllegalStateException("DELIVERY_LENGTH_INVALID");
    return new Usage(1, bytes);
  }

  /** 仅提交前调用。原批未决时禁止下一批占用同一额度，重启后须在权威计算头追平后才开放。 */
  public synchronized Reservation reserve(RuntimeCommit frame, Authority authority) {
    requireLive();
    if (reserved != null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    frame.requireAppend(authority);

    var additions = new LinkedHashMap<Binding, Usage>();
    var total = Usage.ZERO;
    var preview = journal.preview(frame);
    for (var item : preview.additions()) {
      var lane = queue(item.binding());
      var cost = size(item.target());
      if (cost.bytes > lane.route.inFlight.bytes)
        throw new IllegalArgumentException("DELIVERY_ITEM_TOO_LARGE");

      var extra = additions.merge(item.binding(), cost, Usage::plus);
      if (!lane.route.backlog.accepts(lane.backlog, extra)) throw new Full(item.binding());
      total = total.plus(cost);
    }
    if (total.items > 0 && !shared.accepts(backlog, total)) throw new Full(null);
    access.requireStorage(frame, total);

    reserved = new Reservation(preview.candidate(), Map.copyOf(additions), total);
    return reserved;
  }

  public synchronized Reservation reserved() { return reserved; }

  /** 只按原引用查证。明确未提交才退还预留。已提交和换代补扫都不能按新限额截掉历史责任。 */
  public synchronized Decision scan(Boundary original) {
    requireLive();
    if (reserved != null && !reserved.original.equals(original))
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");

    var decision = journal.scan(original);
    if (decision == Decision.QUERY_ORIGINAL) return decision;

    if (decision == Decision.RESTORE_COMMITTED) refresh();
    reserved = null;
    return decision;
  }

  private void refresh() {
    // 新进度已持久化但读取长度或装配绑定失败时，只能重建，不能按部分预算继续提交。
    stopped = true;
    for (var binding : journal.bindings()) {
      var lane = queue(binding);
      var progress = journal.progress(binding);
      long count = progress.confirmed() + progress.pending() + progress.inFlight();
      while (lane.scanned < count) {
        for (var item : journal.items(binding, lane.scanned, 256)) {
          backlog = backlog.plus(lane.register(item, this::size));
        }
      }
    }
    stopped = false;
  }

  /** 正式采样宿主装配时绑定唯一责任日志。点更新不得交给外部传输端点，内部写点权仍由 Access 逐次核实。 */
  public synchronized void requireSession(DeliveryJournal expected, Binding binding, boolean point) {
    requireLive();
    var endpoint = queue(binding).route.endpoint();
    if (journal != expected || point && (endpoint instanceof Http || endpoint instanceof KafkaTarget))
      throw new IllegalArgumentException("DELIVERY_BINDING_MISMATCH");
  }

  public record Observation(Status status, Position oldest, long oldestMillis) {}

  /** 只读本地调度索引，不访问日志、不领取责任、不等待外部端点。 */
  public synchronized Observation observe(Binding binding) {
    if (stopped) throw new IllegalStateException("DELIVERY_REPLAY_REQUIRED");
    var lane = queue(binding);
    return new Observation(lane.status(), lane.oldest(), lane.oldestMillis());
  }

  public synchronized Status status(Binding binding) {
    requireLive();
    return queue(binding).status();
  }

  public synchronized Usage backlog() {
    requireLive();
    return backlog;
  }

  /** 宿主按目标独立调度并控制退避，空值表示没有可领取项。 */
  public Optional<Result> poll(Binding binding, Operation operation) {
    return advance(binding, Objects.requireNonNull(operation), 1).stream().findFirst();
  }

  /** 仅已冻结批量协议的 HTTP 端点可领取多个键。查证始终逐笔。 */
  public List<Result> pollBatch(Binding binding, int limit) {
    if (limit < 1 || limit > 50) throw new IllegalArgumentException("DELIVERY_LIMIT_INVALID");
    return advance(binding, Operation.SEND, limit);
  }

  private static final class Claim {
    final TargetQueue.Slot slot;
    RuntimeDelivery attempt;
    boolean confirmed;

    Claim(TargetQueue.Slot slot) {
      this.slot = slot;
      this.attempt = slot.original();
    }
  }

  private List<Result> advance(Binding binding, Operation operation, int limit) {
    var lane = queue(binding);
    var endpoint = lane.route.endpoint;
    boolean batch = endpoint instanceof Http http && http.client().batched();
    if (!batch && limit > 1) throw new IllegalArgumentException("DELIVERY_BATCH_UNSUPPORTED");
    Runnable authorize = () -> {
      journal.requireWriter();
      access.requireDelivery(binding, endpoint, operation);
    };
    authorize.run();

    var claims = new ArrayList<Claim>(limit);
    synchronized (this) {
      requireLive();
      long remaining = batch ? 512 * 1024 : Long.MAX_VALUE;
      while (claims.size() < limit) {
        // 沿用既有批量契约，单项大正文由客户端改走单笔 PUT。
        var slot = lane.take(operation, claims.isEmpty() ? Long.MAX_VALUE : remaining);
        if (slot == null) break;
        claims.add(new Claim(slot));
        remaining -= slot.cost().bytes;
      }
    }
    if (claims.isEmpty()) return List.of();

    long started = System.nanoTime();
    boolean interrupted = false;
    try {
      var first = claims.get(0);
      if (operation == Operation.LOOKUP) {
        var proof = endpoint.lookup(first.slot.item(), first.attempt, authorize);
        return List.of(settle(first, proof));
      }

      // 先校验全部原文，避免某一项损坏时为同批其他项登记无法执行的尝试。
      var payloads = new ArrayList<byte[]>(claims.size());
      for (var claim : claims) {
        var item = claim.slot.item();
        var payload = access.read(item.target());
        if (payload.length != claim.slot.cost().bytes) throw new IllegalStateException("DELIVERY_LENGTH_MISMATCH");
        item.target().requirePayload(payload);
        payloads.add(payload);
      }

      authorize.run();
      var writes = new LinkedHashMap<RuntimeDelivery, byte[]>();
      for (int i = 0; i < claims.size(); i++) {
        var claim = claims.get(i);
        claim.attempt = journal.reserve(claim.slot.item().effectId(), payloads.get(i));
        // 此处 RESERVE 已持久化，若独立持有失败，原尝试进入未知队列。端点仍在出网前重新核权。
        if (access instanceof GuardedSend guarded)
          guarded.beforeSend(binding, claim.attempt, journal.anchor());
        writes.put(claim.attempt, payloads.get(i));
      }

      if (endpoint instanceof Http http) {
        var replies = http.publish(writes, authorize);
        return claims.stream().map(claim -> settle(claim, replies.get(claim.attempt))).toList();
      }
      var reply = endpoint.write(first.slot.item(), first.attempt, payloads.get(0), authorize);
      return List.of(settle(first, reply));
    } catch (RuntimeException failure) {
      interrupted = true;
      throw failure;
    } finally {
      long elapsed = System.nanoTime() - started;
      synchronized (this) {
        for (var claim : claims) {
          lane.finish(claim.slot, claim.attempt, claim.confirmed);
          if (claim.confirmed) backlog = backlog.minus(claim.slot.cost());
        }
      }
      // 只观察领取成功的轮次。监测失效不可改变外发结果或导致业务重发。
      try {
        timings.accept(new Timing(binding, operation, elapsed,
            claims.stream().map(c -> c.attempt).filter(Objects::nonNull).toList(),
            (int) claims.stream().filter(c -> c.confirmed).count(), interrupted));
      } catch (RuntimeException unavailable) {
        org.slf4j.LoggerFactory.getLogger(TargetDelivery.class).warn("TARGET_TIMING_UNAVAILABLE");
      }
    }
  }

  /** 已发请求可在撤权后回执。只结算已登记的原尝试，确认日志持久化成功后才归还逻辑额度。 */
  private Result settle(Claim claim, Evidence evidence) {
    var attempt = claim.attempt;
    if (evidence.finding() == Finding.CONFIRMED) {
      var proof = new RuntimeDelivery.Confirmation(evidence.receipt(), System.currentTimeMillis());
      journal.reconcile(new RuntimeDelivery(attempt.formatVersion(), attempt.committed(), attempt.outputId(),
          attempt.target(), attempt.effectId(), attempt.attemptNo(), attempt.attemptId(), proof));
      claim.confirmed = true;
    }
    return new Result(attempt, evidence);
  }
}
