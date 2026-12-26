package io.gewu.platform.worker.commit;

import io.gewu.platform.asset.PressureSubscriptions;
import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.worker.commit.PartitionBatch.Step;
import io.gewu.platform.worker.host.PumpOperators;
import java.io.*;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.platform.worker.commit.HttpDelivery.Operation.*;
import static io.gewu.platform.worker.commit.JournalSamples.id;
import static io.gewu.platform.worker.commit.ReceiptPeer.Fault.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 浏览器通过标准输入提交已保存的范围和两次原尝试查证。每次运行独占 broker 和接收账本。 */
public final class PumpJourney {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final Identity VERSION = id("journey-v1");
  static final PrintStream channel = System.out;
  static final BufferedReader browser = new BufferedReader(new InputStreamReader(System.in, UTF_8));

  static JsonNode request() throws IOException {
    return JSON.readTree(Objects.requireNonNull(browser.readLine(), "browser disconnected"));
  }

  static void respond(Object data) {
    channel.println(JSON.writeValueAsString(data));
    channel.flush();
  }

  record Run(SchedulerKafka kafka, KafkaBatchLog.Binding log, Partition part) {
    Run(SchedulerKafka kafka, Identity space, String mode, String graph, String version) throws Exception {
      this(kafka, kafka.newLog(), new Partition(space, id(mode + "-run-" + graph),
          id(version), id(graph), id("p0")));
    }

    Permit permit(int epoch) { return new Permit(part, epoch, id("writer-" + epoch)); }

    PartitionJournal open(int epoch) {
      var start = new Boundary(part, 0, 0, PackageDigest.ofBytes(new byte[0]));
      return kafka.open(log, start, VERSION, permit(epoch));
    }

    List<Step> append(PartitionJournal journal, List<Step> steps) {
      var batch = new PartitionBatch(permit(6), journal.head(), id("batch-" + journal.head().commitSeq()), VERSION, steps);
      assertEquals(Outcome.COMMITTED, journal.submit(journal.preparePoints(batch)).outcome());
      return journal.committed(journal.head().commitSeq()).steps();
    }

    /** 从冻结范围绑定点流。消费者入口单独持有游标，换代回读的交接消息决定下游可使用的原行。 */
    record Transfer(List<Step> committed, List<Step> received) {}

    Transfer transfer(Run target, List<Step> steps, String field, Map<String, Object> evidence) throws Exception {
      var consumer = target.part;
      var ingress = new Run(kafka, kafka.newLog(), new Partition(consumer.spaceId(), consumer.runScope(),
          consumer.version(), id("point-input"), consumer.partitionId()));
      var definitions = new LinkedHashMap<Identity, PointStream.Binding>();
      for (var step : steps) {
        for (var update : step.points()) {
          var asset = step.trigger().groupId();
          var key = new MultiRoleSnapshot.BusinessPointKey(part.spaceId(), asset, update.point());
          definitions.putIfAbsent(asset, new PointStream.Binding(update.point(), key, new Revision("1"),
              id("out-" + update.point().value()), field, 15000, Set.of()));
        }
      }
      var bindings = List.copyOf(definitions.values());
      var access = new PointStream.Access() {
        public void requireWrite(Permit owner, PointStream.Binding binding) {
          assertEquals(part, owner.partition());
          assertTrue(bindings.contains(binding));
        }
        public void requireRead(Permit owner, PointStream.Binding binding, Identity reader) {
          requireWrite(owner, binding);
          assertEquals(consumer.runScope(), reader);
        }
      };
      var routes = new HashMap<Identity, PointSubscription.Route>();
      var attempts = new ArrayList<PartitionBatch>();
      try (var writer = open(6); var down = ingress.open(6)) {
        var stream = writer.trackPoints(permit(6), bindings, access);
        for (var binding : bindings) {
          var asset = binding.point().assetId();
          if (field.equals("mean") && !asset.equals(id("GB20"))) continue;
          var route = new PointSubscription.Route(part, binding.point(), binding.revision(),
              consumer.stageId(), consumer.partitionId());
          routes.put(asset, route);
          new PointSubscription(down, ingress.permit(6), route, attempts::add).start(stream, java.time.Instant.EPOCH);
        }
        append(writer, steps);
      }
      List<Step> committed;
      try (var reader = open(7); var down = ingress.open(7)) {
        var stream = reader.trackPoints(permit(7), bindings, access);
        committed = reader.committed(1).steps();
        assertEquals(steps.size(), committed.size());
        var subscriptions = new HashMap<Identity, PointSubscription>();
        for (var entry : routes.entrySet()) {
          var sub = new PointSubscription(down, ingress.permit(7), entry.getValue(), attempts::add);
          sub.resume(stream);
          subscriptions.put(entry.getKey(), sub);
        }
        // 每次按输入表选择一个点，保留跨点顺序。缺失、去重或串点均不能靠原始表补齐。
        for (int i = 0; i < steps.size(); i++) {
          var step = committed.get(i);
          assertEquals(steps.get(i).points(), step.points());
          var sub = subscriptions.get(step.trigger().groupId());
          if (sub != null && !step.points().isEmpty()) sub.poll(stream, 1);
        }
        evidence.put(part.stageId().value(), reader.head());
      }
      return new Transfer(committed, verified(ingress, committed, routes, evidence));
    }

