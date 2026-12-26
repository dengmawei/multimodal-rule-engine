package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.examples.fields.DataInput;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PreparedSamplingRun.Input;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import tools.jackson.databind.json.JsonMapper;

/** 独占 Kafka 每阶段两个分区。业务输入从固定测试切点开始，状态只从已提交日志读取。 */
public final class TransferChannels implements AutoCloseable {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity VERSION = new Identity("sampling-v1");
  private final SchedulerKafka broker = new SchedulerKafka();
  private final ReceiptPeer notify = new ReceiptPeer("notify");
  private final ReceiptPeer archive = new ReceiptPeer("archive");
  private final PreparationLedger ledger;
  private final ExecutionPlan plan;
  private final MultiRoleSnapshot snapshot;
  private final DataStreamContract stream;
  private final Path folder;
  private final Consumer<Permit> check;
  private final Map<String,PartitionJournal> logs = new LinkedHashMap<>();
  private final Map<String,PointStream> points = new HashMap<>();
  private final Map<Identity,String> names = new HashMap<>();
  private final List<Object> subscriptions = new ArrayList<>();
  private PointSubscription subscription;
  private HttpDelivery blocked;

  public TransferChannels(PreparationLedger ledger, ExecutionPlan plan, MultiRoleSnapshot snapshot,
      DataStreamContract stream, Path folder, Consumer<Permit> check) throws Exception {
    this.ledger = ledger;
    this.plan = plan;
    this.snapshot = snapshot;
    this.stream = stream;
    this.folder = folder;
    this.check = check;
    for (var stage : plan.stages()) names.put(stage.stageId(), stage.nodeIds().get(0).value());
  }

  private String key(Permit p) {
    return names.get(p.partition().stageId()) + "/" + p.partition().partitionId().value();
  }

  private Permit owner(SamplingActivation grant, String key) {
    return grant.permits().stream().filter(p -> key.equals(key(p))).findFirst().orElseThrow();
  }

  private PartitionJournal open(Permit owner, int position, Consumer<Permit> authorize) throws Exception {
    var start = new Boundary(owner.partition(), 0, position, PackageDigest.ofBytes(new byte[0]));
    return KafkaBatchLog.open(broker.settings(), broker.newLog(), start, VERSION, owner, new PartitionJournal.Access() {
      public void requireWriter(Permit permit) { authorize.accept(permit); }
      public void requireAccepted(PartitionBatch batch) {
        assertEquals(batch.predecessor().nextPosition(), batch.steps().get(0).position());
      }
    });
  }

  public void open(SamplingActivation grant) throws Exception {
    broker.start();
    assertEquals(12, grant.permits().size());
    for (var permit : grant.permits()) {
      var key = key(permit);
      var log = open(permit, key.endsWith("/p0") ? 52 : 37, check);
      logs.put(key, log);
      ledger.attach(grant.ready().commandId(), permit, log);
      var bindings = ledger.pointBindings(grant.ready().commandId(), permit, 15000);
      if (bindings.isEmpty()) continue;
      assertEquals(1, bindings.size());
      points.put(key, log.trackPoints(permit, bindings, new PointStream.Access() {
        public void requireWrite(Permit p, PointStream.Binding binding) {
          assertTrue(bindings.contains(binding));
          check.accept(p);
        }
        public void requireRead(Permit p, PointStream.Binding binding, Identity subscriber) {
          assertEquals("downstream", subscriber.value());
          requireWrite(p, binding);
        }
      }));
    }
  }

