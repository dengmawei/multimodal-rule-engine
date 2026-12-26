package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.servicehttp.ParallelReads;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.persistence.PointRuleMapper;
import io.gewu.platform.control.persistence.PointRuleMapper.Ticket;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.control.domain.PointCompatibility;
import io.gewu.platform.plan.ExecutionPlanCodec;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.plan.ResultDelivery.Receipt;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.Test;

class PointRuleTest {
  private final String digest = "sha256:" + "a".repeat(64);
  private final Scope scope = new Scope("tenant", "org", "plant", "service");
  private final WorkerPreparation.IdentityProof host = new WorkerPreparation.IdentityProof("worker", "s", digest);
  private final Material v3 = new Material("release", "operator", "g", "1", digest, digest, "", "", "V3");
  private final Material run = v3.forRun("operator");
  private final State empty = new State(scope, "g", 0, null, null, Status.IDLE, null, 0, null, null);

  private Intent graph(Action action, String revision) {
    return new Intent("request", action, revision, "g", "1", digest, null, null, null, null);
  }

  private Intent control(Action action, String revision, String epoch) {
    return new Intent("control", action, revision, null, null, null, run.owner(), run.owner(), "V3", epoch);
  }

  @Test void frozenReleaseAndActiveInstanceHaveDistinctOwnersAndRevisions() {
    var published = empty.transition(graph(Action.PUBLISH, "0"), v3, host);
    assertNull(published.run());
    var running = published.transition(graph(Action.START, "1"), run, host);
    assertNotEquals(running.run().owner(), published.published().owner());
    assertThrows(RunStartException.class, () -> running.require(graph(Action.START, "2")));
    assertThrows(RunStartException.class, () -> running.require(control(Action.PAUSE, "2", "2")));
    var paused = running.transition(control(Action.PAUSE, "2", "1"), null, null);
    assertEquals(List.of(Action.RESUME, Action.STOP), paused.actions());
    var resumed = paused.transition(control(Action.RESUME, "3", "1"), null, host);
    assertEquals(2, resumed.epoch());
    assertSame(run, resumed.run());
    assertThrows(RunStartException.class, () -> resumed.require(control(Action.STOP, "4", "1")));
    var denied = resumed.pause("SCOPE_DENIED");
    var stopped = denied.transition(control(Action.STOP, "5", "2"), null, null);
    assertTrue(stopped.actions().isEmpty());
    assertThrows(RunStartException.class, () -> stopped.require(control(Action.RESUME, "6", "2")));
    assertSame(v3, stopped.published());
  }

  @Test void transferKeepsScopeButFencesOldCommandsAndStoppedRuns() {
    var release = new Material("candidate", "operator", "g", "2", digest, digest, "", "", "V4");
    var running = new State(scope, "g", 3, release, run, Status.RUNNING, null, 1, "worker", "s");
    var partition = new Partition(new Identity("plant"), new Identity(run.owner()), new Identity("V3"),
        new Identity("associate"), new Identity("G1"));
    var segment = new Segment(run.owner(), 0, 1, new Boundary(partition, 0, 0, new PackageDigest(digest)),
        new Boundary(partition, 3, 3, new PackageDigest(digest)));
    var activate = control(Action.ACTIVATE, "3", "1");
    var next = running.transfer(activate, release.forRun("operator"), host, segment);
    assertEquals(run.owner(), next.operation());
    assertNotEquals(next.operation(), next.run().owner());
    assertEquals(2, next.epoch());
    assertEquals(run, next.rollback());
    assertEquals(3, next.previous().end().nextPosition());
    assertTrue(next.actions().contains(Action.ROLLBACK));
    assertThrows(RunStartException.class, () -> next.require(activate));
    var stopped = running.transition(control(Action.STOP, "3", "1"), null, null);
    assertThrows(RunStartException.class, () -> stopped.transfer(activate, release.forRun("operator"), host, segment));
    assertEquals(next, PointLifecycle.decode(ControlJson.write(next), scope));
  }

