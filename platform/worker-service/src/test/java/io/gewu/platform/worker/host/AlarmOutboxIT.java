package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.*;
import io.gewu.platform.worker.ingress.AlarmIngress;
import io.gewu.platform.worker.ingress.PumpTestTimeline;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 隔离新修订只复用旧图五个包的计算与 mapping 原件校验。没有控制签发或正式运行许可。 */
class AlarmOutboxIT {
  @Test void originalAlarmFrameOwnsBothMappingAndTheSingleOrderedEffect(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      for (var mode : List.of("local", "external")) {
        var dir = Files.createDirectory(root.resolve(mode));
        exercise(kafka, dir, new OriginalPumpReports(mode, dir), null);
      }
    }
  }

  void exercise(SchedulerKafka kafka, Path dir, OriginalPumpReports input,
                java.util.function.Consumer<AlarmJournalExport.Sample> export) throws Exception {
    var target = new ExecutionPlan.HttpReceipt(id("alarm-loopback"), new Revision("1"),
        EventStateCodec.digest(List.of("isolated-event-contract", input.mode, "sustained-alarm.out")));
    try (var graph = new AlarmGraphFixture(dir, input.temperature, "alarm-outbox-" + input.mode);
         var peer = new PowerHttpIT.Peer(Files.createDirectory(dir.resolve("outbox-peer")), target, false, true)) {
      var request = graph.request;
      var command = request.command();
      var original = command.plan();
      assertNull(original.alarmDelivery());
      var revision = EventStateCodec.digest(List.of("isolated-alarm-revision", original.graphFingerprint(), target));
      var plan = AlarmPlan.alarm(revision, original.nodes(), target);
      assertNotEquals(original.graphFingerprint(), plan.graphFingerprint());
      assertNotEquals(original.planFingerprint(), plan.planFingerprint());
      assertEquals("ALARM_DELIVERY_RUNTIME_UNAVAILABLE", assertThrows(IllegalArgumentException.class,
          () -> AlarmPlan.verify(plan)).getMessage());

      var client = new PackageMaterialClient("http://127.0.0.1:" + graph.server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10));
      var run = id(command.runScope());
      var group = new BusinessKey(id("groups"), input.temperature.ref().groupId());
      var timeline = new PumpTestTimeline(input.temperature, input.partition, input.mode.equals("local") ? 1 : 801,
          input.base, input.ttl, id("hourly"), run);
      var archive = new RuntimeArchive(Files.createDirectory(dir.resolve("archive")), WorkerPreparationCodec.MAX_BYTES);
      var layout = request.compile(AlarmGraphFixture.AVAILABLE).partitions();
      try (var packages = EventPackages.load(dir, client, request.host().sdkDigest(), command, original);
           var stages = new Bound(kafka, peer, archive, layout, packages, plan.planFingerprint())) {
        for (int i = 0; i < AlarmPlan.IDS.size(); i++) {
          var node = packages.node(i);
          var part = new Partition(request.ref().spaceId(), run, request.version(), node.nodeId(),
              layout.partition(node.nodeId(), group));
          var log = new AlarmTestLog(kafka, archive, part, request.format(), plan.planFingerprint(),
              i == 2 ? AlarmTestLog.Mode.ORIGINAL : AlarmTestLog.Mode.AUDIT);
          stages.logs.add(log);
          var next = i == 4 ? null : packages.node(i + 1).nodeId();
          if (i == 2) stages.parts.add(stages.open(group.value()));
          else stages.parts.add(new EventPartition(log.journal, archive, layout, plan.planFingerprint(),
              node, next, group.value()));
          if (i >= 2) stages.hosts.add(AlarmReceiptLossIT.host(i, packages, request, part, timeline));
        }

        var parser = new AlarmSource(input.temperature, packages, stages.parts.get(0), group);
        var actions = input.sample.required("actions");
        int index = 0;
        int samples = 0;
        int step = 0;
        for (var stop : PumpTestTimeline.STOPS) {
          while (samples < stop.count()) {
            var row = actions.get(index++);
            assertEquals(index, row.required("order").intValue());
            assertEquals("s" + ++samples, row.required("id").stringValue());
            var frames = timeline.sample(input.original(row), input.base + row.required("at").longValue() * 1000);
            var data = frames.stream().filter(f -> f.branchId().equals(timeline.alarm.branchId())).findFirst().orElseThrow();
            parser.take(new AlarmIngress.Taken(data, null), false);
          }
          var controls = switch (stop.count()) {
            case 24 -> List.of("progress", "coverage", "timer");
            case 42 -> List.of("timer");
            case 48 -> List.of("progress", "coverage");
            case 50 -> List.of("expire");
            default -> throw new AssertionError(stop);
          };
          for (var action : controls) {
            var row = actions.get(index++);
            assertEquals(index, row.required("order").intValue());
            assertEquals(action, row.required("action").stringValue());
            assertEquals(stop.seconds(), row.required("at").longValue());
          }
          var progress = timeline.progress(stop);
          for (var frame : progress) parser.take(new AlarmIngress.Taken(frame, null), false);
          stages.forward(request, packages, group, progress.get(1), step++);
          stages.counted(archive, Math.min(step, 2));
          if (step == 1) stages.lose(input.base);
          if (step == 2) stages.waiting(input.base);
        }
        assertEquals(57, index);
        assertEquals(50, samples);
        assertEquals(4, step);
        stages.resolve(input.mode, plan, export);
        stages.counted(archive, 2);
      }
    }
  }

  /** 独立于交付日志的测试持有者，跨日志重开存活。没有现场持久化、撤权服务或进程崩溃证明。 */
  static class Bound extends AlarmReceiptLossIT.Stages
      implements AlarmFence.Holder, DeliveryJournal.Access {
    final SchedulerKafka kafka;
    final PowerHttpIT.Peer peer;
    final RuntimeArchive archive;
    final LogicalPartitionPlan layout;
    final EventPackages packages;
    final PackageDigest graph;
    final KafkaBatchLog.Binding log;
    AlarmOutbox outbox;
    AlarmFence.Scope scope;
    AlarmFence.Seal seal;
    AlarmBatch.Output trigger;
    long epoch;
    boolean revoked;
    int holds;

    Bound(SchedulerKafka kafka, PowerHttpIT.Peer peer, RuntimeArchive archive, LogicalPartitionPlan layout,
          EventPackages packages, PackageDigest graph) throws Exception {
      this(kafka, peer, archive, layout, packages, graph, kafka.newLog());
    }

    Bound(SchedulerKafka kafka, PowerHttpIT.Peer peer, RuntimeArchive archive, LogicalPartitionPlan layout,
          EventPackages packages, PackageDigest graph, KafkaBatchLog.Binding deliveryLog) {
      this.kafka = kafka;
      this.peer = peer;
      this.archive = archive;
      this.layout = layout;
      this.packages = packages;
      this.graph = graph;
      log = deliveryLog;
    }

    private AlarmTestLog source() { return logs.get(2); }
    @Override public Lookup lookup(Boundary ref) { return source().journal.lookup(ref); }
    @Override public RuntimeCommit committed(Boundary ref) { return source().journal.committed(ref); }

    @Override public void requireWriter(long lease) {
      if (revoked || epoch != lease) throw new SecurityException("TEST_LEASE_DENIED");
      source().journal.current();
    }

    @Override public Optional<AlarmFence.Seal> latest(AlarmFence.Scope expected, long lease) {
      requireWriter(lease);
      if (!scope.equals(expected)) throw new SecurityException("TEST_SCOPE_DENIED");
      return Optional.ofNullable(seal);
    }

    @Override public boolean create(AlarmFence.Seal previous, RuntimeDelivery confirmed, AlarmFence.Seal next) {
      requireWriter(next.epoch());
      if (!Objects.equals(previous, seal) || !scope.equals(next.scope()) || next.equals(seal)) return false;
      if (previous != null) {
        assertNotNull(confirmed.confirmation());
        assertEquals(confirmed, previous.attempt().reconcile(confirmed));
        assertEquals(confirmed, outbox.receipts.item(previous.attempt().effectId()).attempts().get(0).delivery());
      } else assertNull(confirmed);
      assertEquals(next.anchor(), outbox.receipts.anchor());
      assertEquals(Outcome.COMMITTED, lookup(next.attempt().committed()).outcome());
      seal = next;
      holds++;
      return true;
    }

    EventPartition open(Identity group) {
      var http = peer.lookupClient();
      scope = new AlarmFence.Scope(source().origin, graph, group, peer.target, http.binding().endpoint());
      var journal = source().journal;
      epoch++;
      assertThrows(SecurityException.class, () -> new AlarmFence(scope, epoch, null, journal.current().head()));
      outbox = new AlarmOutbox(scope, packages.node(2), kafka.settings(), log, archive, journal, this, epoch, this, http);
      return new EventPartition(journal, archive, layout, graph, packages.node(2), id("mapping"), group, null, outbox);
    }

    private void reopen() {
      outbox.close();
      source().reopen();
      parts.set(2, open(scope.group()));
      assertThrows(SecurityException.class, () -> requireWriter(epoch - 1));
    }

    private AlarmBatch.Output changed(AlarmBatch.Output row, boolean envelope) {
      var e = row.event();
      var fields = new TreeMap<>(e.payload().values());
      if (!envelope) fields.put("evidenceId", new TextValue("changed"));
      var value = new OutputRecord(e.recordKind(), e.entityKey(), e.eventTime(), new ObjectValue(fields),
          e.quality(), e.change());
      return new AlarmBatch.Output(row.sample(), row.trigger(), new EventRecord(
          envelope ? id("another-envelope") : e.eventId(), value, e.trace()));
    }

    @Override void append(int i, byte[] raw, ManagedTimeHost.Snapshot state, long clock, Calculation cause,
                          List<AlarmBatch.Output> outputs) {
      if (i != 2 || outputs.isEmpty()) {
        super.append(i, raw, state, clock, cause, outputs);
        return;
      }
      assertEquals(1, outputs.size());
      var original = outputs.get(0);
      var prior = source().journal.current().head();
      for (var changeEnvelope : List.of(false, true)) {
        var conflict = changed(trigger == null ? original : trigger, changeEnvelope);
        assertEquals("ALARM_EVENT_CONFLICT", assertThrows(IllegalStateException.class,
            () -> super.append(i, raw, state, clock, cause, List.of(original, conflict))).getMessage());
        assertEquals(prior, source().journal.current().head());
      }

      if (trigger == null) {
        // 登记后、提交前中断。隔离旧事务查实未提交，同批相同候选只生成一条交接和责任。
        trigger = original;
        source().interruptRegistration = true;
        assertEquals("TEST_REGISTER_REPLY_LOST", assertThrows(IllegalStateException.class,
            () -> super.append(i, raw, state, clock, cause, outputs)).getMessage());
        assertThrows(IllegalStateException.class, outbox::publish);
        reopen();
        assertEquals(Outcome.NOT_COMMITTED, source().recovered.outcome());
        assertEquals(prior, source().journal.current().head());
        super.append(i, raw, state, clock, cause, List.of(original, original));
      } else {
        // 恢复已写 Kafka，但控制结算响应未知。只重开原批，不重新执行恢复算子。
        source().interruptSettlement = true;
        assertEquals("TEST_COMMIT_REPLY_LOST", assertThrows(IllegalStateException.class,
            () -> super.append(i, raw, state, clock, cause, List.of(trigger, original))).getMessage());
        assertThrows(IllegalStateException.class, outbox::publish);
        assertEquals(prior, outbox.receipts.scanned());
        assertEquals(1, parts.get(i).size());
        source().interruptSettlement = false;
        reopen();
        assertEquals(Outcome.COMMITTED, source().recovered.outcome());
        assertEquals(source().recovered.requested(), source().journal.current().head());
        assertEquals(state, parts.get(i).state);
        assertArrayEquals(raw, parts.get(i).input(1));
      }
      var frame = committed(source().journal.current().head());
      assertEquals(1, frame.handoffs().size());
      var route = frame.handoffs().get(0);
      var row = frame.calculations().get(route.calculationIndex()).results().get(0);
      assertEquals(original.event().eventId(), row.resultKey());
      assertEquals(1, row.targets().size());
      var target = row.targets().get(0);
      assertNotEquals(row.resultKey(), target.payloadRef());
      assertEquals(original.event().payload().values().get("eventId"), new TextValue(target.payloadRef().value()));
      assertEquals(route.payloadDigest(), target.payloadDigest());
      assertEquals(original.event(), outbox.events.read(target));
      assertEquals(parts.get(2).state, EventStateCodec.read(archive.read(frame.stateDigest()))
          .restore(packages.node(2), scope.group()));
    }

    void lose(long base) throws Exception {
      assertEquals(base + 60000, trigger.event().eventTime().instant().toEpochMilli());
      assertEquals(0, holds);
      var result = outbox.publish().orElseThrow();
      assertEquals(UNKNOWN, result.evidence().finding());
      assertEquals(1, holds);
      assertEquals(result.attempt(), seal.attempt());
      assertEquals(trigger.event().eventId(), seal.envelope());
      assertEquals(seal.anchor(), outbox.receipts.anchor());
      assertFalse(create(null, null, seal));
      assertEquals(List.of(seal.attempt().effectId().value()), peer.rows("applied"));
      assertEquals(source().origin, outbox.receipts.releaseThrough());
      assertTrue(peer.rows("lookup-requests").isEmpty());
      assertEquals(1, peer.rows("put-requests").size());
      reopen();
      var head = source().journal.current().head();
      var frame = committed(head);
      assertTrue(outbox.events.select(List.of(frame), List.of(trigger)).isEmpty());
      for (var envelope : List.of(false, true))
        assertThrows(IllegalStateException.class,
            () -> outbox.events.select(List.of(frame), List.of(changed(trigger, envelope))));
      var persisted = seal;
      seal = null;
      assertEquals("ALARM_SEAL_MISMATCH", assertThrows(SecurityException.class,
          () -> new AlarmFence(scope, epoch, this, head)).getMessage());
      seal = persisted;
      assertThrows(SecurityException.class, () -> new AlarmFence(scope, persisted.epoch(), this, head));
      var empty = kafka.newLog();
      assertEquals("DELIVERY_ANCHOR_MISSING", assertThrows(IllegalStateException.class,
          () -> new AlarmOutbox(scope, packages.node(2), kafka.settings(), empty, archive,
              source().journal, this, epoch, this, peer.lookupClient())).getMessage());
      assertEquals(1, peer.rows("put-requests").size());
      assertThrows(SecurityException.class, () -> new AlarmFence(scope, epoch, null, head));
      for (var part : List.of(new Partition(head.partition().spaceId(), id("another-run"),
          head.partition().version(), head.partition().stageId(), id("p0")),
          new Partition(head.partition().spaceId(), head.partition().runScope(), head.partition().version(),
              head.partition().stageId(), id("p1")))) {
        var wrong = new Boundary(part, head.ownerEpoch(), head.commitSeq(), head.frameDigest());
        assertThrows(SecurityException.class, () -> new AlarmFence(scope, epoch, this, wrong));
      }
      var other = new ExecutionPlan.HttpReceipt(id("another-receiver"), peer.target.bindingRevision(),
          peer.target.resourceDigest());
      var wrongTarget = new AlarmFence.Scope(scope.origin(), graph, scope.group(), other, scope.endpoint());
      assertThrows(SecurityException.class, () -> new AlarmFence(wrongTarget, epoch, this, head));
    }

    void waiting(long base) throws Exception {
      var state = outbox.receipts.progress(outbox.binding);
      assertEquals(1, state.inFlight());
      assertEquals(1, state.pending());
      assertEquals(0, state.confirmed());
      assertEquals(2, parts.get(2).outputs().size());
      var event = EventPartition.EVENTS.decode(parts.get(2).outputs().get(1));
      assertEquals(base + 105000, event.eventTime().instant().toEpochMilli());
      assertEquals(trigger.event().payload().values().get("episodeId"), event.payload().values().get("episodeId"));
      assertEquals(new TextValue("RECOVERED"), event.payload().values().get("transition"));
      assertTrue(outbox.receipts.items(outbox.binding, 1, 1).get(0).attempts().isEmpty());
      revoked = true;
      assertThrows(SecurityException.class, outbox::publish);
      revoked = false;
      assertTrue(peer.rows("lookup-requests").isEmpty());
      var blocked = outbox.publish().orElseThrow();
      assertEquals(UNKNOWN, blocked.evidence().finding());
      assertEquals(seal.attempt(), blocked.attempt());
      assertEquals(1, holds);
      assertEquals(1, peer.rows("put-requests").size());
    }

    void resolve(String mode, ExecutionPlan plan, java.util.function.Consumer<AlarmJournalExport.Sample> export)
        throws Exception {
      var heads = logs.stream().map(entry -> entry.journal.current().head()).toList();
      var first = seal;
      Files.createFile(peer.store.resolve("lookup-resumed"));
      var lookup = outbox.publish().orElseThrow();
      assertEquals(CONFIRMED, lookup.evidence().finding());
      assertEquals(first.attempt(), lookup.attempt());
      assertEquals(1, holds);
      assertEquals(1, peer.rows("put-requests").size());
      assertEquals(first.attempt().committed(), outbox.receipts.releaseThrough());
      var triggerProof = AlarmAuthoritySample.confirmed(kafka, log, outbox.receipts, first);
      var sent = outbox.publish().orElseThrow();
      assertEquals(CONFIRMED, sent.evidence().finding());
      assertEquals(sent.attempt(), seal.attempt());
      assertNotEquals(first.attempt().effectId(), seal.attempt().effectId());
      assertEquals(2, holds);
      var recoveryProof = AlarmAuthoritySample.confirmed(kafka, log, outbox.receipts, seal);
      long confirmingEpoch = epoch;
      reopen();
      assertTrue(outbox.publish().isEmpty());
      assertEquals(2, holds);
      assertEquals(2, outbox.receipts.progress(outbox.binding).confirmed());
      assertEquals(heads.get(2), outbox.receipts.releaseThrough());
      assertEquals(heads, logs.stream().map(entry -> entry.journal.current().head()).toList());
      AlarmAuthoritySample.replay(id("isolated-" + mode), source(), first, seal, triggerProof, recoveryProof);
      assertEquals(2, holds);
      var rows = Files.readAllLines(peer.store.resolve("receipt-events.tsv"));
      assertEquals(4, rows.size());
      assertTrue(Set.of("local", "external").contains(mode));
      var evidence = new ArrayList<String>();
      for (int i = 0; i < rows.size(); i++) {
        var fields = rows.get(i).split("\t", -1);
        assertEquals(10, fields.length);
        var attempt = i == 3 ? seal.attempt() : first.attempt();
        assertEquals(List.of("PUT", "GET", "GET", "PUT").get(i), fields[0]);
        assertEquals(List.of("MOVE", "BLOCKED", "FOUND", "MOVE").get(i), fields[1]);
        assertEquals(peer.target.targetId().value(), fields[2]);
        assertEquals(attempt.effectId().value(), fields[3]);
        assertEquals(attempt.attemptId().value(), fields[4]);
        assertEquals(attempt.target().payloadDigest().value(), fields[5]);
        assertTrue(Long.parseLong(fields[6]) > 0);
        evidence.add(String.join("\t", mode, fields[0], fields[1], fields[3], fields[4], fields[5], fields[6]));
      }
      for (int i = 0; i < 2; i++) {
        var attempt = (i == 0 ? first : seal).attempt();
        var confirmed = outbox.receipts.item(attempt.effectId()).attempts().get(0).delivery();
        assertNotNull(confirmed.confirmation());
        assertEquals(confirmed, attempt.reconcile(confirmed));
        new RuntimeJsonCodec().requireDelivery(committed(attempt.committed()), lookup(attempt.committed()), confirmed);
        var bytes = Files.readAllBytes(peer.store.resolve(attempt.effectId().value() + ".effect"));
        assertArrayEquals(parts.get(2).outputs().get(i).getBytes(UTF_8), bytes);
        attempt.target().requirePayload(bytes);
      }
      assertEquals(2, peer.rows("applied").size());
      assertTrue(peer.rows("conflicts").isEmpty());
      // 临时目录由测试框架释放，单独留下已经与原尝试和落盘字节核对的接收端字段。
      Files.write(Path.of("target/alarm-outbox-" + mode + ".tsv"), evidence, UTF_8);
      if (export != null) export.accept(AlarmJournalExport.capture(mode, this, plan, null,
          first, triggerProof, seal, recoveryProof, confirmingEpoch));
    }

    @Override public void close() {
      try {
        if (outbox != null) outbox.close();
      } finally {
        super.close();
      }
    }
  }
}
