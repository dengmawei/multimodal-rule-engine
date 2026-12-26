package io.gewu.platform.control.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.application.PointRunObservations.*;
import io.gewu.platform.control.domain.PointDiagnosis.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class PointRunObservationsTest {
  private final Identity space = new Identity("plant-a"), group = new Identity("G1"), worker = new Identity("worker");
  private final Identity pump = new Identity("P101"), graph = new Identity("rule");
  private final Target target = new Target(new Identity("A"), new Revision("7"));
  private final AssetBindingSnapshotJsonCodec codec = new AssetBindingSnapshotJsonCodec();
  private final Release running;
  private final Run run;
  private final Boundary start;
  private final PartitionCoordinator control;
  private final Permit permit;
  private final byte[] bytes = "raw".getBytes(UTF_8);
  private final PointRunObservations service = new PointRunObservations((actor, id) ->
      new Viewer(actor.equals("other") ? "other" : "tenant", "org", id, actor, "control",
          actor.equals("expired") ? 1 : Long.MAX_VALUE));

  PointRunObservationsTest() throws Exception {
    var ref = new SnapshotRef(space, group, new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    var file = Path.of("../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json");
    var snapshot = codec.read(Files.readString(file), ref, new ReadScope(space, Set.of(group)));
    running = new Release(graph, new Identity("V3"), snapshot, 15000, List.of(target));
    run = new Run(new Scope("tenant", "org", space.value(), "control"), "operation", "均温", running,
        new Nodes("in", "members", "mean", "out"));
    var key = new Partition(space, new Identity("scope"), running.version(), new Identity("mean"), group);
    start = new Boundary(key, 0, 0, PlanningFingerprint.of("point-group-mean-v1", List.of(List.of(ref, 15000L))));
    control = new PartitionCoordinator(start, new Access() {
      public boolean canRead(Identity id, Partition partition) { return worker.equals(id); }
      public boolean canWrite(Identity id, Permit current) { return worker.equals(id); }
      public Input accepted(Boundary head) { return input(head.nextPosition()); }
    }, new Journal() {
      public void recover(Consumer<Entry> reader) {}
      public void append(Entry entry, Runnable check) { check.run(); }
      public void close() {}
    });
    permit = control.assign(0, start, worker).permit();
  }

  private Input input(long n) {
    var trigger = new Trigger(running.snapshot().stream().ref().sourceInstanceId(), 0, n, new Identity("de"), group);
    return new Input(n, n + 1, trigger, PackageDigest.ofBytes(bytes));
  }

  private void commit(String member, long time, boolean output) {
    var n = control.head().nextPosition();
    var sample = new PointGroup.Sample(0, n, new Identity(member), time, 20);
    var input = input(n);
    var result = new Result(space, start.partition().runScope(), new Identity("mean"), input.trigger(), group, 0);
    var raw = PartitionUpdate.encode(bytes);
    var delivery = new ResultDelivery(result, target, PackageDigest.ofBytes(bytes));
    var delta = PartitionUpdate.encode(WorkerPreparationCodec.write(sample).getBytes(UTF_8));
    var update = new PartitionUpdate(input, raw, delta,
        output ? List.of(new PartitionUpdate.Output(delivery, raw)) : List.of());
    control.submit(worker, update.prepare(permit, control.head()));
  }

  private Map<String, Object> read() { return service.read("viewer", space.value()).items().get(0); }

  @Test void samplesKeepEventBoundariesAndDoNotFollowPollingOrAnOldOwner() {
    try (var registration = service.track(run, control, () -> running, List.of())) {
      var owner = control.owner();
      commit("P102", 0, false);
      commit("P101", 14999, true);
      registration.sample(owner, control.head());
      commit("P101", 15000, false);
      registration.sample(owner, control.head());
      commit("P102", 16000, true);
      registration.sample(owner, control.head());
      registration.sample(owner, control.head());
      var samples = (List<?>) read().get("history");
      assertEquals(3, samples.size());
      for (int i = 0; i < samples.size(); i++) {
        var point = (Map<?, ?>) samples.get(i);
        assertEquals(List.of(14999L, 15000L, 16000L).get(i), point.get("elapsedMillis"));
        var second = (Member) ((List<?>) point.get("members")).get(1);
        assertEquals(List.of("VALID", "EXPIRED", "RECOVERED").get(i), second.state());
        assertFalse(point.containsKey("history"));
      }
      assertEquals(samples, read().get("history"));
      control.assign(1, control.head(), worker);
      assertEquals(List.of(), read().get("history"));
      assertThrows(IllegalStateException.class, () -> registration.sample(owner, control.head()));
    }
  }

  @Test void hostEvidenceIsBoundToTheHeadAndFrameLookupCannotChangeTheJournal() {
    try (var registration = service.track(run, control, () -> running, List.of())) {
      var owner = control.owner();
      commit("P102", 0, false);
      var first = control.head();
      commit("P101", 1, true);
      var head = control.head();
      registration.queues(owner, head, List.of(new StageQueue("mean", 1, 1, 42)));
      assertEquals("BACKPRESSURE", read().get("cause"));
      assertThrows(IllegalArgumentException.class, () -> new StageQueue("mean", 2, 1, 0));
      registration.recovery(owner, head, first,
          new PartitionHistory.Pause(head.partition(), 2, 2, "PARTITION_REPLAY_GAP"));
      assertEquals("GAP", read().get("cause"));
      assertEquals("PAUSED", read().get("instance"));
      registration.recovery(owner, head, head, null);
      registration.queues(owner, head, List.of());
      registration.unconfirmed(owner, control.committed(2).frame());
      var row = read();
      assertEquals("UNCONFIRMED", row.get("commit"));
      var query = new HashMap<String, String>();
      for (String field : List.of("operationId", "version", "runScope", "groupId", "ownerEpoch")) {
        query.put(field, row.get(field).toString());
      }
      var frame = (Map<?, ?>) ((List<?>)row.get("frames")).get(0);
      frame.forEach((k,v) -> { if (!k.equals("state")) query.put(k.toString(), v.toString()); });
      query.put("spaceId", space.value());
      var inspect = (java.util.function.Supplier<String>) () ->
          service.inspectFrame("viewer", space.value(), run.operation(), query).get("state");
      assertEquals("COMMITTED", inspect.get());
      assertEquals(head, control.head());
      assertThrows(RunStartException.class, () -> service.inspectFrame("other", space.value(), run.operation(), query));
      query.put("nextPosition", "999");
      assertThrows(RunStartException.class, inspect::get);
      query.put("nextPosition", Long.toString(head.nextPosition()));
      control.assign(1, head, worker);
      assertThrows(RunStartException.class, inspect::get);
      assertEquals("COMMITTED", read().get("commit"));
      assertEquals(List.of(), read().get("recovery"));
    }
  }

  @Test void frozenPlanSuppliesActualNodesAndTargetBinding() throws Exception {
    var bytes = Files.readAllBytes(Path.of("../docs/point-admission/frozen.json"));
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(bytes), new String(bytes, UTF_8));
    var actual = Run.from(run.scope(), run.operation(), run.title(), graph, frozen, running.snapshot());
    assertEquals(running, actual.running());
    assertEquals(new Nodes("input", "associate", "mean", "output"), actual.nodes());
  }

  @Test void onlyCurrentOrganizationMayReadAndClosingReleasesTheRow() {
    try (var ignored = service.track(run, control, () -> null, List.of())) {
      assertNull(read().get("latestVersion"));
      assertTrue(service.read("other", space.value()).items().isEmpty());
      assertTrue(service.read("viewer", "another").items().isEmpty());
      assertEquals(403, assertThrows(RunStartException.class, () -> service.read("expired", space.value())).status());
      assertThrows(IllegalStateException.class, () -> service.track(run, control, () -> null, List.of()));
    }
    assertTrue(service.read("viewer", space.value()).items().isEmpty());
  }

  @Test void membershipUsesEventTimeAndOldestUnsettledTargetSurvivesNewOutputs() {
    service.track(run, control, () -> running, List.of());
    commit("P101", 0, false);
    assertEquals("MISSING", read().get("cause"));
    assertEquals("0", read().get("deliveryBacklog"));
    commit("P102", 14999, true);
    var pending = read();
    assertEquals("PENDING", pending.get("cause"));
    assertEquals("1", pending.get("deliveryBacklog"));
    commit("P102", 15000, false);
    var expired = read();
    assertEquals("MISSING", expired.get("cause"));
    assertEquals("PENDING", expired.get("delivery"));
    assertEquals(new Member("P101", "EXPIRED", "1970-01-01T00:00:00Z"), ((List<?>) expired.get("members")).get(0));
    commit("P101", 16000, true);
    assertEquals(pending.get("deliveries"), read().get("deliveries"));
    assertEquals("2", read().get("deliveryBacklog"));
  }

  @Test void failureMustMatchAcceptedInputAndCannotOutlivePermitOrCommit() {
    var handle = service.track(run, control, () -> running, List.of());
    assertThrows(IllegalStateException.class, () ->
        handle.failed(worker, permit, start, input(1), Failure.INPUT_INVALID));
    handle.failed(worker, permit, start, input(0), Failure.INPUT_INVALID);
    assertEquals("FAILED", read().get("cause"));
    assertEquals("in", read().get("nodeId"));
    commit("P101", 0, false);
    assertEquals("MISSING", read().get("cause"));
    handle.failed(worker, permit, control.head(), input(1), Failure.EVENT_TIME_REGRESSION);
    assertEquals("NOT_COMMITTED", read().get("commit"));
    control.assign(1, control.head(), worker);
    assertEquals("MISSING", read().get("cause"));
    assertThrows(IllegalStateException.class, () ->
        handle.failed(worker, permit, control.head(), input(1), Failure.EVENT_TIME_REGRESSION));
    control.close();
    assertThrows(IllegalStateException.class, this::read);
  }

  @Test void releaseDiffIsScopedAndDoesNotChangeRunningMembersOrTargets() {
    var before = running.snapshot();
    var changed = new Binding(new Identity("replacement"), new Identity("D3"), "properties.de",
        new Identity("bp101de"), new Revision("2"));
    var after = codec.freeze(group, new Revision("2"), before.stream(), before.template(),
        List.of(pump), Map.of(pump, changed));
    var next = new Release(graph, new Identity("V4"), after, 15000,
        List.of(new Target(target.targetId(), new Revision("8")), new Target(new Identity("B"), new Revision("1"))));
    assertEquals(List.of("P101 绑定变更 cp1de / 1 → replacement / 2", "移除成员 P102", "目标 A 绑定 7 → 8",
        "新增目标 B 绑定 1"), running.changes(next));
    assertEquals(2, running.snapshot().members().size());
    assertEquals(List.of(target), running.targets());
    assertThrows(IllegalStateException.class, () ->
        running.changes(new Release(worker, next.version(), after, 15000, next.targets())));
    assertThrows(IllegalStateException.class, () ->
        running.changes(new Release(graph, running.version(), after, 15000, next.targets())));
  }
}
