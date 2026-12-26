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

  public CompletionStage<Result> poll(Identity target) {
    return pollBatch(target, 1).thenApply(results -> results.get(0));
  }

  /** 宿主可分别驱动各目标。每个目标只允许一轮在途，同一业务键只放行一个效果。 */
  public CompletionStage<List<Result>> pollBatch(Identity target, int limit) {
    return pollRounds(target, limit, 1).thenApply(rounds -> rounds.get(0).results());
  }

  public record Round(List<Result> results, long completedNanos) {}

  /** 允许批量端点连续推进至多八轮。每轮保留本机单调时钟结算时刻，慢端只占用本端槽位。 */
  public synchronized CompletionStage<List<Round>> pollRounds(Identity target, int limit, int rounds) {
    if (rounds < 1 || rounds > 8) throw new IllegalArgumentException("DELIVERY_LIMIT_INVALID");
    if (limit < 1 || limit > HttpTarget.MAX_BATCH) throw new IllegalArgumentException("DELIVERY_LIMIT_INVALID");
    var route = routes.get(target);
    if (route == null) throw new IllegalArgumentException("DELIVERY_BINDING_MISSING");
    if (io.isShutdown()) throw new IllegalStateException("DELIVERY_CLOSED");
    if (!busy.add(target)) return CompletableFuture.completedStage(signal(Operation.BUSY));

    return CompletableFuture.supplyAsync(() -> {
      try {
        return advance(target, route.target(), limit, rounds);
      } finally {
        synchronized (this) { busy.remove(target); }
      }
    }, io).minimalCompletionStage();
  }

  private static List<Round> signal(Operation operation) {
    return List.of(new Round(List.of(new Result(operation, null, null)), System.nanoTime()));
  }

  private static void reserve(Item item, Binding binding, Map<Attempt, byte[]> writes, List<Event> events) {
    var delivery = item.output.delivery();
    var attempt = new Attempt(delivery.target(), item.effect, delivery.payloadDigest(),
        item.progress.attemptNo() + 1);
    writes.put(attempt, PartitionUpdate.decode(item.output.payload()));
    events.add(new Event(binding, attempt, Action.RESERVE, null));
  }

  private List<Round> advance(Identity target, HttpTarget client, int limit, int rounds) {
    var binding = client.binding();
    Runnable authorize = () -> access.requireDelivery(writer, binding);
    var writes = new LinkedHashMap<Attempt, byte[]>();
    var reservations = new ArrayList<Event>();
    Attempt query = null;
    synchronized (journal) {
      var ledger = journal.deliveries(writer);
      authorize.run();
      var selected = ledger.next(target, client.batched() ? limit : 1);
      if (selected.isEmpty()) return signal(Operation.IDLE);

      for (var item : selected) {
        if (item.progress.state() != State.PENDING) {
          query = item.progress.attempt();
          break;
        }
        reserve(item, binding, writes, reservations);
      }
      if (!reservations.isEmpty()) {
        journal.record(writer, reservations, authorize);
        journal.deliveries(writer);
        authorize.run();
      }
    }

    // 预留全部提交后才允许发布。任一响应丢失都保留原尝试，查证时绝不附带正文。
    var completed = new ArrayList<Round>();
    var operation = query == null ? Operation.PUT : Operation.GET;
    do {
      var replies = query == null ? client.publish(writes) : Map.of(query, client.exchange(query, null));
      writes.clear();
      var events = new ArrayList<Event>();
      replies.forEach((attempt, reply) -> {
        var action = switch (reply.finding()) {
          case APPLIED -> Action.APPLIED;
          case NOT_APPLIED -> Action.NOT_APPLIED;
          case CONFLICT -> Action.CONFLICT;
          case REJECTED -> Action.REJECTED;
          case UNKNOWN -> null;
        };
        if (action != null) events.add(new Event(binding, attempt, action, reply.receiptId()));
      });

      synchronized (journal) {
        var ledger = journal.deliveries(writer);
        authorize.run();
        if (query == null && client.batched() && completed.size() + 1 < rounds && !io.isShutdown()
            && events.size() == replies.size() && replies.size() == limit) {
          for (var item : ledger.followers(target, events)) reserve(item, binding, writes, events);
        }
        journal.record(writer, events, authorize);
        var results = replies.keySet().stream()
            .map(attempt -> new Result(operation, attempt, ledger.status(attempt.effectId()))).toList();
        completed.add(new Round(results, System.nanoTime()));
        if (!writes.isEmpty()) {
          journal.deliveries(writer);
          authorize.run();
        }
      }
    } while (!writes.isEmpty());
    return List.copyOf(completed);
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
