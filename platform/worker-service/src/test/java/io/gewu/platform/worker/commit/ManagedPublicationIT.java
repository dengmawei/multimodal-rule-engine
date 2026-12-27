package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static io.gewu.platform.worker.commit.ManagedPublicationTest.*;
import static io.gewu.platform.worker.commit.PointSubscriptionTest.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.LogicalPartitionPlan;
import io.gewu.platform.plan.PartitionPlanner.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.worker.commit.DeliveryJournal.Binding;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.delivery.*;
import io.gewu.platform.worker.publication.ManagedPublication;
import io.gewu.platform.worker.publication.PublicationPanel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 输入取同轮四包压差 Kafka 回读。计算、交付、点与两个订阅各用独占日志，控制许可与原文保管由测试提供。 */
class ManagedPublicationIT implements DeliveryJournal.Access, RuntimeRecovery.Access, TargetDelivery.Access {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity CHANNEL = id("pressure-input");
  private static final TargetDelivery.Limits LIMIT = new TargetDelivery.Limits(20, 65536);
  private final RuntimeJsonCodec codec = new RuntimeJsonCodec();
  private final Boundary start = new Boundary(SOURCE, 0, 0, PackageDigest.ofBytes(new byte[0]));
  private final Map<Boundary, RuntimeCommit> frames = new LinkedHashMap<>();
  private final Map<Boundary, ManagedPublication.Candidate> materials = new HashMap<>();
  private final Map<Identity, String> bodies = new HashMap<>();
  private final List<String> evidence = new ArrayList<>();
  private final List<PartitionBatch> retained = new ArrayList<>();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final Gate gate = new Gate();
  private final PublicationPanel panel = panel(SOURCE, false, OUTPUTS, true);
  private final ManagedPublication runtime = new ManagedPublication(panel);
  private Authority authority;

