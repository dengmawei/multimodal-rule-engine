package io.gewu.platform.worker.commit;

import static io.gewu.platform.workbench.graph.application.ReleaseTrial.ROWS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.examples.fields.DataInput;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.workbench.graph.application.ReleaseTrial;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PreparedSamplingRun.Input;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import tools.jackson.databind.json.JsonMapper;

/** 独占回环数据通道。仅从已提交批交接，控制决定只读复核，禁止在 MySQL 事务内出网。 */
public final class ReleasePartitions {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity VERSION = new Identity("sampling-v1");
  private static final Identity READER = new Identity("audit");
  private static final Map<String, List<Double>> EXPECTED = Map.of(
      "P101", List.of(.75, .75, 1.), "P102", List.of(3., 4., 4.));

  private final Map<Identity, Change> states = new HashMap<>();
  private final PartitionJournal journal;
  private final Permit owner;
  private PointStream points;
  private HttpDelivery delivery;

  private ReleasePartitions(SchedulerKafka broker, Permit owner, Consumer<Permit> check) throws Exception {
    this.owner = owner;
    var start = new Boundary(owner.partition(), 0, 0, PackageDigest.ofBytes(new byte[0]));
    var access = new PartitionJournal.Access() {
      public void requireWriter(Permit permit) {
        assertEquals(owner, permit);
        check.accept(permit);
      }
      public void requireAccepted(PartitionBatch batch) {
        assertEquals(owner, batch.writer());
        assertEquals(1, batch.steps().size());
        var step = batch.steps().get(0);
        assertEquals(ROWS.get((int) step.position()).assetId(), step.trigger().groupId().value());
      }
    };
    journal = KafkaBatchLog.open(broker.settings(), broker.newLog(), start, VERSION, owner, access);
  }

  private void track(List<PointStream.Binding> bindings) {
    assertEquals(2, bindings.size());
    points = journal.trackPoints(owner, bindings, new PointStream.Access() {
      public void requireWrite(Permit permit, PointStream.Binding binding) {
        assertEquals(owner, permit);
        assertTrue(bindings.contains(binding));
        assertEquals(2, binding.upstream().size());
        assertTrue(binding.upstream().stream().allMatch(k -> k.assetId().equals(binding.point().assetId())));
      }
      public void requireRead(Permit permit, PointStream.Binding binding, Identity subscriber) {
        requireWrite(permit, binding);
        assertEquals(READER, subscriber);
      }
    });
  }

  private void deliver(ReceiptPeer peer, Consumer<Permit> check) {
    var client = peer.client(io.gewu.platform.worker.delivery.HttpTarget.Capability.LOOKUP, 1, 5000);
    delivery = new HttpDelivery(journal, owner, (permit, binding) -> {
      assertEquals(client.binding(), binding);
      check.accept(permit);
    }, List.of(new HttpDelivery.Route(client, 12, 65536)));
  }

  private HttpDelivery.Result poll(ReceiptPeer peer) throws Exception {
    return delivery.poll(peer.target.targetId()).toCompletableFuture().get(30, SECONDS);
  }

  private Step append(Step step) {
    var batch = journal.preparePoints(new PartitionBatch(owner, journal.head(), new Identity(UUID.randomUUID().toString()),
        VERSION, List.of(step)));
    assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
    assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
    var saved = journal.committed(batch.reference().result().commitSeq()).steps().get(0);
    states.put(saved.trigger().groupId(), saved.changes().get(0));
    return saved;
  }

  private List<PointEvent> read(SamplingActivation grant, int count) {
    var rows = new ArrayList<PointEvent>();
    for (var output : grant.outputs()) {
      var key = output.point();
      var asset = key.assetId().value();
      assertEquals(asset + ".dp", key.businessPointId().value());
      var events = points.read(key, READER, journal.head(), 0, 10).events();
      assertEquals(EXPECTED.get(asset).subList(0, count),
          events.stream().map(e -> Double.parseDouble(e.value())).toList());
      for (int n = 0; n < count; n++) {
        assertEquals(n + 1, events.get(n).position());
        assertEquals(Instant.ofEpochSecond(n + 1).toString(), events.get(n).sampleTime());
      }
      var latest = points.initialize(key, READER, journal.head(), Instant.ofEpochSecond(count));
      assertEquals(events.get(count - 1).value(), latest.value());
      assertEquals(count, latest.startAfter());
      rows.addAll(events);
    }
    assertEquals(2 * count, rows.stream().map(PointEvent::eventId).distinct().count());
    return rows;
  }

