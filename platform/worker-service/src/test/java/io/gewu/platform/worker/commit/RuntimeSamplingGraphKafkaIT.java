package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import io.gewu.platform.worker.delivery.*;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.host.RuntimeSamplingStage.Binding;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 独占回环 Kafka 和 HTTP。控制头、会话权限、安装目录与接管时钟受控，计算、归档、重放及外发走真实实现。 */
class RuntimeSamplingGraphKafkaIT {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final JsonMapper JSON = new JsonMapper();
  private static final Identity CHANNEL = id("input");
  private static final TargetDelivery.Limits CAPACITY = new TargetDelivery.Limits(16, 65536);
  private static final List<Long> TIMES = List.of(1000L, 3000L, 4000L, 6000L, 8000L);
  private static final Map<String, List<Double>> EXPECTED = Map.of(
      "point", List.of(.70, .80, .75, .75, .85), "each", List.of(.70, .80, .75, .75, .85), "change", List.of(.70, .80, .75, .85), "period", List.of(.75, .85));
  private final List<String> evidence = new ArrayList<>();
  private final Map<String, Lane> lanes = new LinkedHashMap<>();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private volatile SamplingChannel.Start observing;
  private final List<SamplingChannel.Snapshot> during = new CopyOnWriteArrayList<>();
  private final Map<Identity, String> points = new LinkedHashMap<>();
  private KafkaBatchLog.Binding producerTopic;
  private KafkaBatchLog.Binding consumerTopic;
  private PartitionJournal producer;
  private PartitionJournal consumer;
  private PointEndpoint pointEndpoint;
  private PointSubscription subscriber;
  private final List<PartitionBatch> retained = new ArrayList<>();
  private boolean readable = true;
  private final Set<Identity> effects = new HashSet<>();
  private final List<PartitionBatch> ingressAttempts = new ArrayList<>();
  private SchedulerKafka broker;
  private HttpServer peer;
  private SamplingGraphFixture fixture;
  private volatile boolean blockLookup;
  private boolean resident, revokeWhileBlocked;
  private RuntimeDelivery lost;
  private long now;
  private RuntimeSamplingSession runtime;
  private SamplingReservation.Prepared prepared;
  private PreparationLedger ledger;
  private int checkedRuns, checkedLeases;

  /** 控制库由夹具代管。每次回调都核实原槽、真实分区和当下持有者。 */
  private final class Control implements RuntimeAccess.Control {
    private Lane lane(Receipt receipt, Authority owner) {
      assertEquals(prepared.receipt(), receipt);
      var lane = lanes.get(owner.head().partition().stageId().value());
      lane.check(owner);
      return lane;
    }

    public void segment(SamplingChannel.Start start) {
      if (!start.equals(observing)) throw new SecurityException("CHANNEL_APPROVAL_REQUIRED");
      lanes.values().forEach(lane -> lane.check(lane.owner));
    }