    private List<Step> verified(Run ingress, List<Step> committed, Map<Identity, PointSubscription.Route> routes,
                                Map<String, Object> evidence) {
      var originals = new HashMap<String, Step>();
      for (var step : committed) {
        if (!routes.containsKey(step.trigger().groupId())) continue;
        for (var update : step.points()) {
          var body = JSON.readTree(PartitionUpdate.decode(update.payload()));
          assertNull(originals.put(body.get("updateId").asString(), step));
        }
      }
      var ordered = new ArrayList<Step>();
      try (var reopened = ingress.open(8)) {
        for (long seq = 1; seq <= reopened.head().commitSeq(); seq++) {
          for (var step : reopened.committed(seq).steps()) {
            for (var input : step.downstream()) {
              var event = JSON.readValue(PartitionUpdate.decode(input.payload()), PointEvent.class);
              assertEquals(routes.get(event.point().assetId()).point(), event.point());
              ordered.add(Objects.requireNonNull(originals.remove(event.eventId().value())));
            }
          }
        }
        assertTrue(originals.isEmpty());
        assertEquals(ordered.size(), reopened.head().nextPosition());
        evidence.put(ingress.part.runScope().value() + "-input", reopened.head());
      }
      return List.copyOf(ordered);
    }
  }

  static HttpDelivery.Result poll(HttpDelivery delivery, ReceiptPeer peer, HttpDelivery.Operation op,
                                  State expected) throws Exception {
    var result = delivery.poll(peer.target.targetId()).toCompletableFuture().get(15, SECONDS);
    assertEquals(op, result.operation());
    assertEquals(expected, result.status().progress().state());
    assertEquals(1, result.attempt().attemptNo());
    return result;
  }

  static Map<String, String> projection(HttpDelivery.Result result) {
    var progress = result.status().progress();
    var attempt = result.attempt();
    var fields = new TreeMap<String, String>();
    fields.put("outputId", progress.delivery().result().outputId().value());
    fields.put("targetId", attempt.target().targetId().value());
    fields.put("bindingVersion", attempt.target().bindingVersion().value());
    fields.put("attemptId", attempt.attemptId().value());
    fields.put("effectId", attempt.effectId().value());
    fields.put("payloadDigest", attempt.payloadDigest().value());
    fields.put("state", progress.state().name());
    if (progress.receiptId() != null) fields.put("receiptId", progress.receiptId().value());
    return fields;
  }

  static List<String> produced(List<Step> steps, String point) {
    return steps.stream().flatMap(step -> step.points().stream()).filter(p -> p.point().equals(id(point)))
        .map(p -> new String(PartitionUpdate.decode(p.payload()), UTF_8)).toList();
  }

  static String consumed(Step step) { return new String(PartitionUpdate.decode(step.source()), UTF_8); }