  @Override public Authority current() { return authority; }
  @Override public void requireWriter(long epoch) { assertTrue(epoch == 1 || epoch == 2); }
  @Override public RuntimeCommit committed(Boundary ref) { return Objects.requireNonNull(frames.get(ref)); }
  @Override public Lookup lookup(Boundary ref) {
    return new Lookup(2, ref, frames.containsKey(ref) ? Outcome.COMMITTED : Outcome.UNKNOWN);
  }
  @Override public byte[] state(Boundary ref) { return materials.get(ref).state().bytes(); }
  @Override public int size(Target target) { return read(target).length; }
  @Override public byte[] read(Target target) { return bodies.get(target.payloadRef()).getBytes(UTF_8); }
  @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
    assertEquals(authority.head(), frame.predecessor());
  }
  @Override public void requireDelivery(Binding binding, DeliveryEndpoint endpoint, TargetDelivery.Operation op) {
    assertTrue(panel.deliveries().contains(binding));
  }

  private record Request(String method, String target, String effect, String attempt, String digest, String body) {}

  private void receive(HttpExchange exchange) throws IOException {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      var row = new Request(exchange.getRequestMethod(), headers.getFirst("X-Gewu-Target-Id"),
          exchange.getRequestURI().getPath().substring("/effects/".length()), headers.getFirst("X-Gewu-Attempt-Id"),
          headers.getFirst("X-Gewu-Effect-Digest"), new String(exchange.getRequestBody().readAllBytes(), UTF_8));
      requests.add(row);
      if (requests.size() == 1) {
        // 对端已登记第一笔，故意丢弃其回执正文。
        exchange.sendResponseHeaders(204, -1);
        return;
      }
      var reply = WorkerPreparationCodec.write(Map.of("targetId", row.target(), "effectId", row.effect(),
          "payloadDigest", row.digest(), "receiptId", "receipt-" + requests.size())).getBytes(UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, reply.length);
      exchange.getResponseBody().write(reply);
    }
  }

  private TargetDelivery delivery(DeliveryJournal journal, HttpServer peer) {
    var routes = new HashMap<Binding, TargetDelivery.Route>();
    for (var binding : panel.deliveries()) {
      var target = new ResultDelivery.Target(binding.targetId(), binding.bindingVersion());
      var client = new HttpTarget(target, "http://127.0.0.1:" + peer.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1);
      routes.put(binding, new TargetDelivery.Route(new DeliveryEndpoint.Http(client), LIMIT, LIMIT));
    }
    return new TargetDelivery(journal, this, LIMIT, routes);
  }

  @Test void originalAttemptAndIndependentSubscriptions(@TempDir Path archive) throws Exception {
    var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    peer.createContext("/effects/", this::receive);
    peer.start();
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var computation = kafka.newLog();
      var receipts = kafka.newLog();
      var change = panel.deliveries().stream().filter(b -> b.targetId().equals(id("change"))).findFirst().orElseThrow();
      var format = new DeliverySamples(DeliverySamples.VECTORS).frame.stateFormat();
      authority = new Authority(start, 1, id("writer"), Map.of(CHANNEL, 0L), format, null);
      RuntimeCheckpoint.Proof proof;
      RuntimeDelivery lost;
      try (var journal = DeliveryJournal.open(kafka.settings(), receipts, start, 1, this)) {
        var delivery = delivery(journal, peer);
        proof = RuntimeCheckpoint.capture(authority, null, runtime.initial().bytes(), journal).retain(archive);
        publish(kafka, computation, delivery);
        lost = delivery.poll(change, SEND).orElseThrow().attempt();
        assertEquals(1, delivery.status(change).unknown());
        assertTrue(delivery.poll(change, SEND).isEmpty());
        for (var lane : panel.deliveries()) {
          if (lane.equals(change)) continue;
          while (delivery.poll(lane, SEND).isPresent()) assertEquals(0, delivery.status(lane).unknown());
        }
        assertEquals(8, requests.size());
      }

      var base = RuntimeCheckpoint.load(archive, proof);
      try (var journal = DeliveryJournal.open(kafka.settings(), receipts, start, 2, this, base.delivery())) {
        authority = new Authority(authority.head(), 2, id("new-writer"), authority.nextPositions(), format, authority.head());
        var recovered = RuntimeRecovery.restore(kafka.settings(), computation, proof, base, journal, this);
        var snapshot = runtime.restore(recovered.checkpoint().stateBytes());
        assertEquals(materials.get(authority.head()).state(), snapshot);
        assertEquals(runtime.pendingActions(snapshot), recovered.checkpoint().pendingActions());
        assertEquals(15000, recovered.checkpoint().pendingActions().get(0).dueMillis());
        assertTrue(runtime.tick(snapshot, PERIOD, 10000).calculations().isEmpty());
        evidence.add("replayed=" + frames.size() + " head=" + authority.head().frameDigest().value()
            + " nextTick=15000 channel=" + recovered.checkpoint().nextPositions().get(CHANNEL));

        var delivery = delivery(journal, peer);
        assertTrue(delivery.poll(change, SEND).isEmpty());
        assertEquals(lost, delivery.poll(change, LOOKUP).orElseThrow().attempt());
        while (delivery.poll(change, SEND).isPresent()) assertEquals(0, delivery.status(change).unknown());
        assertEquals(0, delivery.backlog().items());
        assertEquals(authority.head(), journal.releaseThrough());
        checkRequests(journal);
      }
      subscribe(kafka);
      Files.write(Path.of("target/publication-receipts.txt"), evidence);
    } finally {
      peer.stop(0);
    }
  }

  private void publish(SchedulerKafka kafka, KafkaBatchLog.Binding topic, TargetDelivery delivery) throws Exception {
    var domain = new NodeRequirements.Partition(PUMP.domain(), edge(false).contract().keySemantics());
    var stages = List.of(SOURCE.stageId(), U.partition().stageId()).stream().map(stage ->
        new Stage(stage, domain, id("ordered"), List.of(), List.of(new Budget(65536, 1, List.of())),
            null, List.of(new Member(PUMP.value(), 65536, 1, null)))).toList();
    var exchange = new Exchange(id("point-edge"), SOURCE.stageId(), U.partition().stageId(), null, List.of());
    var plan = LogicalPartitionPlan.freeze(new io.gewu.platform.plan.PartitionPlanner.Request(start.frameDigest(), null,
        1, 1, stages, List.of(exchange)), Strategy.STABLE);
    evidence.add("partitions=" + plan.digest().value());
    var path = Path.of("../operator-examples/field-calculation/target/joint-recovered-1.json");
    var input = Files.readAllBytes(path);
    assertArrayEquals(input, Files.readAllBytes(path.resolveSibling("joint-recovered-4.json")));
    evidence.add("input=" + PackageDigest.ofBytes(input).value());
    var settings = new HashMap<>(kafka.settings());
    settings.put("transactional.id", "pressure-" + topic.topicId());
    try (var producer = new KafkaProducer<>(settings, new ByteArraySerializer(), new ByteArraySerializer())) {
      producer.initTransactions();
      var snapshot = runtime.initial();
      long next = 0;
      for (var step : WorkerPreparationCodec.read(input, Step[].class)) {
        ManagedPublication.Candidate candidate;
        var inputs = new ArrayList<Input>();
        if (step.kind() == Kind.TIMER) {
          if (!step.trigger().itemId().equals(PERIOD) || step.trigger().offset() > 10000) continue;
          candidate = runtime.tick(snapshot, PERIOD, step.trigger().offset());
        } else {
          if (step.points().isEmpty()) continue;
          var source = PartitionUpdate.decode(step.points().get(0).payload());
          var row = JSON.readTree(source);
          assertEquals("MPa", row.at("/units/dp").stringValue());
          long second = row.at("/eventTime/epochSeconds").longValue();
          var record = emission(step.trigger().offset(), second, row.at("/fields/dp").doubleValue(), 0);
          candidate = runtime.accept(snapshot, record, 0, second * 1000);
          inputs.add(new Input(CHANNEL, next, next + 1, PackageDigest.ofBytes(source)));
          next++;
        }

        var frame = new RuntimeCommit(2, authority.head(), 1, authority.permitId(), authority.head().commitSeq() + 1,
            inputs, authority.stateFormat(), PackageDigest.ofBytes(candidate.state().bytes()),
            runtime.pendingActions(candidate.state()), candidate.calculations(),
            candidate.handoffs(plan, candidate.calculations(), 0, U.partition().stageId()));
        plan.requireFrame(frame);
        bodies.putAll(candidate.payloads());
        var ref = delivery.reserve(frame, authority).original();
        producer.beginTransaction();
        producer.send(new ProducerRecord<>(topic.log().topic(), 0, null, codec.write(frame).getBytes(UTF_8))).get();
        producer.commitTransaction();
        frames.put(ref, frame);
        materials.put(ref, candidate);
        assertEquals(Decision.RESTORE_COMMITTED, delivery.scan(ref));
        authority = new Authority(ref, 1, authority.permitId(), Map.of(CHANNEL, next), authority.stateFormat(), null);
        snapshot = candidate.state();
      }
      assertEquals(5, next);
      assertEquals(8, frames.size());
    }
  }

  private void checkRequests(DeliveryJournal journal) {
    assertEquals(12, requests.size());
    var first = requests.get(0);
    assertEquals(new Request("GET", "change", first.effect(), first.attempt(), first.digest(), ""), requests.get(8));
    var actual = new TreeMap<String, List<Double>>();
    var effects = new HashSet<String>();
    for (var request : requests) {
      evidence.add(String.join(" ", request.method(), request.target(), request.effect(), request.attempt(),
          request.digest(), request.body().isEmpty() ? "empty" : request.body()));
      if (request.method().equals("GET")) continue;
      assertEquals("PUT", request.method());
      assertTrue(effects.add(request.effect()));
      var item = journal.item(id(request.effect()));
      assertEquals(1, item.attempts().size());
      var proof = item.attempts().get(0).delivery();
      assertNotNull(proof.confirmation());
      assertEquals(proof.attemptId().value(), request.attempt());
      assertEquals(proof.target().targetId().value(), request.target());
      assertEquals(PackageDigest.ofBytes(request.body().getBytes(UTF_8)).value(), request.digest());
      var row = JSON.readTree(request.body());
      assertEquals("MPa", row.at("/units/dp").stringValue());
      if (request.target().equals("period")) {
        long planned = row.path("plannedAt").longValue();
        assertTrue(planned == 5000 || planned == 10000);
        assertEquals(planned == 5000 ? 4 : 8, row.at("/eventTime/epochSeconds").longValue());
      } else assertEquals(proof.outputId().value(), row.path("outputId").stringValue());
      actual.computeIfAbsent(request.target(), ignored -> new ArrayList<>()).add(row.at("/fields/dp").doubleValue());
    }
    assertEquals(Map.of("each", List.of(.65, .8, .75, .75, .85), "change", List.of(.65, .8, .75, .85),
        "period", List.of(.75, .85)), actual);
    evidence.add("confirmed=" + actual + " unknown=0");
  }

  private void subscribe(SchedulerKafka kafka) throws Exception {
    var up = kafka.newLog();
    var down = kafka.newLog();
    var first = kafka.newLog();
    var steps = new ArrayList<Step>();
    frames.forEach((ref, frame) -> {
      if (frame.handoffs().isEmpty()) return;
      var update = materials.get(ref).points().get(0);
      assertThrows(IllegalStateException.class, () -> ManagedPublication.pointStep(frame,
          new Lookup(2, ref, Outcome.UNKNOWN), 0, update, U.partition(), steps.size()));
      assertThrows(IllegalArgumentException.class, () -> ManagedPublication.pointStep(frame, lookup(ref), 0,
          new PointUpdate(update.point(), update.binding(), bytes("wrong")), U.partition(), steps.size()));
      steps.add(ManagedPublication.pointStep(frame, lookup(ref), 0, update, U.partition(), steps.size()));
    });
    assertEquals(5, steps.size());
    try (var producer = kafka.open(up, zero(U), VERSION, U);
         var newcomer = kafka.open(first, zero(FIRST), VERSION, FIRST)) {
      var stream = producer.trackPoints(U, panel.points(), gate);
      try (var paused = kafka.open(down, zero(D2), VERSION, D2)) {
        var consumer = new PointSubscription(paused, D2, route(POINT), retained::add);
        assertEquals(0, consumer.start(stream, Instant.EPOCH).confirmed());
        submit(producer, U, steps.get(0));
        assertEquals(1, consumer.poll(stream, 1).confirmed());
      }

      submit(producer, U, steps.get(1), steps.get(2), steps.get(3));
      var live = new PointSubscription(newcomer, FIRST, route(POINT), retained::add);
      assertEquals("0.75", live.start(stream, Instant.ofEpochSecond(7)).initial().value());
      assertTrue(outputs(newcomer).isEmpty());
      var next = owner("D2", 2);
      try (var recovered = kafka.open(down, zero(next), VERSION, next)) {
        var reader = new PointSubscription(recovered, next, route(POINT), retained::add);
        var resume = reader.resume(stream);
        assertEquals(1, resume.resumeAfter());
        assertEquals(4, resume.resumeThrough());
        gate.allowed = false;
        assertThrows(SecurityException.class, () -> reader.poll(stream, 1));
        assertThrows(SecurityException.class, () -> reader.receipt(stream));
        gate.allowed = true;
        assertEquals(3, reader.poll(stream, 2).confirmed());
        submit(producer, U, steps.get(4));
        assertEquals(4, reader.poll(stream, 10).confirmed());
        assertEquals(5, reader.poll(stream, 10).confirmed());
        assertEquals(5, live.poll(stream, 10).confirmed());
        var all = stream.read(POINT.point(), id("D2"), producer.head(), 0, 10).events();
        assertEquals(List.of("0.65", "0.8", "0.75", "0.75", "0.85"), all.stream().map(PointEvent::value).toList());
        assertEquals(all, outputs(recovered));
        assertEquals(all.subList(4, 5), outputs(newcomer));
        all.forEach(event -> evidence.add("point=" + WorkerPreparationCodec.write(event)));
        evidence.add("first=" + WorkerPreparationCodec.write(live.receipt(stream)));
        evidence.add("resume=" + WorkerPreparationCodec.write(reader.receipt(stream)));

        submit(producer, U, stream.due(Instant.ofEpochSecond(23)).orElseThrow());
        assertEquals(6, reader.poll(stream, 1).confirmed());
        assertEquals("EXPIRED", outputs(recovered).get(5).invalidReason());
        assertEquals(5, live.receipt(stream).progress().confirmed());
      }
    }
    var owner = owner("U", 2);
    try (var restored = kafka.open(up, zero(U), VERSION, owner)) {
      var stream = restored.trackPoints(owner, panel.points(), gate);
      var latest = stream.initialize(POINT.point(), id("D2"), restored.head(), Instant.ofEpochSecond(24));
      assertEquals(PointStream.State.EXPIRED, latest.state());
      assertNull(latest.value());
      evidence.add("reopened=" + WorkerPreparationCodec.write(latest));
    }
  }
}