    public void check(Receipt receipt, Authority owner) {
      checkedRuns++;
      lane(receipt, owner);
    }
    public void register(Receipt receipt, Authority owner, RuntimeCommit frame) {
      var lane = lane(receipt, owner);
      lane.reserve(owner, frame);
      long next = owner.nextPositions().get(CHANNEL);
      lane.attempt = new Attempt(owner.head(), CODEC.reference(frame), Map.of("input", next),
          Map.of("input", frame.inputs().isEmpty() ? next : frame.inputs().get(0).nextPosition()), Outcome.UNKNOWN);
    }
    public void settle(Receipt receipt, Authority owner, Lookup proof) {
      var lane = lane(receipt, owner);
      var before = lane.attempt;
      lane.settle(owner, proof);
      lane.attempt = new Attempt(before.before(), before.candidate(), before.beforePositions(),
          before.afterPositions(), proof.outcome());
    }
    public Optional<Attempt> latest(Receipt receipt, Authority owner) {
      return Optional.ofNullable(lane(receipt, owner).attempt);
    }
    public Optional<Attempt> original(Receipt receipt, Authority owner, Boundary ref) {
      var lane = lane(receipt, owner);
      if (lane.missing) return Optional.empty();
      assertEquals(lane.attempt.candidate(), ref);
      return Optional.of(lane.attempt);
    }
    public void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings) {
      var lane = lane(receipt, owner);
      checkedLeases++;
      assertEquals(lane.bindings(), bindings);
      lane.requireWriter(epoch);
    }
  }

  private void reserve() throws Exception {
    var request = fixture.request();
    ledger = new PreparationLedger(request.host(), 1);
    runtime = fixture.prepare(ledger, new Control(), new RuntimeSamplingSession.Limits(7, 114688, 7, 100000),
        resident ? 5 : 0);
    var result = runtime.reserve(request);
    assertEquals(result, runtime.origins(new SamplingReservation.Key(request.host(), request.command())));
    if (prepared != null) assertEquals(prepared.origins(), result.origins());
    prepared = result;
    evidence.add("prepared=" + WorkerPreparationCodec.write(result));
  }

  private record Request(String method, String target, String effect, String attempt, String digest, String body) {}

  private void receive(HttpExchange exchange) throws IOException {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      var row = new Request(exchange.getRequestMethod(), headers.getFirst("X-Gewu-Target-Id"),
          exchange.getRequestURI().getPath().substring("/effects/".length()), headers.getFirst("X-Gewu-Attempt-Id"),
          headers.getFirst("X-Gewu-Effect-Digest"), new String(exchange.getRequestBody().readAllBytes(), UTF_8));
      requests.add(row);
      // 在独立接收线程读原槽，响应尚未发出，不能等整轮结束再重建积压。
      if (observing != null && !resident) {
        if (observing.segment() != null) assertTrue(runtime.completed(observing).isEmpty());
        during.add(runtime.observe(observing));
      }
      if (row.target().equals("change") && requests.stream().filter(r -> r.target().equals("change")).count() == 1) {
        exchange.sendResponseHeaders(204, -1);
        return;
      }
      if (row.method().equals("GET") && blockLookup) {
        exchange.sendResponseHeaders(503, -1);
        return;
      }
      if (row.method().equals("GET") && requests.stream().noneMatch(prior -> prior.method().equals("PUT")
          && prior.target().equals(row.target()) && prior.effect().equals(row.effect())
          && prior.attempt().equals(row.attempt()) && prior.digest().equals(row.digest()))) {
        exchange.sendResponseHeaders(404, -1);
        return;
      }

      var bytes = WorkerPreparationCodec.write(Map.of("targetId", row.target(), "effectId", row.effect(),
          "payloadDigest", row.digest(), "receiptId", "receipt-" + requests.size())).getBytes(UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
  }

  /** 点接收器只验证真实包的点正文和原尝试。正式点库与依赖授权由联验宿主提供。 */
  private final class PointReceiver implements DeliveryEndpoint {
    @Override public ResultDelivery.Target target() { return new ResultDelivery.Target(id("point"), new Revision("7")); }

    @Override public Evidence write(DeliveryJournal.Responsibility item, RuntimeDelivery attempt,
                                    byte[] payload, Runnable authorize) {
      authorize.run();
      assertEquals(target().targetId(), item.target().targetId());
      var body = JSON.readTree(payload);
      assertEquals("VALUE", body.path("kind").stringValue());
      assertEquals("P101", body.path("objectId").stringValue());
      assertEquals("point", body.path("nodeId").stringValue());
      assertEquals(item.outputId().value(), body.path("outputId").stringValue());
      assertThrows(IllegalArgumentException.class, () -> pointEndpoint.write(item, attempt, new byte[0], authorize));
      var answer = pointEndpoint.write(item, attempt, payload, authorize);
      assertEquals(Finding.CONFIRMED, answer.finding());
      assertEquals(answer, pointEndpoint.lookup(item, attempt, authorize));
      assertNull(points.putIfAbsent(attempt.effectId(), new String(payload, UTF_8)));
      return answer;
    }

    @Override public Evidence lookup(DeliveryJournal.Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
      return fail("没有未决点请求");
    }
  }

  private void openPoints(DeliveryJournal receipts, DeliveryJournal.Binding source, long epoch) {
    var space = source.partition().spaceId();
    var key = new MultiRoleSnapshot.BusinessPointKey(space, id("P101"), id("P101.dp"));
    var route = new PointStream.Binding(id("point"), key, new Revision("7"), id("point"), "value", 15000, Set.of());
    var writer = new PartitionCommit.Permit(fixture.partition("point-stream"), epoch, id("writer-" + epoch));
    var reader = new PartitionCommit.Permit(new PartitionCommit.Partition(space, id("observer"), id("v1"),
        id("subscribe"), id("p0")), epoch, id("reader-" + epoch));
    var version = id("point-stream-v1");
    producer = broker.open(producerTopic, new PartitionCommit.Boundary(writer.partition(), 0, 0,
        JournalSamples.START.frameDigest()), version, writer);
    consumer = broker.open(consumerTopic, new PartitionCommit.Boundary(reader.partition(), 0, 0,
        JournalSamples.START.frameDigest()), version, reader);
    var access = new PointStream.Access() {
      @Override public void requireWrite(PartitionCommit.Permit owner, PointStream.Binding binding) {
        assertEquals(writer, owner);
        assertEquals(route, binding);
      }
      @Override public void requireRead(PartitionCommit.Permit owner, PointStream.Binding binding, Identity principal) {
        requireWrite(owner, binding);
        if (!readable || !principal.equals(reader.partition().runScope())) throw new SecurityException();
      }
    };
    pointEndpoint = new PointEndpoint(receipts, source, producer, writer, List.of(route), access, 32);
    var link = new PointSubscription.Route(writer.partition(), key, route.revision(), id("observe"), id("p0"));
    subscriber = new PointSubscription(consumer, reader, link, retained::add);
    if (epoch == 1) assertEquals(0, subscriber.start(pointEndpoint.stream(), Instant.EPOCH).confirmed());
    else assertEquals(2, subscriber.resume(pointEndpoint.stream()).confirmed());
  }

  private final class Lane implements RuntimeJournal.Access, DeliveryJournal.Access, TargetDelivery.Access {
    final String name;
    final KafkaBatchLog.Binding computation;
    final KafkaBatchLog.Binding receipts;
    final RuntimeArchive archive;
    final Authority origin;
    final DeliveryJournal.Binding target;
    volatile Authority owner;
    RuntimeCommit intent;
    Attempt attempt;
    boolean missing;
    volatile boolean revoked, leaseExpired;
    boolean fault;
    long deliveryEpoch;
    RuntimeJournal journal;
    Binding binding;

    Lane(PartitionCommit.Partition p, Path root) throws Exception {
      name = p.stageId().value();
      var id = new Partition(p.spaceId(), p.runScope(), p.version(), p.stageId(), p.partitionId());
      var digest = fixture.digest(name);
      // 夹具只控制状态格式声明。每次重新装配仍要复核计划、SDK、精确包和实际状态。
      var format = new CodecRef(digest, new Manifest.Codec("sampling", "PUBLIC_VALUE_CODEC_V1",
          WorkerPreparationCodec.class.getName(), "2", new PackagePath("sampling.json")), digest);
      var start = new Boundary(id, 0, 0, PackageDigest.ofBytes(WorkerPreparationCodec.write(id).getBytes(UTF_8)));
      if (runtime != null) {
        var actual = prepared.origins().stream().filter(o -> o.head().partition().equals(id)).findFirst().orElseThrow();
        start = actual.head();
        format = actual.format();
      }
      origin = new Authority(start, 1, id(name + "-one"), Map.of(CHANNEL, 0L), format, null);
      owner = origin;
      archive = new RuntimeArchive(Files.createDirectory(root.resolve(name)), WorkerPreparationCodec.MAX_BYTES);
      computation = broker.newLog();
      receipts = EXPECTED.containsKey(name) ? broker.newLog() : null;
      target = receipts == null ? null : new DeliveryJournal.Binding(id, id("calc"), id("row"), id(name), new Revision("7"));
      fault = name.equals("period");
      evidence.add(name + " compute=" + computation + " delivery=" + receipts);
    }

    @Override public void check(Authority actual) {
      if (revoked || !owner.equals(actual)) throw new SecurityException("FENCED_WRITER");
    }

    @Override public void reserve(Authority before, RuntimeCommit frame) {
      check(before);
      assertNull(intent);
      frame.requireAppend(before);
      intent = frame;
    }

    @Override public void settle(Authority before, Lookup proof) {
      check(before);
      assertEquals(CODEC.reference(intent), proof.requested());
      assertEquals(Outcome.COMMITTED, proof.outcome());
      if (fault && intent.inputs().isEmpty()) {
        fault = false;
        throw new IllegalStateException("INJECTED_AFTER_KAFKA");
      }
      var positions = new HashMap<>(before.nextPositions());
      intent.inputs().forEach(input -> positions.put(input.channelId(), input.nextPosition()));
      owner = new Authority(proof.requested(), before.ownerEpoch(), before.permitId(), positions, before.stateFormat(), null);
      intent = null;
    }

    @Override public void requireWriter(long epoch) {
      if (revoked || leaseExpired || epoch != deliveryEpoch) throw new SecurityException("DELIVERY_LEASE_DENIED");
    }
    @Override public Lookup lookup(Boundary ref) { return journal.lookup(ref); }
    @Override public RuntimeCommit committed(Boundary ref) { return journal.committed(ref); }
    @Override public byte[] read(Target target) { return archive.read(target.payloadDigest()); }
    @Override public int size(Target target) { return read(target).length; }
    @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage usage) {
      assertEquals(owner.head(), frame.predecessor());
      assertTrue(usage.items() <= 1 && usage.bytes() <= CAPACITY.bytes());
    }
    @Override public void requireDelivery(DeliveryJournal.Binding route, DeliveryEndpoint endpoint,
                                           TargetDelivery.Operation operation) {
      assertEquals(target, route);
      assertEquals(target.targetId(), endpoint.target().targetId());
      assertEquals(target.bindingVersion(), endpoint.target().bindingVersion());
    }

    PackageDigest channelBindings;
    PackageDigest bindings() {
      if (channelBindings != null) return channelBindings;
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(target).getBytes(UTF_8));
    }

    RuntimeAccess access() { return new RuntimeAccess(prepared.receipt(), owner, runtime.control()); }

    void open() {
      assertNull(intent);
      var access = runtime == null ? null : access();
      journal = access == null ? new RuntimeJournal(broker.settings(), computation, archive, this, origin, owner, null)
          : access.open(broker.settings(), computation, archive, origin.head());
      if (receipts == null) {
        binding = new Binding(journal, archive, null, null);
        return;
      }
      var log = DeliveryJournal.open(broker.settings(), receipts, origin.head(), ++deliveryEpoch,
          access == null ? this : access.delivery(journal, bindings()));
      var client = new HttpTarget(new ResultDelivery.Target(target.targetId(), target.bindingVersion()),
          "http://127.0.0.1:" + peer.getAddress().getPort(), UUID.randomUUID().toString(),
          Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1);
      var http = new DeliveryEndpoint.Http(client);
      if (name.equals("point")) {
        openPoints(log, target, deliveryEpoch);
        var wrong = new TargetDelivery(log, this, CAPACITY, Map.of(target,
            new TargetDelivery.Route(http, CAPACITY, CAPACITY)));
        assertThrows(IllegalArgumentException.class, () -> wrong.requireSession(log, target, true));
      }
      var route = new TargetDelivery.Route(name.equals("point") ? new PointReceiver() : http, CAPACITY, CAPACITY);
      var delivery = new TargetDelivery(log, this, CAPACITY, Map.of(target, route));
      binding = new Binding(journal, archive, log, delivery);
    }

    void close() {
      if (binding != null && binding.receipts() != null) binding.receipts().close();
      if (journal != null) journal.close();
    }

    void rotate() {
      if (intent != null) {
        var original = CODEC.reference(intent);
        if (runtime != null) {
          missing = true;
          assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(IllegalStateException.class,
              () -> access().open(broker.settings(), computation, archive, origin.head())).getMessage());
          assertEquals(Outcome.UNKNOWN, attempt.outcome());
          missing = false;
          evidence.add("missing original rejected=" + WorkerPreparationCodec.write(attempt));
        }
        try (var recovery = runtime == null
            ? new RuntimeJournal(broker.settings(), computation, archive, this, origin, owner, original)
            : access().open(broker.settings(), computation, archive, origin.head())) {
          var proof = recovery.lookup(original);
          assertEquals(Decision.RESTORE_COMMITTED, proof.decide(original));
          assertEquals(original, owner.head());
          assertNull(intent);
          assertEquals(10000, recovery.committed(original).pendingActions().get(0).dueMillis());
          evidence.add(name + " original=" + CODEC.write(proof));
        }
      }
      var stale = owner;
      owner = new Authority(owner.head(), 2, id(name + "-two"), owner.nextPositions(), owner.stateFormat(), null);
      assertThrows(SecurityException.class, () -> check(stale));
      if (receipts != null) assertThrows(SecurityException.class, () -> requireWriter(deliveryEpoch - 1));
    }

    void send(boolean first) {
      var delivery = binding.delivery();
      if (delivery == null) return;
      if (name.equals("change")) {
        if (first) {
          lost = delivery.poll(target, SEND).orElseThrow().attempt();
          assertEquals(1, delivery.status(target).unknown());
          assertTrue(delivery.poll(target, SEND).isEmpty());
          return;
        }
        assertTrue(delivery.poll(target, SEND).isEmpty());
        assertEquals(lost, delivery.poll(target, LOOKUP).orElseThrow().attempt());
      }
      while (delivery.poll(target, SEND).isPresent()) assertEquals(0, delivery.status(target).unknown());
      assertEquals(0, delivery.backlog().items());
      assertEquals(owner.head(), binding.receipts().releaseThrough());
      if (!first) assertEquals(EXPECTED.get(name).size(), delivery.status(target).confirmed());
    }

    void verify() {
      // 独立 read_committed 消费者从物理日志零位读到高水位，不以 Worker 本地索引代替。
      var frames = new ArrayList<RuntimeCommit>();
      try (var reader = new KafkaBatchLog(broker.settings(), computation)) {
        reader.readCommitted(bytes -> {
          var frame = CODEC.read(new String(bytes, UTF_8), RuntimeCommit.class);
          assertArrayEquals(bytes, CODEC.write(frame).getBytes(UTF_8));
          frames.add(frame);
          evidence.add(name + " frame=" + CODEC.write(frame));
        });
      }
      assertEquals(name.equals("period") ? 7 : 5, frames.size());
      var prior = origin.head();
      long position = 0;
      var values = new ArrayList<Double>();
      for (var frame : frames) {
        var ref = CODEC.reference(frame);
        assertEquals(prior, frame.predecessor());
        assertEquals(prior.commitSeq() + 1, frame.commitSeq());
        assertEquals(frame, journal.committed(ref));
        assertEquals(frame.commitSeq() <= (name.equals("period") ? 4 : 3) ? 1 : 2, frame.ownerEpoch());
        assertEquals(frame.ownerEpoch() == 1 ? origin.permitId() : owner.permitId(), frame.permitId());
        var state = archive.read(frame.stateDigest());
        var snapshot = JSON.readTree(state);
        evidence.add(name + " state=" + new String(state, UTF_8));
        if (name.equals("join") || receipts != null) assertEquals(1, snapshot.get("cells").size());
        assertEquals(1, frame.calculations().size());
        var calc = frame.calculations().get(0);
        assertEquals(id("P101"), calc.key().value());
        assertEquals(name.equals("source") ? 2 : 1, calc.results().size());
        assertEquals(receipts != null ? 0 : name.equals("calc") ? 4 : 1, frame.handoffs().size());
        if (frame.inputs().isEmpty()) {
          assertEquals("period", name);
          assertNull(calc.sampleGroupId());
          var action = journal.committed(prior).pendingActions().get(0);
          assertEquals(RuntimeIdentities.actionId(ref.partition(), action), calc.triggerId());
        } else {
          assertEquals(1, frame.inputs().size());
          var item = frame.inputs().get(0);
          assertEquals(CHANNEL, item.channelId());
          assertEquals(position, item.position());
          assertEquals(++position, item.nextPosition());
          var bytes = archive.read(item.inputDigest());
          evidence.add(name + " input=" + new String(bytes, UTF_8));
          if (name.equals("source")) {
            var sample = new SamplingEventJsonCodec().readEvent(new String(bytes, UTF_8));
            CODEC.requireSample(frame, 0, 0, sample);
            assertEquals(position - 1, sample.reports().get(0).offset().position());
          } else {
            var transfer = CODEC.read(new String(bytes, UTF_8), Transfer.class);
            var up = transfer.upstream();
            var log = lanes.get(up.partition().stageId().value()).journal;
            transfer.requireReplay(CODEC.transfer(log.committed(up), log.lookup(up), transfer.ordinal()));
            assertEquals(ref.partition().stageId(), transfer.route().destinationStage());
            assertEquals(ref.partition().partitionId(), transfer.route().destinationPartition());
            assertEquals(transfer.triggerId(), calc.triggerId());
          }
        }
        for (var handoff : frame.handoffs())
          evidence.add(name + " handoff=" + new String(archive.read(handoff.payloadDigest()), UTF_8));

        for (var row : calc.results()) for (var dest : row.targets()) {
          var output = RuntimeIdentities.outputId(ref.partition(), calc.key(), row);
          var effect = RuntimeIdentities.effectId(output, dest);
          assertTrue(effects.add(effect));
          var attempts = binding.receipts().item(effect).attempts();
          assertEquals(1, attempts.size());
          var attempt = attempts.get(0).delivery();
          CODEC.requireDelivery(frame, journal.lookup(ref), attempt);
          assertNotNull(attempt.confirmation());
          var body = new String(read(dest), UTF_8);
          var data = JSON.readTree(body);
          assertEquals("MPa", data.at("/units/value").stringValue());
          if (name.equals("period")) assertEquals(row.effectiveAtMillis(), data.path("plannedAt").longValue());
          else assertEquals(output.value(), data.path("outputId").stringValue());
          values.add(data.at("/fields/value").doubleValue());
          if (name.equals("point")) {
            assertEquals(body, points.get(effect));
            evidence.add("point original=" + body);
          } else {
            assertTrue(requests.contains(new Request("PUT", name, effect.value(), attempt.attemptId().value(),
                dest.payloadDigest().value(), body)));
          }
          evidence.add(name + " target=" + CODEC.write(attempt));
        }
        prior = ref;
      }
      if (receipts != null) assertEquals(EXPECTED.get(name), values);
      assertEquals(5, position);
      assertEquals(owner.head(), prior);
      assertEquals(Map.of(CHANNEL, position), owner.nextPositions());
      if (name.equals("period")) assertEquals(15000, journal.committed(prior).pendingActions().get(0).dueMillis());
      evidence.add(name + " next=" + position + " frames=" + frames.size() + " values=" + values);
    }
  }

  private void session(IngressRun ingress, boolean first) throws Exception {
    try {
      lanes.values().forEach(Lane::open);
      var local = lanes.values().stream().map(l -> l.binding).toList();
      try (var graph = runtime == null ? fixture.openRuntime(local) : runtime.activate(prepared.receipt(), local)) {
        assertEquals(lanes.size(), graph.runtimeStages().size());
        assertTrue(graph.stages().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> fixture.openRuntime(List.of(local.get(0), local.get(0))));
        for (var stage : graph.runtimeStages()) {
          var name = stage.partition().stageId().value();
          var lane = lanes.get(name);
          if (stage.role() == ExecutionPlan.Role.SOURCE) {
            stage.connect(ingress, fixture.assets);
          } else {
            assertThrows(IllegalArgumentException.class, () -> stage.connect(List.of(lane.binding)));
            var sources = fixture.routes.sources(fixture.partition(name));
            stage.connect(sources.stream().map(p -> lanes.get(p.stageId().value()).binding).toList());
          }
          var through = first ? 5000 : 10000;
          var live = lane.owner;
          lane.owner = new Authority(live.head(), live.ownerEpoch() + 1, id("other-writer"),
              live.nextPositions(), live.stateFormat(), null);
          assertThrows(SecurityException.class, () -> stage.advance(through));
          assertThrows(SecurityException.class, () -> lane.journal.readAfter(null, null));
          lane.owner = live;
          if (first && name.equals("period")) {
            for (int i = 0; i < 3; i++) assertTrue(stage.advance(through).isPresent());
            var failure = assertThrows(IllegalStateException.class, () -> stage.advance(through));
            assertEquals("INJECTED_AFTER_KAFKA", failure.getMessage());
            assertEquals(3, lane.owner.head().commitSeq());
            assertEquals(CODEC.reference(lane.intent), lane.binding.delivery().reserved().original());
            assertThrows(IllegalStateException.class, () -> stage.advance(through));
            if (runtime == null) assertTrue(lane.binding.delivery().poll(lane.target, SEND).isEmpty());
            else assertEquals("JOURNAL_REOPEN_REQUIRED", assertThrows(IllegalStateException.class,
                () -> lane.binding.delivery().poll(lane.target, SEND)).getMessage());
            evidence.add("period UNKNOWN head=3 no dispatch intent=" + CODEC.write(lane.intent));
            continue;
          }
          for (int count = 0; stage.advance(through).isPresent(); count++) assertTrue(count < 8);
          assertEquals(first ? 3L : 5L, stage.current().nextPositions().get(CHANNEL));
          int sent = requests.size(), written = points.size();
          int leases = checkedLeases;
          lane.revoked = true;
          assertThrows(SecurityException.class, () -> stage.advance(through));
          assertThrows(SecurityException.class, () -> lane.journal.readAfter(null, null));
          if (lane.receipts != null)
            assertThrows(SecurityException.class, () -> lane.binding.delivery().poll(lane.target, SEND));
          assertEquals(leases, checkedLeases);
          lane.revoked = false;
          if (lane.receipts != null) {
            // 普通适配没有同事务承诺。运行在权时仍须另查租约，任一失权都不得领走原尝试。
            int checks = checkedRuns;
            lane.leaseExpired = true;
            assertThrows(SecurityException.class, () -> lane.binding.delivery().poll(lane.target, SEND));
            if (runtime != null) {
              assertEquals(checks + 1, checkedRuns);
              assertEquals(leases + 1, checkedLeases);
            }
            lane.leaseExpired = false;
          }
          assertEquals(sent, requests.size());
          assertEquals(written, points.size());
          lane.send(first);
        }
        var stream = pointEndpoint.stream();
        var progress = subscriber.poll(stream, first ? 2 : 10);
        if (!first && progress.confirmed() < 5) progress = subscriber.poll(stream, 10);
        assertEquals(first ? 2 : 5, progress.confirmed());
        readable = false;
        assertThrows(SecurityException.class, () -> subscriber.receipt(stream));
        readable = true;
        assertEquals(progress, subscriber.receipt(stream).progress());
        evidence.add("independentPoint confirmed=" + progress.confirmed() + " deniedRead=true");
        if (!first) {
          var values = PointSubscriptionTest.outputs(consumer).stream().map(p -> Double.parseDouble(p.value())).toList();
          assertEquals(EXPECTED.get("point"), values);
          lanes.values().forEach(Lane::verify);
        }
      }
    } finally {
      lanes.values().forEach(Lane::close);
      if (producer != null) producer.close();
      if (consumer != null) consumer.close();
    }
  }

  /** 真实通道对接独占主题，使用平台追加时钟。重复派发只能回读同一份接管结果。 */
  @Test void serviceChannel(@TempDir Path root) throws Exception { channel(root, false); }

  @Test void segmentedChannel(@TempDir Path root) throws Exception { channel(root, true); }

  @Test void residentChannel(@TempDir Path root) throws Exception {
    resident = true;
    channel(root, true);
  }

  @Test void revokedResidentStopsIntakeBeforeRelease(@TempDir Path root) throws Exception {
    resident = true;
    revokeWhileBlocked = true;
    channel(root, true);
  }

  private void channel(Path root, boolean segmented) throws Exception {
    peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    peer.createContext("/effects/", this::receive);
    peer.start();
    String input = "input-" + UUID.randomUUID(), log = "channel-" + UUID.randomUUID();
    try (var kafka = new SchedulerKafka()) {
      broker = kafka;
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        var topics = admin.createTopics(List.of(
            new org.apache.kafka.clients.admin.NewTopic(input, 1, (short) 1)
                .configs(Map.of("message.timestamp.type", "LogAppendTime")),
            new org.apache.kafka.clients.admin.NewTopic(log, 17, (short) 1)
                .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
        topics.all().get(30, SECONDS);
        try (var graph = new SamplingGraphFixture(root, KafkaPointReader.sourceIdentity(admin, input),
            "channel", false, false, true)) {
          fixture = graph;
          reserve();
          var request = graph.request();
          var writers = new ArrayList<SamplingChannel.Writer>();
          for (var part : graph.partitions) {
            var lane = new Lane(part, root);
            lane.fault = false;
            lane.deliveryEpoch = lane.target == null ? 0 : 1;
            lanes.put(lane.name, lane);
            writers.add(new SamplingChannel.Writer(lane.owner.head(), lane.owner.ownerEpoch(),
                lane.owner.permitId(), lane.owner.stateFormat(), writers.size(), lane.deliveryEpoch));
          }
          var storage = new SamplingChannel.Storage("plant", "channel", request.command().plan().planFingerprint().value(),
              admin.describeCluster().clusterId().get(15, SECONDS), input, 0, 0, log,
              topics.topicId(log).get(15, SECONDS).toString(), 15000, "observer", 2, 16777216,
              segmented ? 5L : null, resident ? Boolean.TRUE : null);
          var point = new SamplingActivation.Output(id("point"), id("point"), id("point"), new Revision("7"),
              new MultiRoleSnapshot.BusinessPointKey(id("plant"), id("P101"), id("P101.dp")), "value",
              List.of(new MultiRoleSnapshot.BusinessPointKey(id("plant"), id("P101"), id("P101.inlet")),
                  new MultiRoleSnapshot.BusinessPointKey(id("plant"), id("P101"), id("P101.outlet"))));
          var dispatch = new SamplingChannel.Start(request.host(), prepared.receipt(), storage, writers,
              List.of(point), System.currentTimeMillis() + 180000,
              segmented ? new SamplingChannel.Segment(1, 0, false) : null);
          for (var writer : writers)
            lanes.get(writer.origin().partition().stageId().value()).channelBindings = dispatch.binding(writer);
          String address = "/7/http://127.0.0.1:" + peer.getAddress().getPort();
          var local = new SamplingPump.Local(kafka.settings(), "each" + address + ",change" + address
              + ",period" + address, key -> UUID.randomUUID().toString());
          if (resident) {
            try (var resource = runtime) {
              resident(dispatch, local, input, kafka);
            }
            return;
          }
          try (var out = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
            for (double value : segmented ? List.of(1.2, 1.3, 1.4, 1.5, 1.6, 9.0) : List.of(1.2, 1.3)) {
              String raw = JSON.writeValueAsString(Map.of("deviceId", "device.P101",
                  "timestamp", System.currentTimeMillis(), "properties", Map.of("inlet", .5, "outlet", value)));
              out.send(new ProducerRecord<>(input, 0, null, raw)).get(15, SECONDS);
            }
          }
          blockLookup = segmented;
          observing = dispatch;
          if (segmented) {
            assertTrue(runtime.completed(dispatch).isEmpty());
            assertTrue(requests.isEmpty());
          }
          var result = runtime.advance(dispatch, local);
          if (segmented) assertEquals(result, runtime.completed(dispatch).orElseThrow());
          assertTrue(during.stream().allMatch(view -> dispatch.digest().equals(view.request())
              && view.started() == result.started() && view.observed() <= result.observed()));
          assertTrue(during.stream().flatMap(view -> view.pending().stream()).anyMatch(row ->
              "each".equals(row.target()) && "7".equals(row.revision()) && row.items() == 2 && row.inFlight() == 1));
          assertTrue(runtime.observe(dispatch).pending().isEmpty());
          assertThrows(SecurityException.class, () -> runtime.observe(new SamplingChannel.Start(
              dispatch.host(), dispatch.receipt(), storage, writers, dispatch.outputs(), dispatch.until() + 1, dispatch.segment())));
          var detail = result.stages().stream().map(SamplingChannel.Stage::evidence)
              .filter(e -> e != null && "each".equals(e.target())).findFirst().orElseThrow().detail();
          assertEquals(Map.of("inlet", .5, "outlet", 1.3), detail.trigger().roles());
          assertEquals(.8, detail.value(), 1e-10);
          assertTrue(result.summary().stages().stream().allMatch(s -> s.evidence() == null));
          assertEquals(2L, result.nextOffset());
          assertEquals(2L, result.subscribed());
          assertEquals(List.of("0.7", "0.8"), result.values());
          assertEquals(segmented ? 2 : 0, result.unresolved());
          assertEquals(7, result.stages().size());
          assertEquals(1, result.effects().stream().filter(row -> row.operation().equals("LOOKUP")).count());
          int count = requests.size();
          assertEquals(result, runtime.advance(dispatch, local));
          assertEquals(count, requests.size());
          if (segmented) {
            var next = dispatch.next(result);
            assertThrows(SecurityException.class, () -> runtime.advance(next, local));
            blockLookup = false;
            var restored = proceed(next, local);
            assertThrows(SecurityException.class, () -> runtime.completed(dispatch));
            assertEquals(restored, runtime.completed(next).orElseThrow());
            assertEquals(2, restored.nextOffset());
            assertEquals(List.of(), restored.values());
            assertEquals(0, restored.unresolved());
            var lost = result.effects().stream().filter(e -> e.operation().equals("LOOKUP")).findFirst().orElseThrow();
            var lookup = restored.effects().get(0);
            assertEquals("LOOKUP", lookup.operation());
            assertEquals(lost.attempt(), lookup.attempt());
            assertEquals(lost.effect(), lookup.effect());
            assertEquals(1, lookup.confirmed());
            assertEquals(1, requests.stream().filter(r -> r.method().equals("PUT")
                && r.effect().equals(lost.effect())).count());

            var third = next.next(restored);
            var middle = proceed(third, local);
            assertEquals(4, middle.nextOffset());
            assertEquals(List.of("0.9", "1.0"), middle.values());
            var last = third.next(middle);
            var tail = proceed(last, local);
            assertEquals(5, tail.nextOffset());
            assertEquals(List.of("1.1"), tail.values());
            assertThrows(IllegalArgumentException.class, () -> last.next(tail));
            int before = requests.size();
            lanes.get("each").revoked = true;
            assertThrows(SecurityException.class, () -> runtime.completed(last));
            assertThrows(SecurityException.class, () -> runtime.advance(last, local));
            assertEquals(before, requests.size());
          }
        } finally {
          if (ledger != null) ledger.close();
        }
      }
    } finally {
      peer.stop(0);
    }
  }

  private SamplingChannel.Resident waitFor(SamplingChannel.Start start, SamplingPump.Local local,
      java.util.function.Predicate<SamplingChannel.Resident> match) throws Exception {
    long deadline = System.nanoTime() + SECONDS.toNanos(70);
    while (System.nanoTime() < deadline) {
      var view = runtime.resident(start, local, SamplingChannel.Action.READ).view();
      assertNotEquals(SamplingChannel.Phase.FAILED, view.phase());
      if (match.test(view)) return view;
      Thread.sleep(50);
    }
    return fail("resident phase not reached");
  }

  private void resident(SamplingChannel.Start first, SamplingPump.Local local, String input,
                        SchedulerKafka kafka) throws Exception {
    observing = first;
    blockLookup = true;
    assertThrows(IllegalStateException.class, () -> runtime.resident(first, local, SamplingChannel.Action.READ));
    assertThrows(SecurityException.class, () -> runtime.advance(first, local));
    assertThrows(SecurityException.class, () -> runtime.completed(first));
    var host = new WorkerPreparation.IdentityProof(first.host().workerId(), "another", first.host().sdkDigest());
    var drift = new SamplingChannel.Start(host, first.receipt(), first.storage(), first.writers(),
        first.outputs(), first.until(), first.segment());
    assertThrows(SecurityException.class, () -> runtime.resident(drift, local, SamplingChannel.Action.START));
    assertEquals(1, runtime.resident(first, local, SamplingChannel.Action.START).view().generation());
    assertEquals(1, runtime.resident(first, local, SamplingChannel.Action.START).view().generation());
    var ready = waitFor(first, local, v -> v.phase() == SamplingChannel.Phase.READY && v.emptyPolls() > 0);
    assertEquals(0L, ready.nextOffset());
    assertEquals("MISSING", ready.point().initial());
    assertTrue(ready.stages().stream().allMatch(s -> s.head().commitSeq() == 0));

    try (var out = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
      for (double value : List.of(1.2, 1.3, 1.4, 1.5, 1.6, 9.0)) {
        String raw = JSON.writeValueAsString(Map.of("deviceId", "device.P101",
            "timestamp", System.currentTimeMillis(), "properties", Map.of("inlet", .5, "outlet", value)));
        out.send(new ProducerRecord<>(input, 0, null, raw)).get(15, SECONDS);
      }
    }
    var blocked = waitFor(first, local, v -> v.targets().stream().anyMatch(t -> t.target().equals("change")
        && t.blocked() && t.unknown() == 1) && v.targets().stream().anyMatch(t ->
            t.target().equals("each") && t.confirmed() >= 1));
    assertEquals(2L, blocked.nextOffset());
    if (revokeWhileBlocked) {
      long puts = requests.stream().filter(r -> r.method().equals("PUT") && r.target().equals("change")).count();
      lanes.values().forEach(lane -> lane.revoked = true);
      assertThrows(SecurityException.class, () -> runtime.resident(first, local, SamplingChannel.Action.READ));
      assertThrows(SecurityException.class, () -> runtime.resident(first, local, SamplingChannel.Action.REOPEN));
      var key = new SamplingReservation.Key(first.host(), fixture.request().command());
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      while (true) {
        try { runtime.release(key); break; }
        catch (IllegalStateException pending) {
          assertEquals("WORKER_RUNTIME_DRAINING", pending.getMessage());
          if (System.nanoTime() >= deadline) throw pending;
          Thread.sleep(25);
        }
      }
      assertThrows(IllegalStateException.class, () -> runtime.resident(first, local, SamplingChannel.Action.START));
      assertEquals(puts, requests.stream().filter(r -> r.method().equals("PUT") && r.target().equals("change")).count());
      assertEquals(2L, lanes.get("source").owner.nextPositions().get(CHANNEL));
      return;
    }
    runtime.resident(first, local, SamplingChannel.Action.QUIESCE);
    var stopped = waitFor(first, local, v -> v.phase() == SamplingChannel.Phase.STOPPED);
    var proof = runtime.resident(first, local, SamplingChannel.Action.READ);
    assertEquals(stopped, proof.view());
    assertEquals(1L, proof.seal().lastOffset());
    assertTrue(proof.seal().deliveries().stream().anyMatch(t -> t.target().equals("change")
        && t.inFlight() == 1 && t.pending() == 1));
    var lost = requests.stream().filter(r -> r.target().equals("change") && r.method().equals("PUT"))
        .findFirst().orElseThrow();
    var next = first.reopen(stopped);
    for (var writer : next.writers()) {
      var lane = lanes.get(writer.origin().partition().stageId().value());
      lane.channelBindings = next.binding(writer);
      lane.deliveryEpoch = next.deliveryEpoch(writer);
    }
    observing = next;
    assertThrows(SecurityException.class, () -> runtime.resident(first, local, SamplingChannel.Action.QUIESCE));
    int boundary = requests.size();
    runtime.resident(next, local, SamplingChannel.Action.REOPEN);
    runtime.resident(next, local, SamplingChannel.Action.REOPEN);
    var restored = waitFor(next, local, v -> v.phase() == SamplingChannel.Phase.READY
        && requests.stream().skip(boundary).anyMatch(r -> r.method().equals("GET")
            && lost.attempt().equals(r.attempt()) && lost.effect().equals(r.effect())));
    assertEquals(stopped.nextOffset(), restored.nextOffset());
    assertTrue(requests.stream().skip(boundary).anyMatch(r -> r.method().equals("GET")
        && r.attempt().equals(lost.attempt()) && r.effect().equals(lost.effect())));
    blockLookup = false;
    var completed = waitFor(next, local, v -> v.phase() == SamplingChannel.Phase.COMPLETED);
    assertEquals(5L, completed.nextOffset());
    assertEquals("EXPIRED", completed.point().state());
    assertTrue(completed.point().position() >= 6);
    assertTrue(completed.targets().stream().allMatch(t -> t.backlog() == 0 && t.inFlight() == 0));
    assertTrue(completed.targets().stream().anyMatch(t -> t.target().equals("point") && t.confirmed() == 5));
    assertEquals(1, requests.stream().filter(r -> r.method().equals("PUT") && r.effect().equals(lost.effect())).count());
    lanes.get("each").revoked = true;
    assertThrows(SecurityException.class, () -> runtime.resident(next, local, SamplingChannel.Action.READ));
  }

  private SamplingChannel.Result proceed(SamplingChannel.Start next, SamplingPump.Local local) throws Exception {
    for (var writer : next.writers()) {
      var lane = lanes.get(writer.origin().partition().stageId().value());
      lane.channelBindings = next.binding(writer);
      lane.deliveryEpoch = next.deliveryEpoch(writer);
    }
    observing = next;
    return runtime.advance(next, local);
  }

  @Test void pressure(@TempDir Path root) throws Exception { pressure(root, false); }

  @Test void reservedPressure(@TempDir Path root) throws Exception { pressure(root, true); }

  private void pressure(Path root, boolean reserved) throws Exception {
    peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    peer.createContext("/effects/", this::receive);
    peer.start();
    try (var kafka = new SchedulerKafka()) {
      broker = kafka;
      kafka.start();
      producerTopic = kafka.newLog();
      consumerTopic = kafka.newLog();
      var input = kafka.newLog().log().topic();
      Identity source;
      try (var admin = Admin.create(kafka.settings())) { source = KafkaPointReader.sourceIdentity(admin, input); }
      try (var graph = new SamplingGraphFixture(root, source, "native", false, false, true)) {
        fixture = graph;
        evidence.addAll(graph.trace);
        if (reserved) reserve();
        for (var p : graph.partitions) lanes.put(p.stageId().value(), new Lane(p, root));

        var stream = graph.assets.content().streams().iterator().next();
        var branch = new IngressBranch(stream.ref(), id("pump"), id("P101"), RuntimeWindow.Policy.TIMELY,
            RuntimeWindow.ProgressSource.NONE, 0, 15000, List.of(new IngressBranch.Input(
                new IngressBranch.Lane(0, id("device.P101")), List.of(id("inlet"), id("outlet")))));
        var subscription = Subscription.timed(new Key(stream, graph.assets.ref().contentDigest(), id("live")),
            graph.partition("ingress"), Map.of(0, 0L), id("source"), List.of(branch));
        var permit = new PartitionCommit.Permit(subscription.ingress(), 1, id("ingress"));
        var clock = new Clock() {
          @Override public ZoneId getZone() { return ZoneOffset.UTC; }
          @Override public Clock withZone(ZoneId zone) { return this; }
          @Override public Instant instant() { return Instant.ofEpochMilli(now); }
        };
        try (var writer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer());
             var reader = new SharedKafkaReader(kafka.settings(), input, subscription.key(), 8192,
                 (offset, digest, type, time) -> now);
             var log = kafka.open(kafka.newLog(), subscription.start(), subscription.version(), permit)) {
          var ingress = new IngressRun(subscription, graph.routes, (s, p) -> assertEquals(permit, p), permit,
              log, (s, p, c) -> fail(), clock);
          var inlet = List.of(.5, .55, .6, .6, .65);
          var outlet = List.of(1.2, 1.35, 1.35, 1.35, 1.5);
          for (int i = 0; i < TIMES.size(); i++) {
            now = TIMES.get(i);
            var raw = JSON.writeValueAsString(Map.of("deviceId", "device.P101", "timestamp", now,
                "properties", Map.of("inlet", inlet.get(i), "outlet", outlet.get(i))));
            var offset = writer.send(new ProducerRecord<>(input, 0, null, raw)).get(15, SECONDS).offset();
            evidence.add("source@" + offset + "=" + raw);
            assertEquals(i, offset);
            var request = ingress.request(0);
            var read = reader.poll(request, Duration.ofSeconds(15)).orElseThrow();
            assertTrue(request.commit(read, ingressAttempts::add));
            assertFalse(request.commit(read, ignored -> fail()));
            if (i == 2) {
              session(ingress, true);
              assertEquals(4, requests.size());
              lanes.values().forEach(Lane::rotate);
              if (reserved) {
                ledger.close();
                reserve();
              }
            }
          }
          session(ingress, false);
          assertEquals(5, ingressAttempts.size());
          assertEquals(16, effects.size());
          assertEquals(5, points.size());
          assertEquals(12, requests.size());
          assertTrue(requests.contains(new Request("GET", "change", lost.effectId().value(), lost.attemptId().value(),
              lost.target().payloadDigest().value(), "")));
          evidence.add("verified effects=" + effects.size() + " POINT=" + points.size() + " HTTP=" + requests.size() + " unknown=0");
        }
      }
    } finally {
      peer.stop(0);
      if (ledger != null) ledger.close();
      requests.forEach(request -> evidence.add(WorkerPreparationCodec.write(request)));
      Files.write(Path.of(reserved ? "target/runtime-session-graph.txt" : "target/runtime-sampling-graph.txt"), evidence);
    }
  }
}