  private void drain(ReceiptPeer peer, boolean change, Path folder) throws Exception {
    if (change) {
      peer.fault = ReceiptPeer.Fault.NONE;
      // 键级轮转允许另一泵先交付。未决泵只能查原尝试，不能用新的 PUT 越过队首。
      var other = poll(peer);
      assertEquals(HttpDelivery.Operation.PUT, other.operation());
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, other.status().progress().state());
      assertNotEquals(JSON.readTree(peer.requests.get(0).payload()).get("objectId"),
          JSON.readTree(peer.requests.get(1).payload()).get("objectId"));
      var result = poll(peer);
      assertEquals(HttpDelivery.Operation.GET, result.operation());
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, result.status().progress().state());
    }
    for (int n = change ? 2 : 0; n < (change ? 4 : 6); n++) {
      var result = poll(peer);
      assertEquals(HttpDelivery.Operation.PUT, result.operation());
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, result.status().progress().state());
    }
    assertEquals(HttpDelivery.Operation.IDLE, poll(peer).operation());
    assertEquals(0, delivery.backlog(peer.target.targetId()).outstanding());
    assertEquals(change ? 5 : 6, peer.requests.size());
    assertEquals(change ? 4 : 6, peer.effects.size());
    var effects = new ArrayList<Object>();
    var seen = new HashSet<String>();
    for (var item : peer.effects.values()) {
      var proof = item.proof();
      var progress = delivery.status(new Identity(proof.effectId())).progress();
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
      assertEquals(proof.receiptId(), progress.receiptId().value());
      assertEquals(1, progress.attemptNo());
      var body = JSON.readTree(item.payload());
      var object = body.get("objectId").asString();
      var at = body.at("/eventTime/epochSeconds").asInt();
      assertTrue(seen.add(object + "/" + at));
      var result = progress.delivery().result();
      assertEquals(result.outputId().value(), body.get("outputId").asString());
      assertEquals(result.trigger().groupId().value(), object);
      assertEquals(EXPECTED.get(object).get(at - 1), body.at("/fields/value").asDouble());
      if (change) assertFalse(object.equals("P101") ? at == 2 : at == 3);
      effects.add(Map.of("receipt", proof, "attempt", item.attemptId(), "body", body));
    }
    Files.writeString(folder.resolve(peer.target.targetId().value() + ".json"), JSON.writeValueAsString(effects));
  }

  /** 从正式已提交事件核对回环来源原文。概况不暴露原值，按原事件取样不得推进分区。 */
  private SamplingTrial.Row capture(PreparationLedger ledger, SamplingActivation grant, String group,
                                    String raw, List<RunDiagnostics.Member> members) {
    var head = journal.head();
    var trigger = journal.committed(head.commitSeq()).steps().get(0).trigger();
    var now = System.currentTimeMillis();
    var frame = new RunDiagnostics.Frame(owner, head, group, trigger.itemId().value(), "source",
        now, now + 15000, members, null, List.of(), true);
    ledger.observe(grant.ready().commandId(), frame, journal, batch -> {
      var step = batch.steps().get(0);
      var event = new SamplingEventJsonCodec().readEvent(new String(PartitionUpdate.decode(step.source()), UTF_8));
      var report = event.reports().get(0);
      assertEquals(trigger.itemId(), SamplingEventJsonCodec.sampleGroupId(event));
      assertEquals(report.payloadDigest(), PackageDigest.ofBytes(raw.getBytes(UTF_8)));
      var values = JSON.readTree(raw).get("properties");
      return new SamplingTrial.Row("source", event.rule().subjectId().value(), report.timestampMillis(),
          Map.of("inlet", values.get("inlet").asDouble(), "outlet", values.get("outlet").asDouble()));
    });
    var overview = ledger.diagnostics(new RunDiagnostics.Query(grant.ack(), null, null, null));
    assertEquals(List.of(frame), overview.frames());
    assertNull(overview.sample());
    var selected = ledger.diagnostics(new RunDiagnostics.Query(grant.ack(), group, "source", frame.eventId()));
    assertEquals(head, journal.head());
    return selected.sample();
  }

  public static void verify(PreparationLedger ledger, SamplingActivation grant, ExecutionPlan plan,
      DataStreamContract stream, MultiRoleSnapshot snapshot, Path folder, Consumer<Permit> check, ReleaseTrial trial)
      throws Exception {
    var byStage = new LinkedHashMap<Identity, ReleasePartitions>();
    var byNode = new HashMap<String, ReleasePartitions>();
    var command = grant.ready().commandId();
    try (var broker = new SchedulerKafka(); var archive = new ReceiptPeer("archive"); var notify = new ReceiptPeer("notify")) {
      broker.start();
      try {
        for (var stage : plan.stages()) {
          var permit = grant.permits().stream().filter(p -> p.partition().stageId().equals(stage.stageId()))
              .findFirst().orElseThrow();
          var channel = new ReleasePartitions(broker, permit, check);
          byStage.put(stage.stageId(), channel);
          assertEquals(1, stage.nodeIds().size());
          byNode.put(stage.nodeIds().get(0).value(), channel);
        }
        var point = byNode.get("point");
        point.track(ledger.pointBindings(command, point.owner, 15000));
        var each = byNode.get("archive");
        var changed = byNode.get("notify");
        each.deliver(archive, check);
        changed.deliver(notify, check);
        var resolver = snapshot.resolver();
        var heads = new ArrayList<Object>();
        var latest = new LinkedHashMap<String, RunDiagnostics.Member>();
        var samples = new ArrayList<SamplingTrial.Row>();
        for (int n = 0; n < ROWS.size(); n++) {
          var row = ROWS.get(n);
          var device = new Identity("D" + row.assetId().substring(1));
          var raw = JSON.writeValueAsString(Map.of("deviceId", device.value(), "timestamp", row.atMillis(),
              "properties", row.values()));
          var readings = new DataStreamJsonCodec().parse(stream, 0, n, raw);
          var inputs = new ArrayList<io.gewu.platform.sdk.InputEvent>();
          for (var reading : readings) {
            var resolved = resolver.resolve(reading).orElseThrow();
            assertEquals(row.assetId(), resolved.target().businessPoint().assetId().value());
            inputs.add(DataInput.reading(resolved, new Identity("raw-" + n + "-" + inputs.size())));
          }
          var roles = Set.of(new Identity("inlet"), new Identity("outlet"));
          var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(stream.ref()), device),
              new Identity(row.assetId()), SamplingEvent.Policy.PER_REPORT, roles);
          var report = new SamplingEvent.Report(readings.get(0).source(), device, row.atMillis(), roles,
              PackageDigest.ofBytes(raw.getBytes(UTF_8)));
          var event = rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow();
          var inbox = new HashMap<Identity, List<StageInput>>();
          for (var entry : byStage.entrySet()) {
            var channel = entry.getValue();
            var prior = channel.states.get(rule.subjectId());
            var input = new Input(n, row.atMillis(), event, channel == byNode.get("source") ? inputs : List.of(),
                inbox.getOrDefault(entry.getKey(), List.of()), prior);
            if (n == 1 && channel == byNode.get("join")) {
              var wrong = new Input(n, row.atMillis(), event, List.of(), input.upstream(),
                  channel.states.get(new Identity("P101")));
              assertThrows(IllegalArgumentException.class, () -> ledger.sample(command, channel.owner, wrong));
            }
            var saved = channel.append(ledger.sample(command, channel.owner, input));
            for (var message : saved.downstream())
              inbox.computeIfAbsent(message.stage(), ignored -> new ArrayList<>()).add(message);
          }

          latest.put(row.assetId(), new RunDiagnostics.Member(row.assetId(), RunDiagnostics.State.VALID,
              Instant.ofEpochMilli(row.atMillis()).toString(), null));
          var sample = byNode.get("source").capture(ledger, grant, snapshot.ref().groupId().value(),
              raw, List.copyOf(latest.values()));
          assertEquals(row, sample);
          samples.add(sample);

          if (n == 1) {
            var before = point.read(grant, 1);
            var cut = byStage.values().stream().map(c -> c.journal.head()).toList();
            trial.verify();
            assertEquals(cut, byStage.values().stream().map(c -> c.journal.head()).toList());
            assertEquals(before, point.read(grant, 1));
            assertTrue(archive.requests.isEmpty() && notify.requests.isEmpty());
            heads.add(Map.of("before", cut, "after", byStage.values().stream().map(c -> c.journal.head()).toList()));
          }
        }
        Files.writeString(folder.resolve("confirmed-samples.json"), JSON.writeValueAsString(samples));
        var events = point.read(grant, 3);
        Files.writeString(folder.resolve("points.json"), JSON.writeValueAsString(events));
        Files.writeString(folder.resolve("isolation.json"), JSON.writeValueAsString(heads));
        notify.fault = ReceiptPeer.Fault.LOST;
        var lost = changed.poll(notify);
        assertEquals(ResultDelivery.State.UNKNOWN, lost.status().progress().state());
        each.drain(archive, false, folder);
        assertEquals(1, notify.effects.size());
        changed.drain(notify, true, folder);
        assertEquals(lost.attempt().effectId().value(), notify.requests.get(2).effectId());
        assertEquals(lost.attempt().attemptId().value(), notify.requests.get(2).attemptId());
        Files.writeString(folder.resolve("lookup.json"), JSON.writeValueAsString(notify.requests.subList(0, 3)));
      } finally {
        for (var channel : byStage.values()) {
          if (channel.delivery != null) channel.delivery.close();
          channel.journal.close();
        }
      }
    }
  }
}