  @Test void activeChecksReadFreshGraphAndReferencesBeforeConsultingWorker() throws Exception {
    var authority = mock(HttpRunPreparationAuthority.class);
    var coordinator = mock(RunStartCoordinator.class);
    var catalog = mock(AssetCatalog.class);
    var space = "plant-a";
    var actor = new Actor("tenant", "org", space, "operator", "service", Long.MAX_VALUE);
    var bytes = Files.readAllBytes(Path.of("../docs/point-admission/frozen.json"));
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(bytes),
        new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    var plan = ExecutionPlanCodec.read(frozen);
    var material = new Material("run", "operator", "g", "1", plan.planFingerprint().value(),
        frozen.digest().value(), frozen.payload(), "", "V3");
    var capabilities = new HashSet<String>();
    plan.nodes().forEach(node -> capabilities.addAll(node.resolved().requiredCapabilities()));
    when(coordinator.pointHost()).thenReturn(new PointAdmission.Host(host, capabilities, 0));
    when(authority.authorizeAssets("token", space))
        .thenReturn(new AssetManagement.Access(new Identity(space), false, Long.MAX_VALUE));
    when(authority.published("token", actor, material.command(), true))
        .thenReturn(frozen, frozen).thenThrow(new RunStartException("TARGET_SCOPE_DENIED", 403));
    when(authority.acquired(any(), any())).thenReturn(true);

    try (var reads = new ParallelReads()) {
      var protection = new PointProtection(authority, catalog, mock(AssetManagement.class),
          coordinator, () -> space + "/worker/" + digest, reads);
      assertEquals(host, protection.check("token", actor, material, PointProtection.Check.ACTIVE));
      when(authority.acquired(any(), eq(material.references().get(0)))).thenReturn(false);
      assertEquals("RUN_PACKAGE_REFERENCE_INACTIVE", assertThrows(RunStartException.class,
          () -> protection.check("token", actor, material, PointProtection.Check.ACTIVE)).code());
      assertEquals("TARGET_SCOPE_DENIED", assertThrows(RunStartException.class,
          () -> protection.check("token", actor, material, PointProtection.Check.ACTIVE)).code());
    }
    verify(catalog, times(3)).held(any(), any(), any());
    verify(coordinator, times(1)).pointHost();
  }

  private record Fixture(PointRuleMapper db, PointProtection protection, Actor actor, State state,
                         PointSessions sessions, KafkaAcquisitionSource.Reader reader, String sourceId,
                         List<String> entries, AtomicLong revision, PartitionDelivery.Sink sink) {}

