package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.host.PartitionScheduler.Admission.ACCEPTED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionPlanner.*;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.host.PartitionScheduler.Candidate;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class PartitionExecutionTest {
  static Identity id(String value) { return new Identity(value); }
  static PackageDigest digest(String value) { return PackageDigest.ofBytes(value.getBytes(UTF_8)); }
  static String encode(String value) { return PartitionUpdate.encode(value.getBytes(UTF_8)); }
  static final Identity STATE = id("count-v1");
  static final Quota QUOTA = new Quota(8, 8, 1);
  static final Capacity QUEUE = new Capacity(256, 2_000_000);
  static final Limits LIMITS = new Limits(2, 2, 6, 16, QUEUE, QUEUE,
      new Capacity(8, 64_000), Duration.ofSeconds(5), true);
  static final Reserves RESERVES = new Reserves(1, 1, new Capacity(2, 1_000_000), new Capacity(1, 4096), 3);

  static Partition partition(String stage, int number) {
    return new Partition(id("plant"), id("run"), id("v1"), id(stage), id("p" + number));
  }

  static Permit permit(Partition partition, long epoch) {
    return new Permit(partition, epoch, id("owner-" + epoch));
  }

  static Stage stage(String name, String domain, int count, List<String> keys) {
    var semantics = new EventContract.KeySemantics(domain, List.of("entityKey"), id("text"));
    var members = keys.stream().map(k -> new Member(id(k), 32, 0, new Load(1, 1, 0, 0))).toList();
    return new Stage(id(name), new NodeRequirements.Partition(id(domain), semantics), id("ordered"),
        List.of(), Collections.nCopies(count, new Budget(4096, 0, List.of())), digest(name), members);
  }

  static PartitionRoutes routes(int count, List<String> pumps) {
    var source = stage("read", "pump", count, pumps);
    var destination = stage("mean", "unit", 1, List.of("group"));
    var links = pumps.stream().map(k -> new Link(id(k), id("group"))).toList();
    var relation = new Exchange(id("join"), source.stageId(), destination.stageId(), digest("binding"), links);
    var request = new PartitionPlanner.Request(digest("plan"), null, 2, 2,
        List.of(source, destination), List.of(relation));
    var plan = LogicalPartitionPlan.freeze(request, Strategy.LOAD_AWARE);
    return new PartitionRoutes(Map.of(PartitionRoutes.Scope.of(partition("read", 0)),
        LogicalPartitionPlan.read(plan.digest(), plan.payload())));
  }

  static PartitionJournal.Access access(Permit owner, Consumer<PartitionBatch> check) {
    return new PartitionJournal.Access() {
      public void requireWriter(Permit actual) {
        if (!owner.equals(actual)) throw new SecurityException();
      }
      public void requireAccepted(PartitionBatch batch) { check.accept(batch); }
    };
  }

  static Candidate<Map<Identity, Integer>> count(Map<Identity, Integer> previous, Event event) {
    var next = new HashMap<>(previous);
    var key = event.trigger().groupId();
    int value = next.merge(key, 1, Integer::sum);
    var change = new Change(Store.STATE, id("counter"), key, id("count"), encode(Integer.toString(value)));
    var step = new Step(event.position(), event.kind(), event.trigger(), event.source(),
        List.of(change), List.of(), List.of(), List.of());
    return new Candidate<>(Map.copyOf(next), step);
  }

  static void drained(PartitionScheduler<?> pool, Permit owner) {
    await().pollInterval(Duration.ofMillis(5)).atMost(20, SECONDS)
        .until(() -> pool.status(owner).phase() == Phase.IDLE || pool.status(owner).failure() != null);
    assertNull(pool.status(owner).failure());
    assertEquals(Phase.IDLE, pool.status(owner).phase());
  }

  private static Subscription subscription(List<String> pumps) {
    var ref = new StreamRef(id("plant"), id("source"), id("temperature"), new Revision("1"), new Revision("1"));
    var field = new PointField("properties.de", id("de"), ValueType.Primitive.FLOAT64, "C");
    var key = new Key(new DataStreamContract(1, ref, List.of(field)), digest("grant"), id("live"));
    var branches = pumps.stream().map(p -> new IngressBranch(ref, id("branch-" + p), id(p),
        RuntimeWindow.Policy.TIMELY, RuntimeWindow.ProgressSource.NONE, 0, 15_000,
        List.of(new IngressBranch.Input(new IngressBranch.Lane(0, id(p)), List.of(id("de")))))).toList();
    return Subscription.timed(key, partition("ingress", 0), Map.of(0, 0L), id("read"), branches);
  }

  private final List<String> order = new ArrayList<>(List.of("case,partitions,key,position,trigger,count"));
  private final List<String> queues = new ArrayList<>(List.of(
      "case,partitions,lane,queued,bytes,oldestNanos,rounds,maxBatch,maxWaitNanos,computeNanos,commitNanos,remaining"));

  @Test void compareEveryCommittedStepAgainstSerialOrderAcrossFrozenLayouts() throws Exception {
    var keys = IntStream.range(0, 16).mapToObj(i -> "P" + i).toList();
    var spec = subscription(keys);
    for (int hot : List.of(0, 40, 100)) {
      var expected = new TreeMap<String, List<Long>>();
      Map<String, List<String>> baseline = null;
      for (int n : List.of(1, 2, 4, 8)) {
        var routes = routes(n, keys);
        // 改变逻辑分区数量必须独立运行，不能以新路由接续旧版入口责任。
        var owner = permit(spec.ingress(), 1);
        try (var journal = new InMemoryJournal().open(spec.start(), spec.version(), owner)) {
          var run = new IngressRun(spec, routes, (s, p) -> {}, owner, journal, (s, p, c) -> fail(),
              Clock.fixed(Instant.ofEpochMilli(200), ZoneOffset.UTC));
          for (long offset = 0; offset < 160; offset++) {
            int key = hot == 0 ? (int) offset % 16
                : (offset % 10 < hot / 10 ? 0 : 1 + (int) (offset / 10 + offset % 10) % 15);
            var device = keys.get(key);
            if (n == 1) expected.computeIfAbsent(device, ignored -> new ArrayList<>()).add(offset);
            var request = run.request(0);
            var json = "{\"deviceId\":\"" + device + "\",\"timestamp\":100,\"properties\":{\"de\":10}}";
            assertTrue(request.commit(new Read(request.cursor(), offset, json, 150L), batch -> {}));
          }
          assertEquals(160L, run.next().get(0));
          var actual = execute(hot, n, run, routes, expected);
          if (baseline == null) baseline = actual;
          else assertEquals(baseline, actual);
        }
      }
    }
    Files.write(Path.of("target/partition-order.csv"), order);
    Files.write(Path.of("target/partition-queues.csv"), queues);
  }

  private Map<String, List<String>> execute(int hot, int n, IngressRun run, PartitionRoutes routes,
                                            Map<String, List<Long>> expected) {
    var gate = new CountDownLatch(1);
    var logs = new LinkedHashMap<Permit, PartitionJournal>();
    var positions = new TreeMap<String, List<Long>>();
    var identities = new TreeMap<String, List<String>>();
    try (var pool = new PartitionScheduler<Map<Identity, Integer>>(LIMITS, routes, RESERVES)) {
      for (int p = 0; p < n; p++) {
        var owner = permit(partition("read", p), 1);
        var start = new Boundary(owner.partition(), 0, 0, digest("start"));
        var journal = new InMemoryJournal().open(start, STATE, owner, access(owner, run::requireAccepted));
        logs.put(owner, journal);
        pool.register(owner, start, STATE, Map.of(), QUOTA, PartitionExecutionTest::count, batch -> {
          try { assertTrue(gate.await(15, SECONDS)); }
          catch (InterruptedException failure) { throw new AssertionError(failure); }
        }, journal);
        var cursor = new IngressTarget(run, owner, journal);
        for (var item = cursor.offer(pool); item.isPresent(); item = cursor.offer(pool))
          assertEquals(ACCEPTED, item.get());
      }
      assertEquals(160, pool.queues().items());
      var blocked = new HashMap<Permit, Status<?>>();
      logs.keySet().forEach(p -> blocked.put(p, pool.status(p)));
      gate.countDown();
      int largest = 0;
      for (var entry : logs.entrySet()) {
        var owner = entry.getKey();
        var journal = entry.getValue();
        drained(pool, owner);
        int maxBatch = 0;
        for (long seq = 1; seq <= journal.head().commitSeq(); seq++) {
          var batch = journal.committed(seq);
          maxBatch = Math.max(maxBatch, batch.steps().size());
          for (var step : batch.steps()) {
            var frame = BranchTimeline.Frame.decode(step.source());
            assertEquals(step.trigger().offset() + 1, frame.takeoverSeq());
            assertEquals(step.trigger().groupId(), frame.subject());
            assertEquals(step.trigger().offset(), frame.reading().report().position().position());
            var key = step.trigger().groupId().value();
            var offsets = positions.computeIfAbsent(key, ignored -> new ArrayList<>());
            offsets.add(step.trigger().offset());
            var trigger = step.trigger().triggerId().value();
            identities.computeIfAbsent(key, ignored -> new ArrayList<>()).add(trigger);
            assertEquals(encode(Integer.toString(offsets.size())), step.changes().get(0).replacement());
            order.add(hot + "," + n + "," + key + "," + step.trigger().offset() + "," + trigger + "," + offsets.size());
          }
        }
        largest = Math.max(largest, maxBatch);
        var wait = blocked.get(owner);
        var stats = pool.service(owner);
        queues.add(hot + "," + n + "," + owner.partition().partitionId().value() + "," + wait.items()
            + "," + wait.bytes() + "," + wait.oldestNanos() + "," + stats.rounds() + "," + maxBatch
            + "," + stats.maxWaitNanos() + "," + stats.computeNanos() + "," + stats.commitNanos()
            + "," + pool.status(owner).items());
      }
      assertEquals(expected, positions);
      assertEquals(8, largest);
      assertEquals(0, pool.queues().items());
      assertEquals(0, pool.queues().bytes());
      return identities;
    } finally {
      gate.countDown();
      logs.values().forEach(PartitionJournal::close);
    }
  }
}
