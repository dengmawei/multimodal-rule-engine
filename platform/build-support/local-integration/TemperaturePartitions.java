package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.TemperatureLoad.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.PointUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/**
 * 隔离执行池对照。一个 JVM 一个运行，固定四个计算和四个提交槽。
 * 原始偏移只决定业务身份，各逻辑分区另计连续位置。内存日志与回环效果表仅保留到本轮复核结束。
 */
public final class TemperaturePartitions {
  private final Identity run = new Identity("run-" + UUID.randomUUID());
  private final List<Lane> lanes = new ArrayList<>();
  private final int partitions, limit, count;
  private final String mode;
  private final long[] sent, appended;
  private final Map<String, Object> summary = new TreeMap<>();
  private long start;
  private List<ResultDelivery.Target> targets;

  private TemperaturePartitions(int partitions, String mode, int limit, boolean check) {
    this.partitions = partitions;
    this.mode = mode;
    this.limit = limit;
    count = check ? 200 : RATE;
    sent = new long[count];
    appended = new long[count];
    if (!Set.of(1, 2, 4, 8).contains(partitions) || !Set.of(1, 10, 50).contains(limit)
        || !Set.of("steady", "hot", "slow", "lost").contains(mode)
        || (Set.of("slow", "lost").contains(mode) && (partitions != 1 || limit != 50)))
      throw new IllegalArgumentException("不支持的对照档");
  }

  private int group(int offset) {
    return offset < DEVICES ? offset / MEMBERS : mode.equals("hot") ? 0 : (offset - DEVICES) % MEMBERS;
  }

  private final class Lane {
    final TemperatureLoad load;
    final Permit owner;
    final PartitionJournal journal;
    final HttpDelivery http;
    final List<PartitionBatch> retained = new ArrayList<>();
    long offered;
    ServiceStats warm;

    Lane(int index, PartitionScheduler<Long> pool, List<HttpDelivery.Route> routes) throws Exception {
      load = new TemperatureLoad(mode.equals("hot"));
      var partition = new Partition(SPACE, run, VERSION, NODE, new Identity("p" + index));
      owner = new Permit(partition, 1, new Identity("isolated"));
      var origin = new Boundary(partition, 0, 0, load.digest());
      var log = new InMemoryJournal();
      // after 是内存追加点，早于索引安装和提交返回，不可替换旧协议的事务返回时标。
      log.after = batch -> {
        long saved = System.nanoTime();
        for (var step : batch.steps()) {
          int i = Math.toIntExact(step.trigger().offset()) - DEVICES;
          if (i >= 0) {
            assertEquals(0, appended[i]);
            appended[i] = saved;
          }
        }
      };
      journal = log.open(origin, VERSION, owner, new PartitionJournal.Access() {
        @Override public void requireWriter(Permit permit) { assertEquals(owner, permit); }
        @Override public void requireAccepted(PartitionBatch batch) {
          assertSame(batch, retained.get(retained.size() - 1));
        }
      });
      http = new HttpDelivery(journal, owner, (permit, binding) -> {
        assertEquals(owner, permit);
        assertTrue(targets.contains(binding.target()));
      }, routes);
      pool.register(owner, origin, VERSION, 0L, new Quota(4, 4, 1), this::compute, retained::add, journal);
    }

    // 路由器仅本分区持有。每端额度可容纳整轮，若计算或提交失败立即终止，绝不复用超前工作副本。
    Candidate<Long> compute(Long position, Event event) {
      assertEquals(position.longValue(), event.position());
      int offset = Math.toIntExact(event.trigger().offset());
      var row = load.compute(offset, new String(PartitionUpdate.decode(event.source()), UTF_8), run, targets);
      var step = row.step();
      return new Candidate<>(position + 1, new PartitionBatch.Step(position, step.kind(), step.trigger(),
          step.source(), step.changes(), step.points(), step.downstream(), step.deliveries()));
    }

    void requireLive(PartitionScheduler<Long> pool) {
      var state = pool.status(owner);
      if (state.failure() != null || !Set.of(Phase.IDLE, Phase.READY, Phase.COMPUTING,
          Phase.STAGING, Phase.SUBMITTING).contains(state.phase()))
        throw new IllegalStateException("分区停止 " + state.phase(), state.failure());
    }
  }

  private void offer(PartitionScheduler<Long> pool, int offset) {
    int key = group(offset);
    var lane = lanes.get(key % partitions);
    var trigger = new ResultDelivery.Trigger(new Identity("topic-instance-7"), 0, offset,
        new Identity("de"), new Identity("G" + key));
    var event = new Event(lane.offered, PartitionBatch.Kind.INPUT, trigger,
        PartitionUpdate.encode(lane.load.payload(offset).getBytes(UTF_8)));
    var admission = pool.offer(lane.owner, event);
    if (admission != Admission.ACCEPTED) lane.requireLive(pool);
    assertEquals(Admission.ACCEPTED, admission);
    lane.offered++;
  }