  private Fixture runningSession() throws Exception {
    var db = mock(PointRuleMapper.class);
    var protection = mock(PointProtection.class);
    var source = mock(KafkaAcquisitionSource.class);
    var tx = mock(TransactionTemplate.class);
    doAnswer(call -> {
      call.getArgument(0, java.util.function.Consumer.class).accept(null);
      return null;
    }).when(tx).executeWithoutResult(any());
    when(tx.execute(any())).thenAnswer(call ->
        call.getArgument(0, org.springframework.transaction.support.TransactionCallback.class).doInTransaction(null));

    var folder = Path.of("../build-verification/src/test/resources");
    var bytes = Files.readAllBytes(Path.of("../docs/point-admission/frozen.json"));
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(bytes),
        new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    var release = new Material("publication", "operator", "g", "1",
        ExecutionPlanCodec.read(frozen).planFingerprint().value(), frozen.digest().value(), frozen.payload(),
        Files.readString(folder.resolve("point-contracts/v1/snapshot-1.json")), "V3");
    var space = "plant-a";
    var location = new Scope("tenant", "org", space, "service");
    var instance = release.forRun("operator");
    var state = new State(location, "g", 2, release, instance, Status.RUNNING, null, 1, "worker", "s");
    var initial = new State(location, "g", 1, release, null, Status.IDLE, null, 0, null, null);
    var sink = mock(PartitionDelivery.Sink.class);
    var receiver = new Target(new Identity("A"), new Revision("7"));
    var sessions = new PointSessions(db, tx, protection, source, "topic", space, Map.of(receiver, sink),
        16, 2, 1, 32);
    sessions.checkTargets(initial, instance);
    var wrong = new PointSessions(db, tx, protection, source, "topic", space,
        Map.of(new Target(new Identity("A"), new Revision("8")), sink));
    assertEquals("TARGET_BINDING_UNAVAILABLE",
        assertThrows(RunStartException.class, () -> wrong.checkTargets(initial, instance)).code());
    assertTrue(PointCompatibility.compare(release, instance, space).compatible());
    verifyNoInteractions(sink);
    when(sink.target()).thenReturn(receiver);
    when(sink.endpoint()).thenReturn(PackageDigest.ofBytes(bytes));
    var entries = new CopyOnWriteArrayList<String>();
    var revision = new AtomicLong(1);
    when(db.lock(space, "g")).thenAnswer(call -> revision.get());
    when(db.entries(instance.owner(), 0L)).thenAnswer(call -> List.copyOf(entries));
    doAnswer(call -> entries.add(call.getArgument(2, String.class))).when(db).append(eq(instance.owner()), anyLong(), anyString());

    sessions.grant(state);
    assertEquals(1, entries.size());
    revision.set(2);
    when(db.state(space, "g")).thenReturn(ControlJson.write(state));
    when(db.runs(space)).thenReturn(List.of(ControlJson.write(state)));
    var actor = new Actor("tenant", "org", space, "operator", "service", Long.MAX_VALUE);
    when(protection.authorize("token", space)).thenReturn(actor);
    var origin = mock(KafkaAcquisitionSource.Origin.class);
    when(origin.sourceInstanceId()).thenReturn(release.snapshot(space).stream().ref().sourceInstanceId().value());
    when(origin.partitions()).thenReturn(List.of(0));
    var reader = mock(KafkaAcquisitionSource.Reader.class);
    when(source.open(16)).thenReturn(reader);
    when(reader.inspect("topic")).thenReturn(origin);
    String sourceId = origin.sourceInstanceId();
    var samples = Files.readAllLines(folder.resolve("group-temperature/v1/readings.jsonl"));
    when(reader.sample(eq("topic"), eq(sourceId), eq(0), anyLong())).thenAnswer(call -> {
      long start = call.getArgument(3);
      var batch = new ArrayList<KafkaAcquisitionSource.Sample>();
      for (int n = 0; n < 16; n++) {
        batch.add(new KafkaAcquisitionSource.Sample(0, Long.toString(start + n), samples.get(n % 2)));
      }
      return batch;
    });

    sessions.changed(state, Action.START, "token");
    var visible = sessions.observations("token", new PointRunObservations.Scope("tenant","org",space,"service"));
    assertEquals("RUNNING", visible.get(0).get("instance"));
    return new Fixture(db, protection, actor, state, sessions, reader, sourceId, entries, revision, sink);
  }

  @Test void firstGrantPrecedesObservationAndRevocationBetweenReadAndCommitPreventsAppend() throws Exception {
    var f = runningSession();
    when(f.protection.check("token", f.actor, f.state.run(), PointProtection.Check.ACTIVE))
        .thenReturn(host).thenThrow(new RunStartException("SCOPE_DENIED", 403));
    try (var sessions = f.sessions) {
      sessions.advance();
      sessions.advance();
      verify(f.reader, times(1)).sample("topic", f.sourceId, 0, 0);
      verify(f.reader).close();
      verify(f.db).update(f.actor.spaceId(), "g", f.state.operation(), 3, ControlJson.write(f.state.pause("SCOPE_DENIED")));
      assertEquals(1, f.entries.size());
    }
  }