  public void input(SamplingActivation grant, int n, long time, String asset, double outlet) {
    var resolver = snapshot.resolver();
    var device = new Identity("D" + asset.substring(1));
    var raw = JSON.writeValueAsString(Map.of("deviceId", device.value(), "timestamp", time,
        "properties", Map.of("inlet", .5, "outlet", outlet)));
    var readings = new DataStreamJsonCodec().parse(stream, 0, n, raw);
    var inputs = new ArrayList<io.gewu.platform.sdk.InputEvent>();
    for (var reading : readings) {
      var resolved = resolver.resolve(reading).orElseThrow();
      assertEquals(asset, resolved.target().businessPoint().assetId().value());
      inputs.add(DataInput.reading(resolved, new Identity("raw-" + n + "-" + inputs.size())));
    }
    var roles = Set.of(new Identity("inlet"), new Identity("outlet"));
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(stream.ref()), device),
        new Identity(asset), SamplingEvent.Policy.PER_REPORT, roles);
    var report = new SamplingEvent.Report(readings.get(0).source(), device, time, roles,
        PackageDigest.ofBytes(raw.getBytes(UTF_8)));
    var event = rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow();
    var inbox = new HashMap<Identity, List<StageInput>>();
    for (var stage : plan.stages()) {
      var permit = grant.permits().stream().filter(p -> p.partition().stageId().equals(stage.stageId())
          && grant.routes(p, rule.subjectId())).findFirst().orElseThrow();
      var key = key(permit);
      var journal = logs.get(key);
      assertEquals(n, journal.head().nextPosition());
      var state = PartitionSnapshot.initial(journal).advance(journal, journal.head());
      var prior = state.cells().stream().filter(cell -> cell.node().equals(stage.nodeIds().get(0))
          && !cell.slot().value().equals("point-latest-v1") && cell.key().equals(rule.subjectId())).findFirst().orElse(null);
      var input = new Input(n, time, event, key.startsWith("source/") ? inputs : List.of(),
          inbox.getOrDefault(stage.stageId(), List.of()), prior);
      var step = ledger.sample(grant.ready().commandId(), permit, input);
      var batch = journal.preparePoints(new PartitionBatch(permit, journal.head(),
          new Identity(UUID.randomUUID().toString()), VERSION, List.of(step)));
      assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
      assertEquals(Outcome.COMMITTED, journal.lookup(batch.reference()).outcome());
      if (n == 53 && key.equals("notify/p0")) {
        assertFalse(step.changes().isEmpty());
        assertTrue(step.deliveries().isEmpty());
      }
      for (var message : journal.committed(journal.head().commitSeq()).steps().get(0).downstream())
        inbox.computeIfAbsent(message.stage(), ignored -> new ArrayList<>()).add(message);
    }
    if (subscription != null && asset.equals("P101")) {
      var progress = subscription.poll(points.get("point/p0"), 10);
      assertEquals(n - 51, progress.confirmed());
      subscriptions.add(progress);
    }
  }

  private HttpDelivery connect(SamplingActivation grant, String key, ReceiptPeer peer) {
    var client = peer.client(io.gewu.platform.worker.delivery.HttpTarget.Capability.LOOKUP, 1, 5000);
    return new HttpDelivery(logs.get(key), owner(grant, key), (permit, binding) -> {
      assertEquals(client.binding(), binding);
      check.accept(permit);
    }, List.of(new HttpDelivery.Route(client, 12, 65536)));
  }

  private HttpDelivery.Result poll(HttpDelivery controller, ReceiptPeer peer) throws Exception {
    return controller.poll(peer.target.targetId()).toCompletableFuture().get(30, SECONDS);
  }

  public void lose(SamplingActivation grant) throws Exception {
    var producer = owner(grant, "point/p0").partition();
    var binding = ledger.pointBindings(grant.ready().commandId(), owner(grant, "point/p0"), 15000).get(0);
    var target = new Partition(producer.spaceId(), new Identity("downstream"), new Identity("V1"),
        new Identity("reader"), new Identity("inbox"));
    var owner = new Permit(target, 1, new Identity("reader-permit"));
    var log = open(owner, 0, p -> assertEquals(owner, p));
    logs.put("reader", log);
    var route = new PointSubscription.Route(producer, binding.point(), binding.revision(), target.stageId(),
        target.partitionId());
    subscription = new PointSubscription(log, owner, route, batch -> {});
    var initial = subscription.start(points.get("point/p0"), Instant.ofEpochSecond(1));
    assertEquals(1, initial.confirmed());
    subscriptions.add(initial);

    blocked = connect(grant, "notify/p0", notify);
    notify.fault = ReceiptPeer.Fault.LOST;
    assertEquals(ResultDelivery.State.UNKNOWN, poll(blocked, notify).status().progress().state());
    assertEquals(1, notify.effects.size());
  }

  public void lookup(SamplingActivation grant) throws Exception {
    assertThrows(IllegalStateException.class, () -> blocked.backlog(notify.target.targetId()));
    notify.fault = ReceiptPeer.Fault.NONE;
    try (var next = connect(grant, "notify/p0", notify)) {
      var result = poll(next, notify);
      assertEquals(HttpDelivery.Operation.GET, result.operation());
      assertEquals(ResultDelivery.State.ACKNOWLEDGED, result.status().progress().state());
      assertEquals(notify.requests.get(0).attemptId(), result.attempt().attemptId().value());
      assertEquals(HttpDelivery.Operation.IDLE, poll(next, notify).operation());
    }
  }

  public void continued(SamplingActivation grant) {
    for (var permit : grant.permits()) {
      var key = key(permit);
      assertEquals(key.endsWith("/p0") ? 54 : 38, logs.get(key).recoveryHead(permit).nextPosition());
    }
  }

  public void finish(SamplingActivation grant) throws Exception {
    for (var peer : List.of(archive, notify)) {
      for (var id : List.of("p0", "p1")) {
        var key = peer.target.targetId().value() + "/" + id;
        try (var delivery = connect(grant, key, peer)) {
          int expected = id.equals("p1") ? 2 : peer == archive ? 3 : 1;
          for (int i = 0; i < expected; i++) {
            var result = poll(delivery, peer);
            assertEquals(HttpDelivery.Operation.PUT, result.operation());
            assertEquals(ResultDelivery.State.ACKNOWLEDGED, result.status().progress().state());
          }
          assertEquals(HttpDelivery.Operation.IDLE, poll(delivery, peer).operation());
        }
      }
      assertEquals(peer == archive ? 5 : 4, peer.effects.size());
      assertEquals(5, peer.requests.size());
      Files.writeString(folder.resolve(peer.target.targetId().value() + "-requests.json"), JSON.writeValueAsString(peer.requests));
    }
    Files.writeString(folder.resolve("subscription.json"), JSON.writeValueAsString(subscriptions));
  }

  @Override public void close() throws Exception {
    if (blocked != null) blocked.close();
    for (var log : logs.values()) log.close();
    notify.close();
    archive.close();
    broker.close();
  }
}