  private final class Receiver {
    final ReceiptPeer peer;
    final String[] rows = new String[count];
    final int[] last = new int[MEMBERS];
    final CountDownLatch advanced = new CountDownLatch(1);
    final Map<Identity, String> missing = new HashMap<>();
    int unknown, queried, confirmed, requests;
    long releaseAt;

    Receiver(ReceiptPeer peer) {
      this.peer = peer;
      Arrays.fill(last, -1);
    }

    void verify(HttpDelivery.Result result, long time, boolean warm) {
      var progress = result.status().progress();
      var delivery = progress.delivery();
      var attempt = result.attempt();
      var effect = peer.effects.get(delivery.effectId().value());
      assertEquals(peer.target, delivery.target());
      assertEquals(delivery.effectId(), attempt.effectId());
      assertEquals(effect.attemptId(), attempt.attemptId().value());
      assertEquals(delivery.payloadDigest().value(), effect.proof().payloadDigest());
      assertEquals(1, attempt.attemptNo());

      if (progress.state() == ResultDelivery.State.UNKNOWN) {
        assertEquals("lost", mode);
        assertEquals("B", peer.target.targetId().value());
        assertEquals(HttpDelivery.Operation.PUT, result.operation());
        assertNull(missing.put(attempt.effectId(), effect.attemptId()));
        unknown++;
        return;
      }
      if (result.operation() == HttpDelivery.Operation.GET) {
        assertEquals(effect.attemptId(), missing.remove(attempt.effectId()));
        queried++;
      }
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
      assertEquals(progress.receiptId().value(), effect.proof().receiptId());
      var mean = WorkerPreparationCodec.read(effect.payload().getBytes(UTF_8), PointUpdate.Mean.class);
      int offset = Math.toIntExact(delivery.result().trigger().offset());
      int g = group(offset);
      assertEquals("G" + g, mean.groupId());
      assertTrue(last[g] < offset);
      last[g] = offset;

      if (!warm) {
        advanced.countDown();
        int i = offset - DEVICES;
        assertNull(rows[i]);
        rows[i] = "," + mean.groupId() + "," + mean.meanC() + "," + (time - start)
            + "," + effect.proof().receiptId() + "," + effect.proof().effectId()
            + "," + effect.attemptId() + "," + result.operation();
      }
      confirmed++;
    }

    // 每个目标一个驱动，分区间轮转。B 丢整轮回包后只允许原尝试 GET，A 不等待 B。
    void drain(PartitionScheduler<Long> pool, boolean warm) throws Exception {
      long timeout = System.nanoTime() + SECONDS.toNanos(75);
      int goal = warm ? MEMBERS : count;
      confirmed = 0;
      requests = 0;
      var target = peer.target.targetId();
      while (confirmed < goal) {
        if (System.nanoTime() > timeout) throw new TimeoutException("双端未排空");
        boolean progressed = false;
        for (var lane : lanes) {
          lane.requireLive(pool);
          var round = lane.http.pollRounds(target, limit, 1).toCompletableFuture().get(10, SECONDS).get(0);
          var first = round.results().get(0);
          if (first.operation() == HttpDelivery.Operation.IDLE) continue;
          if (first.operation() == HttpDelivery.Operation.PUT) requests++;
          for (var result : round.results()) verify(result, round.completedNanos(), warm);
          if (peer.fault == ReceiptPeer.Fault.LOST) peer.fault = ReceiptPeer.Fault.NONE;
          progressed = true;
        }
        if (!progressed) LockSupport.parkNanos(250_000);
      }
      assertEquals(goal, confirmed);
      assertTrue(missing.isEmpty());
    }
  }