  static void serve(String mode, Run h, List<Step> means, Map<String, Object> evidence) throws Exception {
    try (var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B"); var journal = h.open(7);
         var delivery = new HttpDelivery(journal, h.permit(7), (p, t) -> {}, List.of(a.route(2), b.route(2)))) {
      evidence.put("H", journal.head());
      assertEquals(6, journal.head().commitSeq());
      var inputs = new ArrayList<String>();
      for (long seq = 1; seq <= journal.head().commitSeq(); seq++)
        for (var step : journal.committed(seq).steps())
          if (step.kind() == PartitionBatch.Kind.INPUT) inputs.add(consumed(step));
      evidence.put("H-subscription", PressureSubscriptions.verify("H", produced(means, "GB20.mean"), inputs));
      b.fault = LOST;
      var first = poll(delivery, a, PUT, State.ACKNOWLEDGED);
      var lost = poll(delivery, b, PUT, State.UNKNOWN);
      assertEquals(first.attempt().payloadDigest(), lost.attempt().payloadDigest());
      var payload = JSON.readTree(b.effects.get(lost.attempt().effectId().value()).payload());
      assertEquals("GB20", payload.get("objectId").asString());
      assertEquals(20000, payload.get("plannedAt").asLong());
      assertEquals(16, payload.at("/eventTime/epochSeconds").asLong());
      assertEquals(.79, payload.at("/fields/mean").asDouble(), 1e-12);
      evidence.put("deliveries", List.of(projection(first), projection(lost)));
      respond(evidence);

      var query = new TreeMap<>(projection(lost));
      query.remove("state");
      query.putAll(Map.of("operationId", mode + "-H", "spaceId", h.part.spaceId().value(),
          "runScope", h.part.runScope().value(), "version", h.part.version().value(),
          "ownerEpoch", "7", "groupId", "GB20"));
      for (var fault : List.of(UNAVAILABLE, NONE)) {
        assertEquals(JSON.valueToTree(query), request());
        b.fault = fault;
        var check = poll(delivery, b, GET, fault == NONE ? State.ACKNOWLEDGED : State.UNKNOWN);
        assertEquals(lost.attempt(), check.attempt());
        respond(projection(check));
      }
      assertEquals(List.of("PUT"), a.requests.stream().map(ReceiptPeer.Request::method).toList());
      assertEquals(List.of("PUT", "GET", "GET"), b.requests.stream().map(ReceiptPeer.Request::method).toList());
      for (var peer : List.of(a, b)) {
        assertEquals(1, peer.effects.size());
        var effect = peer.effects.values().iterator().next();
        var proof = effect.proof();
        var progress = delivery.status(id(proof.effectId())).progress();
        assertEquals(proof.receiptId(), progress.receiptId().value());
        assertEquals(proof.payloadDigest(), progress.delivery().payloadDigest().value());
        assertEquals(0, delivery.backlog(peer.target.targetId()).outstanding());
        for (var req : peer.requests) {
          assertEquals(proof.effectId(), req.effectId());
          assertEquals(effect.attemptId(), req.attemptId());
          assertEquals(proof.payloadDigest(), req.payloadDigest());
        }
      }
      respond(Map.of("requestsA", a.requests, "requestsB", b.requests, "effectsA", a.effects, "effectsB", b.effects));
    }
  }

  public static void main(String[] args) throws Exception {
    System.setOut(System.err);
    String mode = args[0];
    try (var operators = new PumpOperators(mode, request()); var kafka = new SchedulerKafka()) {
      kafka.start();
      var u = new Run(kafka, operators.spaceId(), mode, "U", "V2");
      var v = new Run(kafka, operators.spaceId(), mode, "V", "V3");
      var h = new Run(kafka, operators.spaceId(), mode, "H", "V5");
      operators.checkPower(u.part);
      var pressure = u.transfer(v, operators.produce(u.part), "dp", operators.evidence).received();
      var transfer = v.transfer(h, operators.aggregate(v.part, pressure), "mean", operators.evidence);
      var means = transfer.committed();
      operators.compare(mode, v.part, pressure, means);
      // 比对全部计算点的有序原文。直报和两次保留原时间的判定回调单独计数。
      var updates = pressure.stream().map(step -> new String(
          PartitionUpdate.decode(step.points().get(0).payload()), UTF_8)).toList();
      assertEquals(updates, means.stream().filter(step -> !step.trigger().itemId().equals(id("P062")))
          .map(PumpJourney::consumed).toList());
      var inputs = means.stream().filter(step -> step.trigger().itemId().equals(id("P061")))
          .map(PumpJourney::consumed).toList();
      operators.evidence.put("V-subscription",
          PressureSubscriptions.verify("V", produced(pressure, "P061.dp"), inputs));
      try (var writer = h.open(6)) {
        operators.dashboard(h.part, transfer.received(), steps -> h.append(writer, steps));
      }
      serve(mode, h, means, operators.evidence);
    }
  }
}