  @Test void blockedTargetAllowsAnotherBatchUntilBackpressureAndLateReplyCannotAppend() throws Exception {
    var f = runningSession();
    when(f.protection.check("token", f.actor, f.state.run(), PointProtection.Check.ACTIVE)).thenReturn(host);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var fenced = new CountDownLatch(1);
    when(f.sink.put(any(), any())).thenAnswer(call -> {
      Attempt attempt = call.getArgument(0);
      entered.countDown();
      assertTrue(release.await(15, TimeUnit.SECONDS));
      return new PartitionDelivery.Reply(PartitionDelivery.Finding.APPLIED, new Receipt(
          attempt.target(), attempt.effectId(), attempt.payloadDigest(), new Identity("receipt")));
    });
    try (var sessions = f.sessions) {
      sessions.advance();
      sessions.dispatch();
      try {
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        // 同一目标的原尝试尚未返回。正向可保留旧责任，逆向必须等回执查清。
        var cut = sessions.seal(f.state, f.state.published(), Action.ACTIVATE);
        assertEquals(16, cut.end().nextPosition());
        assertEquals("PREVIOUS_TARGET_UNSETTLED", assertThrows(RunStartException.class,
            () -> sessions.seal(f.state, f.state.published(), Action.ROLLBACK)).code());
        assertEquals(18, f.entries.size());

        sessions.advance();
        sessions.dispatch();
        sessions.advance();
        verify(f.reader).sample("topic", f.sourceId, 0, 16);
        verify(f.reader, never()).sample("topic", f.sourceId, 0, 32);
        // 两批共 32 帧，首帧缺员。31 笔未结清时剩余空间不足下一批。
        assertEquals(34, f.entries.size());
        f.revision.incrementAndGet();
        when(f.db.lock(f.actor.spaceId(), "g")).thenAnswer(call -> {
          fenced.countDown();
          return f.revision.get();
        });
      } finally {
        release.countDown();
      }
      assertTrue(fenced.await(10, TimeUnit.SECONDS));
      verify(f.sink, times(1)).put(any(), any());
      verify(f.sink, never()).query(any());
      assertEquals(34, f.entries.size());
    }
  }

  @Test void changedControlRevisionBetweenReservationAndPutBlocksNetwork() throws Exception {
    var f = runningSession();
    when(f.protection.check("token", f.actor, f.state.run(), PointProtection.Check.ACTIVE)).thenReturn(host);
    try (var sessions = f.sessions) {
      sessions.advance();
      assertEquals(17, f.entries.size());
      var fenced = new CountDownLatch(1);
      // 预留提交后、出网放行前换版。新修订不能被旧任务的失败处理暂停。
      when(f.db.lock(f.actor.spaceId(), "g")).thenReturn(2L, 3L).thenAnswer(call -> {
        fenced.countDown();
        return 3L;
      });
      sessions.dispatch();
      assertTrue(fenced.await(10, TimeUnit.SECONDS));
      assertEquals(18, f.entries.size());
      verify(f.sink, never()).put(any(), any());
      verify(f.sink, never()).query(any());
      verify(f.db, never()).update(any(), any(), any(), anyLong(), any());
    }
  }

  @Test void invalidDeliveryLimitsFailAtStartup() {
    for (int concurrency : List.of(0, 33)) {
      assertThrows(IllegalArgumentException.class, () -> new PointDelivery(System::nanoTime, concurrency, 1));
    }
    for (int capacity : List.of(0, 1025)) {
      assertThrows(IllegalArgumentException.class, () -> new PointDelivery(System::nanoTime, 1, capacity));
    }
    for (int limit : List.of(31, 65537)) {
      assertThrows(IllegalArgumentException.class, () ->
          new PointSessions(null, null, null, null, "topic", "plant", Map.of(), 1, 1, 1, limit));
    }
  }

  @Test void concurrentStopWinsEvenIfOriginalReferencesHaveAlreadyBeenReleased() throws Exception {
    var db = mock(PointRuleMapper.class);
    var protection = mock(PointProtection.class);
    var sessions = mock(PointSessions.class);
    var actor = new Actor("tenant", "org", "plant-a", "operator", "service", Long.MAX_VALUE);
    var body = Files.readAllBytes(Path.of("../docs/point-admission/frozen.json"));
    var payload = new String(body, java.nio.charset.StandardCharsets.UTF_8);
    var snapshot = Files.readString(Path.of("../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json"));
    var hash = PackageDigest.ofBytes(body).value();
    var current = new Material("run", "operator", "g", "1", digest, hash, payload, snapshot, "V3");
    var candidate = new Material("candidate", "operator", "g", "2", digest, hash, payload, snapshot, "V4");
    var before = new State(Scope.of(actor), "g", 3, candidate, current, Status.RUNNING, null, 1, "worker", "s");
    var stopped = new State(Scope.of(actor), "g", 4, candidate, current, Status.STOPPED, null, 1, "worker", "s");
    var intent = new Intent("late", Action.ACTIVATE, "3", null, null, null, "run", "run", "V3", "1");
    when(protection.authorize("token", "plant-a")).thenReturn(actor);
    when(db.byOperation("plant-a", "run")).thenReturn(ControlJson.write(before));
    when(db.state("plant-a", "g")).thenReturn(ControlJson.write(stopped));
    when(db.finish(eq("plant-a"), eq("late"), anyString(), anyString())).thenReturn(1);

    var service = new PointLifecycle(db, null, protection, sessions, "plant-a");
    var rejected = service.submit("token", "plant-a", intent);
    assertEquals("REJECTED", rejected.phase());
    assertEquals("CONTROL_REVISION_CONFLICT", rejected.reason());
    verify(protection, never()).check(anyString(), any(), eq(current), any());
    verify(protection, never()).acquire(anyString(), any(), any());
    verifyNoInteractions(sessions);
  }