  private void execute(Path out) throws Exception {
    var capacity = new Capacity(DEVICES + count, 32L << 20);
    var limits = new Limits(4, 4, 4, partitions, capacity, capacity,
        new Capacity(100, 1 << 20), Duration.ofMillis(50), true);
    var pool = new PartitionScheduler<Long>(limits, (space, scope, version, node, key) ->
        new Identity("p" + Integer.parseInt(key.value().substring(1)) % partitions));
    var pumps = Executors.newFixedThreadPool(2);
    try (var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B")) {
      var left = new Receiver(a);
      var right = new Receiver(b);
      targets = List.of(a.target, b.target);
      var routes = List.of(a, b).stream().map(p -> new HttpDelivery.Route(
          limit == 1 ? p.route(1).target() : p.batchClient(), count + MEMBERS, 2 << 20)).toList();
      for (int i = 0; i < partitions; i++) lanes.add(new Lane(i, pool, routes));
      for (int i = 0; i < DEVICES; i++) offer(pool, i);
      for (var side : List.of(left, right)) {
        side.drain(pool, true);
        assertEquals(MEMBERS, side.peer.effects.size());
        side.peer.requests.clear();
        side.peer.posts.set(0);
      }
      for (var lane : lanes) lane.warm = pool.service(lane.owner);

      if (mode.equals("lost")) b.fault = ReceiptPeer.Fault.LOST;
      if (mode.equals("slow")) b.fault = ReceiptPeer.Fault.SLOW;
      var tasks = new ArrayList<Future<Void>>();
      for (var side : List.of(left, right))
        tasks.add(pumps.submit(() -> { side.drain(pool, false); return null; }));

      start = System.nanoTime();
      for (int i = 0; i < count; i++) {
        long tick = start + (i / 50) * 10_000_000L;
        while (count == RATE && System.nanoTime() < tick) LockSupport.parkNanos(tick - System.nanoTime());
        sent[i] = System.nanoTime();
        offer(pool, DEVICES + i);
      }
      if (mode.equals("slow")) {
        assertTrue(b.stored.await(3, SECONDS));
        assertTrue(left.advanced.await(3, SECONDS));
        right.releaseAt = System.nanoTime() - start;
        b.release.countDown();
      }
      for (var task : tasks) task.get(80, SECONDS);
      save(out, pool, left, right);
    } finally {
      pumps.shutdownNow();
      pool.close();
      assertTrue(pumps.awaitTermination(15, SECONDS));
      assertTrue(pool.awaitTermination(Duration.ofSeconds(15)));
      for (var lane : lanes) {
        lane.http.close();
        assertTrue(lane.http.awaitTermination(Duration.ofSeconds(15)));
        lane.journal.close();
      }
    }
  }

  private void save(Path out, PartitionScheduler<Long> pool, Receiver left, Receiver right) throws Exception {
    var stats = new ArrayList<Map<String, Long>>();
    for (var lane : lanes) {
      lane.requireLive(pool);
      var state = pool.status(lane.owner);
      assertEquals(lane.offered, state.head().nextPosition());
      assertEquals(lane.offered, state.committed().longValue());
      var cost = pool.service(lane.owner);
      stats.add(Map.of("batches", cost.rounds() - lane.warm.rounds(),
          "readyNs", cost.readyNanos() - lane.warm.readyNanos(),
          "computeNs", cost.computeNanos() - lane.warm.computeNanos(),
          "commitNs", cost.commitNanos() - lane.warm.commitNanos()));
    }
    summary.put("lanes", stats);
    summary.put("partitions", partitions);
    summary.put("mode", mode);
    summary.put("limit", limit);
    summary.put("run", run.value());
    summary.put("planned", count);
    summary.put("plan", lanes.get(0).load.digest().value());
    summary.put("releaseNs", right.releaseAt);
    try (var writer = Files.newBufferedWriter(out.resolve("records.csv"))) {
      writer.write("target,index,lane,sendNs,appendNs,group,mean,ackNs,receipt,effect,attempt,operation\n");
      for (var side : List.of(left, right)) {
        var peer = side.peer;
        var id = peer.target.targetId();
        assertEquals(MEMBERS + count, peer.effects.size());
        assertEquals(side == right && mode.equals("lost"), side.unknown > 0);
        assertEquals(side.unknown, side.queried);
        assertEquals(side.queried, peer.requests.stream().filter(r -> r.method().equals("GET")).count());
        assertEquals(side.requests, limit == 1 ? peer.requests.size() : peer.posts.get());
        for (var lane : lanes) {
          var backlog = lane.http.backlog(id);
          assertEquals(0, backlog.outstanding());
          assertEquals(0, backlog.unknown());
          assertEquals(0, backlog.held());
          assertEquals(backlog.confirmed(), backlog.attempts());
        }
        summary.put(id.value(), Map.of("writes", side.requests, "unknown", side.unknown, "queries", side.queried));
        for (int i = 0; i < count; i++)
          writer.write(id.value() + "," + i + "," + group(i + DEVICES) % partitions + "," + (sent[i] - start)
              + "," + (appended[i] - start) + Objects.requireNonNull(side.rows[i]) + "\n");
      }
    }
    Files.writeString(out.resolve("result.json"), WorkerPreparationCodec.write(summary));
  }

  public static void main(String[] args) throws Exception {
    new TemperaturePartitions(Integer.parseInt(args[1]), args[2], Integer.parseInt(args[3]),
        Boolean.parseBoolean(args[4])).execute(Path.of(args[0]));
  }
}
