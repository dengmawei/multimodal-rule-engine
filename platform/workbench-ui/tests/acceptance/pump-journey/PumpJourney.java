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
    Run(SchedulerKafka kafka, String mode, String graph, String version) throws Exception {
      this(kafka, kafka.newLog(), new Partition(id("plant-a"), id(mode + "-run-" + graph),
          id(version), id(graph), id("p0")));
    }

    Permit permit(int epoch) { return new Permit(part, epoch, id("writer-" + epoch)); }

    PartitionJournal open(int epoch) {
      var start = new Boundary(part, 0, 0, PackageDigest.ofBytes(new byte[0]));
      return kafka.open(log, start, VERSION, permit(epoch));
    }

    List<Step> append(PartitionJournal journal, List<Step> steps) {
      var batch = new PartitionBatch(permit(6), journal.head(), id("batch-" + journal.head().commitSeq()), VERSION, steps);
      assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
      return journal.committed(journal.head().commitSeq()).steps();
    }

    List<Step> replay(List<Step> steps, Map<String, Object> evidence) {
      try (var writer = open(6)) { append(writer, steps); }
      try (var reader = open(7)) {
        var committed = reader.committed(1).steps();
        assertEquals(steps, committed);
        evidence.put(part.stageId().value(), reader.head());
        return committed;
      }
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
      var u = new Run(kafka, mode, "U", "V2");
      var v = new Run(kafka, mode, "V", "V3");
      var h = new Run(kafka, mode, "H", "V5");
      var pressure = u.replay(operators.produce(u.part), operators.evidence);
      var means = v.replay(operators.aggregate(v.part, pressure), operators.evidence);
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
        operators.dashboard(h.part, means, steps -> h.append(writer, steps));
      }
      serve(mode, h, means, operators.evidence);
    }
  }
}
