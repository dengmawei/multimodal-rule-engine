package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.worker.commit.DeliveryLedger.*;
import io.gewu.platform.worker.delivery.HttpTarget;
import io.gewu.platform.worker.delivery.HttpTarget.Binding;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 一个分区会话装配一次。宿主按各目标节奏轮询，授权依据当前运行和已验证的资源绑定。 */
public final class HttpDelivery implements AutoCloseable {
  public record Route(HttpTarget target, int items, long bytes) {
    public Route {
      Objects.requireNonNull(target);
      if (items < 1 || bytes < 1) throw new IllegalArgumentException("DELIVERY_LIMIT_INVALID");
    }
  }

  @FunctionalInterface
  public interface Access {
    void requireDelivery(Permit writer, Binding binding);
  }

  public static final class Full extends IllegalStateException {
    private final Identity target;

    Full(Identity target) {
      super("DELIVERY_FULL");
      this.target = target;
    }

    public Identity target() { return target; }
  }

  public enum Hold { NO_LOOKUP, REJECTED, CONFLICT, EXHAUSTED }
  public record Status(Progress progress, Hold hold) {}
  public record Backlog(int outstanding, long bytes, int unknown, int held, long attempts, long confirmed) {}
  public enum Operation { BUSY, IDLE, PUT, GET }
  public record Result(Operation operation, Attempt attempt, Status status) {}

  private final PartitionJournal journal;
  private final Permit writer;
  private final Access access;
  private final Map<Identity, Route> routes;
  private final Set<Identity> busy = new HashSet<>();
  private final ExecutorService io;

  public HttpDelivery(PartitionJournal journal, Permit writer, Access access, List<Route> targets) {
    this.journal = journal;
    this.writer = writer;
    this.access = Objects.requireNonNull(access);
    var byTarget = new HashMap<Identity, Route>();
    for (var route : targets) {
      var binding = route.target().binding();
      if (byTarget.put(binding.target().targetId(), route) != null) {
        throw new IllegalArgumentException("DELIVERY_DUPLICATE_TARGET");
      }
    }
    if (byTarget.isEmpty()) throw new IllegalArgumentException("DELIVERY_TARGET_REQUIRED");
    routes = Map.copyOf(byTarget);
    synchronized (journal) {
      journal.deliveries(writer).connect(routes);
    }

    // 每目标至多一个任务，慢目标不能占用兄弟槽位。宿主控制可装配目标总数。
    io = new ThreadPoolExecutor(routes.size(), routes.size(), 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(routes.size()), task -> {
          var thread = new Thread(null, task, "worker-http-delivery", 0, false);
          thread.setContextClassLoader(HttpDelivery.class.getClassLoader());
          return thread;
        });
  }

  public synchronized CompletionStage<Result> poll(Identity target) {
    var route = routes.get(target);
    if (route == null) throw new IllegalArgumentException("DELIVERY_BINDING_MISSING");
    if (io.isShutdown()) throw new IllegalStateException("DELIVERY_CLOSED");
    if (!busy.add(target)) return CompletableFuture.completedStage(new Result(Operation.BUSY, null, null));

    return CompletableFuture.supplyAsync(() -> {
      try {
        return advance(target, route.target());
      } finally {
        synchronized (this) { busy.remove(target); }
      }
    }, io).minimalCompletionStage();
  }

  private Result advance(Identity target, HttpTarget client) {
    var binding = client.binding();
    Runnable authorize = () -> access.requireDelivery(writer, binding);
    Attempt attempt;
    byte[] payload = null;
    synchronized (journal) {
      var ledger = journal.deliveries(writer);
      authorize.run();
      var item = ledger.next(target);
      if (item == null) return new Result(Operation.IDLE, null, null);

      if (item.progress.state() == State.PENDING) {
        var delivery = item.output.delivery();
        payload = PartitionUpdate.decode(item.output.payload());
        attempt = new Attempt(delivery.target(), delivery.effectId(), delivery.payloadDigest(),
            item.progress.attemptNo() + 1);
        journal.record(writer, new Event(binding, attempt, Action.RESERVE, null), authorize);
        journal.deliveries(writer);
        authorize.run();
      } else {
        attempt = item.progress.attempt();
      }
    }

    // 预留已提交才允许一次 PUT。超时、取消或进程退出后只可查原尝试。
    var reply = client.exchange(attempt, payload);

    synchronized (journal) {
      var ledger = journal.deliveries(writer);
      authorize.run();
      var action = switch (reply.finding()) {
        case APPLIED -> Action.APPLIED;
        case NOT_APPLIED -> Action.NOT_APPLIED;
        case CONFLICT -> Action.CONFLICT;
        case REJECTED -> Action.REJECTED;
        case UNKNOWN -> null;
      };
      if (action != null) {
        journal.record(writer, new Event(binding, attempt, action, reply.receiptId()), authorize);
      }
      return new Result(payload == null ? Operation.GET : Operation.PUT, attempt, ledger.status(attempt.effectId()));
    }
  }

  public Status status(Identity effect) {
    synchronized (journal) {
      var status = journal.deliveries(writer).status(effect);
      var target = status.progress().delivery().target().targetId();
      access.requireDelivery(writer, routes.get(target).target().binding());
      return status;
    }
  }

  public Backlog backlog(Identity target) {
    if (!routes.containsKey(target)) throw new IllegalArgumentException("DELIVERY_BINDING_MISSING");
    synchronized (journal) {
      var ledger = journal.deliveries(writer);
      access.requireDelivery(writer, routes.get(target).target().binding());
      return ledger.backlog(target);
    }
  }

  /** 停止领取。宿主等待在途任务结束后再关闭日志，不以线程退出推断目标结果。 */
  @Override public synchronized void close() { io.shutdown(); }

  public boolean awaitTermination(Duration timeout) throws InterruptedException {
    return io.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS);
  }
}