  @Test void invalidPointBatchFailsBeforeOpeningSource() {
    for (int size : List.of(0, 33)) {
      var failure = assertThrows(IllegalArgumentException.class,
          () -> new PointSessions(null, null, null, null, "topic", "plant", Map.of(), size));
      assertEquals("POINT_BATCH_SIZE_INVALID", failure.getMessage());
    }
  }

  @Test void unknownAuthorityStopsBeforeSamplingOrAppending() {
    var running = new State(scope, "g", 2, v3, run, Status.RUNNING, null, 1, "worker", "s");
    var db = mock(PointRuleMapper.class);
    var source = mock(KafkaAcquisitionSource.class);
    var protection = mock(PointProtection.class);
    var tx = mock(TransactionTemplate.class);
    doAnswer(call -> {
      call.getArgument(0, java.util.function.Consumer.class).accept(null);
      return null;
    }).when(tx).executeWithoutResult(any());
    when(db.state("plant", "g")).thenReturn(ControlJson.write(running))
        .thenThrow(new IllegalStateException("authority unavailable"));
    when(db.lock("plant", "g")).thenReturn(2L);
    var sessions = new PointSessions(db, tx, protection, source, "topic", "plant");
    sessions.changed(running, Action.START, "token");
    sessions.advance();
    sessions.advance();
    verify(db).update("plant", "g", run.owner(), 3, ControlJson.write(running.pause("POINT_PROGRESS_UNKNOWN")));
    verify(db, never()).append(anyString(), anyLong(), anyString());
    verifyNoInteractions(source, protection);
  }

  @Test void replayIsReadOnlyAndBoundToActorSpaceAndOriginalIntent() {
    var db = mock(PointRuleMapper.class);
    var protection = mock(PointProtection.class);
    var sessions = mock(PointSessions.class);
    var service = new PointLifecycle(db, null, protection, sessions, "plant");
    var actor = new Actor("tenant", "org", "plant", "operator", "service", Long.MAX_VALUE);
    when(protection.authorize("token", "plant")).thenReturn(actor);
    var intent = graph(Action.START, "1");
    var receipt = new PointLifecycle.Receipt(intent, "CONFIRMED", null, "RUNNING", "2", run.owner());
    var request = ControlJson.write(new PointLifecycle.Request(scope, intent));
    when(db.ticket("plant", "request")).thenReturn(new Ticket("plant", "request", "operator",
        request, ControlJson.write(receipt), null));
    assertEquals(receipt, service.submit("token", "plant", intent));
    assertEquals(receipt, service.query("token", "plant", "request", null, "g"));
    assertThrows(RunStartException.class, () -> service.query("token", "plant", "request", null, "other"));
    assertThrows(RunStartException.class, () -> service.submit("token", "other", intent));
    assertThrows(RunStartException.class, () -> service.submit("token", "plant", graph(Action.PUBLISH, "1")));
    when(protection.authorize("token", "plant")).thenReturn(
        new Actor("tenant", "org", "plant", "other", "service", Long.MAX_VALUE));
    assertThrows(RunStartException.class, () -> service.submit("token", "plant", intent));
    verify(db, never()).reserve(any());
    verifyNoInteractions(sessions);
  }
}
