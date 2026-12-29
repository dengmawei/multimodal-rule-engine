package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.MeterChannel.*;
import io.gewu.platform.plan.EventChannel.Key;
import io.gewu.platform.plan.EventChannel.Prepared;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.api.PreparationController;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import io.gewu.platform.worker.client.RuntimeControlClient;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.*;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 真实回环 Kafka、精确包和独立日志回读。控制权限与逐设备进度签发为测试边界。 */
class MeterGraphKafkaIT {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final Identity INPUT = id("input");
  private final Path output = Path.of("target/meter-proof");
  private final List<String> evidence = new ArrayList<>();

  private final class Control implements RuntimeAccess.Control {
    private final Map<Partition, Attempt> latest = new HashMap<>();
    private final Map<Boundary, Attempt> originals = new HashMap<>();
    private final Map<Boundary, Lookup> confirmed = new HashMap<>();
    private Start accepted;
    private boolean lost;
    private boolean revoked;
    private int registrations;
    private int queries;
    private int admissions;
    private final List<Long> taken = new ArrayList<>();
    private long now;

    // 只在专项替换报告时钟，按独立样本的到达顺序推进，原报初收仍取 Kafka 追加时间。
    final Clock clock = new Clock() {
      @Override public ZoneId getZone() { return ZoneOffset.UTC; }
      @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
      @Override public Instant instant() { return Instant.ofEpochMilli(now); }
    };

    @Override public void meter(Start start) {
      if (revoked || !accepted.equals(start)) throw new SecurityException("METER_CONTROL_REQUIRED");
      admissions++;
    }

    @Override public void check(Receipt receipt, Authority owner) {
      if (revoked || !accepted.receipt().equals(receipt) || accepted.writers().stream().noneMatch(w ->
          w.origin().partition().equals(owner.head().partition()) && w.epoch() == owner.ownerEpoch()
              && w.permit().equals(owner.permitId()) && w.format().equals(owner.stateFormat())))
        throw new SecurityException("FENCED_WRITER");
    }

    @Override public void register(Receipt receipt, Authority owner, RuntimeCommit frame) {
      check(receipt, owner);
      frame.requireAppend(owner);
      var prior = latest.get(owner.head().partition());
      if (prior != null) {
        assertEquals(Outcome.COMMITTED, prior.outcome());
        assertEquals(prior.candidate(), owner.head());
      }
      var next = frame.inputs().get(0).nextPosition();
      var attempt = new Attempt(owner.head(), CODEC.reference(frame), Map.of("input", owner.nextPositions().get(INPUT)),
          Map.of("input", next), Outcome.UNKNOWN);
      assertNull(originals.put(attempt.candidate(), attempt));
      latest.put(owner.head().partition(), attempt);
      registrations++;
    }

    @Override public void settle(Receipt receipt, Authority owner, Lookup proof) {
      check(receipt, owner);
      var attempt = originals.get(proof.requested());
      assertEquals(Outcome.UNKNOWN, attempt.outcome());
      assertEquals(Outcome.COMMITTED, proof.outcome());
      if (lost && proof.requested().partition().stageId().equals(id("shift"))
          && proof.requested().commitSeq() == 4) {
        lost = false;
        evidence.add("lost " + WorkerPreparationCodec.write(attempt));
        throw new IllegalStateException("LOST_AFTER_KAFKA_COMMIT");
      }
      var resolved = new Attempt(attempt.before(), attempt.candidate(), attempt.beforePositions(),
          attempt.afterPositions(), proof.outcome());
      confirmed.put(proof.requested(), proof);
      originals.put(proof.requested(), resolved);
      latest.put(owner.head().partition(), resolved);
      long seq = proof.requested().commitSeq();
      var stage = proof.requested().partition().stageId().value();
      if (stage.equals("delta") && seq % 2 == 0) now = taken.get(Math.toIntExact(seq / 2 - 1));
      if (stage.equals("day") && seq % 2 == 0)
        for (var cutoff : accepted.cutoffs())
          if (seq == 2 * (cutoff.nextOffset() - 1)) now = cutoff.plannedMillis();
    }

    @Override public Optional<Attempt> latest(Receipt receipt, Authority owner) {
      check(receipt, owner);
      return Optional.ofNullable(latest.get(owner.head().partition()));
    }

    @Override public Optional<Attempt> original(Receipt receipt, Authority owner, Boundary candidate) {
      check(receipt, owner);
      queries++;
      return Optional.ofNullable(originals.get(candidate));
    }

    @Override public void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings) {
      fail("审计端不得触发外发");
    }
  }

  /** 与正式入口一样使用固定会话头和 WorkerPreparationCodec，不在测试日志打印请求或令牌。 */
  private static MvcResult invoke(MockMvc mvc, String token, String path, String raw, int expected) throws Exception {
    var call = post("/internal/worker/meter/" + path).contentType("application/json").content(raw.getBytes(UTF_8));
    if (token != null) call.header("X-Gewu-Worker-Control-Authorization", "Bearer " + token);
    var result = mvc.perform(call).andReturn();
    if (expected != result.getResponse().getStatus() && result.getResolvedException() != null)
      throw result.getResolvedException();
    assertEquals(expected, result.getResponse().getStatus());
    return result;
  }

  @Test void reportsAndRecovery(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        for (var name : List.of("late", "normal", "missing", "replacement", "historical"))
          run(root, kafka, admin, name);
      }
    }
  }

  private static Start start(Prepared prepared, SamplingChannel.Storage storage, String topic, int epoch,
                             List<Mark> marks, List<Cutoff> cutoffs) {
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var origin : prepared.origins()) writers.add(new SamplingChannel.Writer(origin.head(), epoch,
        id("grant-" + writers.size() + "-" + epoch), origin.format(), writers.size(), 0));
    return new Start(prepared.reservation().session(), prepared.receipt(), storage, writers,
        System.currentTimeMillis() + 180000, topic, marks.size(), marks, cutoffs);
  }

  private void run(Path root, SchedulerKafka kafka, Admin admin, String name) throws Exception {
    String input = "meter-" + UUID.randomUUID(), log = "reports-" + UUID.randomUUID();
    var topics = admin.createTopics(List.of(new NewTopic(input, 1, (short) 1)
        .configs(Map.of("message.timestamp.type", "LogAppendTime")),
        new NewTopic(log, 8, (short) 1)
            .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
    topics.all().get(30, SECONDS);
    var run = "run-" + UUID.randomUUID();
    var topic = topics.topicId(input).get(15, SECONDS).toString();
    var historical = name.equals("historical");
    var late = name.equals("late");
    try (var graph = new MeterGraphFixture(root, KafkaPointReader.sourceIdentity(admin, input), run);
         var producer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
      var request = graph.request;
      var storage = new SamplingChannel.Storage("plant", run, request.command().plan().planFingerprint().value(),
          admin.describeCluster().clusterId().get(15, SECONDS), input, 0, 0, log,
          topics.topicId(log).get(15, SECONDS).toString(), 28800000, null, 32, 16777216);
      var control = new Control();
      var marks = new ArrayList<Mark>();
      var cutoffs = new ArrayList<Cutoff>();
      var path = Path.of("../build-support/local-integration/pump-samples/v2/shifts-"
          + (historical ? "normal" : name) + ".json");
      var actions = tools.jackson.databind.json.JsonMapper.builder().build().readTree(Files.readString(path)).get("actions");
      String previous = "";
      evidence.clear();
      evidence.add("case " + name);
      evidence.add("packages " + WorkerPreparationCodec.write(request.command().bindings()));
      for (var row : actions) {
        long at = row.get("at").asLong() * 1000;
        if (row.has("end")) {
          long end = row.get("end").asLong() * 1000;
          cutoffs.add(new Cutoff("shift", "P1", marks.size(), end, at, "test-control", "shift-" + end));
          if (end == 86400000) cutoffs.add(new Cutoff("day", "P1", marks.size(), end, at, "test-control", "day-" + end));
          continue;
        }
        long sample = row.get("sample").asLong() * 1000;
        var fields = row.get("fields");
        var sampleId = row.get("id").asString();
        var raw = WorkerPreparationCodec.write(Map.of("deviceId", "D1", "timestamp", sample, "properties",
            Map.of("reading", fields.get("reading").asDouble(), "meter", fields.get("meter").asString(),
                "rollovers", "0", "sampleId", sampleId, "previousSample", previous)));
        previous = sampleId;
        var offset = producer.send(new ProducerRecord<>(input, 0, null, raw)).get(15, SECONDS).offset();
        assertEquals(marks.size(), offset);
        marks.add(new Mark("P1", "D1", 0, offset + 1, sample + 1, "test-control", "proof-" + offset));
        control.taken.add(Math.max(sample + 1, at));
        evidence.add("row " + raw);
      }
      evidence.add("marks " + WorkerPreparationCodec.write(marks));
      evidence.add("cutoffs " + WorkerPreparationCodec.write(cutoffs));
      MeterChannel.Result completed = null;
      long firstStart = System.currentTimeMillis();
      for (int pass = late ? 0 : 1; pass <= (late || historical ? 2 : 1); pass++) {
        try (var ledger = new PreparationLedger(request.host(), 1)) {
          var runtime = graph.runtime(ledger, control, historical ? Clock.systemUTC() : control.clock);
          var token = UUID.randomUUID().toString();
          var local = new Local(root, request.host().sdkDigest(), token);
          var channel = new SamplingPump.Local(kafka.settings(), "", ignored -> fail("禁止外发"));
          var mvc = MockMvcBuilders.standaloneSetup(new PreparationController(ledger, null, local,
              new MockEnvironment(), Optional.empty(), Optional.of(runtime), Optional.of(channel))).build();
          var key = WorkerPreparationCodec.write(new Key(request.host(), request.command()));
          assertEquals(request.format(), read(invoke(mvc, token, "format", key, 200), CodecRef.class));
          var prepared = read(invoke(mvc, token, "reserve", WorkerPreparationCodec.write(request), 200), Prepared.class);
          assertEquals(prepared, read(invoke(mvc, token, "origins", key, 200), Prepared.class));
          var start = start(prepared, storage, topic, Math.max(1, pass), marks, cutoffs);
          var body = WorkerPreparationCodec.write(start);
          if (pass == 0) {
            verifyCallback(start, request.fingerprint());
            invoke(mvc, null, "advance", body, 403);
            control.accepted = start(prepared, storage, "other", 1, marks, cutoffs);
            denied(mvc, token, control.accepted, "METER_SOURCE_MISMATCH");
            var other = new ArrayList<>(marks);
            other.set(0, new Mark("P1", "D2", 0, 1, 1, "test-control", "bad"));
            control.accepted = start(prepared, storage, topic, 1, other, cutoffs);
            denied(mvc, token, control.accepted, "MARKER_DEVICE_MISMATCH");
            var wrong = new ArrayList<>(cutoffs);
            wrong.set(0, new Cutoff("shift", "P1", 2, 28800000, 29100001, "test-control", "wrong"));
            control.accepted = start(prepared, storage, topic, 1, marks, wrong);
            denied(mvc, token, control.accepted, "METER_CUTOFF_MISMATCH");
            control.accepted = start;
            control.revoked = true;
            denied(mvc, token, start, "METER_CONTROL_REQUIRED");
            control.revoked = false;
            assertEquals(0, control.registrations);
            control.lost = true;
            denied(mvc, token, start, "LOST_AFTER_KAFKA_COMMIT");
            denied(mvc, token, start, "QUERY_ORIGINAL_COMMIT");
            continue;
          }
          if (pass == 2) {
            var old = control.accepted.writers().get(0).authority();
            control.accepted = start;
            assertThrows(SecurityException.class, () -> control.check(start.receipt(), old));
          }
          control.accepted = start;
          var current = read(invoke(mvc, token, "advance", body, 200), MeterChannel.Result.class);
          assertEquals(start.digest(), current.request());
          assertEquals(marks.size(), current.nextOffset());
          assertEquals(0, current.late());
          assertEquals("P1", current.lanes().get(0).branch());
          assertEquals(86400001, current.lanes().get(0).progress());
          assertEquals(current, read(invoke(mvc, token, "advance", body, 200), MeterChannel.Result.class));
          if (completed != null) {
            assertEquals(completed.stages(), current.stages());
            assertEquals(completed.intervals(), current.intervals());
            assertEquals(completed.shifts(), current.shifts());
            assertEquals(completed.days(), current.days());
            assertEquals(completed.pending(), current.pending());
            assertTrue(control.queries >= 4);
          }
          completed = current;
          assertTrue(control.admissions > 0);
          control.revoked = true;
          denied(mvc, token, start, "METER_CONTROL_REQUIRED");
          control.revoked = false;
          assertEquals(8 * marks.size(), control.registrations);
          assertEquals(prepared.receipt(), read(invoke(mvc, token, "release", key, 200), Receipt.class));
        }
      }
      assertNotNull(completed);
      evidence.add("result " + WorkerPreparationCodec.write(completed));
      readback(kafka, storage, completed, root, control);
      Files.createDirectories(output);
      Files.write(output.resolve(name + ".txt"), evidence, UTF_8);
      verify(completed, name, firstStart);
    }
  }

  private static BigDecimal quantity(EventRecord event, String field) {
    return ((PublicValue.DecimalValue) event.payload().values().get(field)).value().stripTrailingZeros();
  }

  private static void verify(MeterChannel.Result result, String name, long firstStart) {
    var codec = new EventRecordJsonCodec();
    assertEquals(2 * (result.nextOffset() - 1), result.intervals().size());
    assertEquals(2, result.pending().size());
    for (var queue : result.pending()) {
      assertEquals("P1", queue.member());
      assertTrue(queue.earliestTakeover() <= queue.latestTakeover());
      assertTrue(queue.latestTakeover() <= queue.lastSealed());
      if (!name.equals("historical")) {
        assertEquals(28200001L, queue.earliestTakeover());
        assertEquals(86400001L, queue.latestTakeover());
        assertEquals(86700000L, queue.lastSealed());
      }
    }
    if (name.equals("historical")) {
      assertTrue(result.pending().stream().allMatch(q -> q.entries() == result.intervals().size()
          && q.firstTakenAtMillis() >= firstStart && q.firstTakenAtMillis().equals(q.earliestTakeover())
          && q.lastSealed() <= result.observed()));
      assertTrue(result.shifts().isEmpty() && result.days().isEmpty());
      System.out.println("meter historical pending=10/10");
      return;
    }
    assertTrue(result.pending().stream().allMatch(q -> q.entries() == 0 && q.firstTakenAtMillis() == null));
    var shifts = result.shifts().stream().map(codec::decode).toList();
    var periods = shifts.stream().filter(e -> e.recordKind().equals("periodFinal")).toList();
    var corrections = shifts.stream().filter(e -> e.recordKind().equals("intervalEvidence")).toList();
    var expected = switch (name) {
      case "normal" -> List.of(86, 114, 60);
      case "late" -> List.of(80, 114, 60);
      default -> List.of(80, 100, 60);
    };
    assertEquals(expected, periods.stream().map(e -> quantity(e, "knownQuantity").intValueExact()).toList());
    var day = result.days().stream().map(codec::decode).filter(e -> e.recordKind().equals("periodFinal")).toList();
    assertEquals(1, day.size());
    assertEquals(name.equals("replacement") ? 240 : 260, quantity(day.get(0), "knownQuantity").intValueExact());
    if (!name.equals("replacement")) {
      assertEquals(260, quantity(day.get(0), "totalQuantity").intValueExact());
      assertEquals(1, result.days().size());
    }
    if (name.equals("normal")) assertTrue(corrections.isEmpty());
    else {
      assertEquals(1, corrections.size());
      var correction = corrections.get(0);
      var fields = correction.payload().values();
      if (name.equals("replacement")) {
        assertEquals(new PublicValue.TextValue("MISSING_TERMINAL"), fields.get("reason"));
        assertEquals(PublicValue.NullValue.INSTANCE, day.get(0).payload().values().get("totalQuantity"));
        var missing = result.days().stream().map(codec::decode).filter(e -> e.recordKind().equals("intervalEvidence"))
            .findFirst().orElseThrow().payload().values();
        assertEquals(fields.get("intervalId"), missing.get("intervalId"));
        assertEquals(1200000L, ((PublicValue.Int64Value) missing.get("end")).value()
            - ((PublicValue.Int64Value) missing.get("start")).value());
      } else {
        assertEquals(new PublicValue.TextValue(name.equals("late") ? "AFTER_CUTOFF" : "UNALLOCATED"), fields.get("category"));
        assertEquals(name.equals("late") ? 6 : 20, quantity(correction, "quantity").intValueExact());
      }
    }
    System.out.printf("meter %s shifts=%s day=%s%n", name, expected, quantity(day.get(0), "knownQuantity").toPlainString());
  }

  private void readback(SchedulerKafka kafka, SamplingChannel.Storage storage, MeterChannel.Result completed,
                        Path root, Control control) throws Exception {
    var events = new EventRecordJsonCodec();
    for (int i = 0; i < MeterPlan.IDS.size(); i++) {
      var binding = new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
          new TopicPartition(storage.journalTopic(), i * 2));
      var stage = completed.stages().get(i);
      var frames = new ArrayList<RuntimeCommit>();
      try (var reader = new KafkaBatchLog(kafka.settings(), binding)) {
        reader.readCommitted(bytes -> {
          var frame = CODEC.read(new String(bytes, UTF_8), RuntimeCommit.class);
          assertArrayEquals(bytes, CODEC.write(frame).getBytes(UTF_8));
          assertEquals(frames.size(), frame.inputs().get(0).position());
          assertEquals(frames.size() + 1L, frame.commitSeq());
          if (!frames.isEmpty()) assertEquals(CODEC.reference(frames.get(frames.size() - 1)), frame.predecessor());
          for (var calculation : frame.calculations()) {
            assertEquals(new BusinessKey(id("devices"), id("P1.reading")), calculation.key());
            assertTrue(calculation.results().stream().allMatch(r -> r.targets().isEmpty()));
          }
          assertEquals(Outcome.COMMITTED, control.confirmed.get(CODEC.reference(frame)).outcome());
          frames.add(frame);
        });
      }
      assertEquals(stage.next(), frames.size());
      var last = frames.get(frames.size() - 1);
      assertEquals(stage.evidence().frame(), CODEC.write(last));
      assertEquals(stage.head(), CODEC.reference(last));
      var outputs = new ArrayList<String>();
      try (var paths = Files.list(root)) {
        var file = last.stateDigest().value().substring(7);
        var folder = paths.filter(d -> Files.isRegularFile(d.resolve(file))).findFirst().orElseThrow();
        var archive = new RuntimeArchive(folder, WorkerPreparationCodec.MAX_BYTES);
        for (var frame : frames) {
          evidence.add("frame " + CODEC.write(frame));
          evidence.add("input " + new String(archive.read(frame.inputs().get(0).inputDigest()), UTF_8));
          evidence.add("state " + new String(archive.read(frame.stateDigest()), UTF_8));
          for (var handoff : frame.handoffs()) {
            var payload = archive.read(handoff.payloadDigest());
            var original = new String(payload, UTF_8);
            if (i == 1) {
              var event = events.decode(original);
              assertTrue(event.trace().isEmpty());
              var value = IntervalCoverageContract.read(event);
              assertEquals(id("P1.reading"), value.address().device());
              if (handoff.destinationStage().value().equals("shift")) outputs.add(original);
            }
            evidence.add("payload " + original);
          }
        }
      }
      if (i == 1) {
        assertEquals(completed.intervals(), outputs);
        for (var frame : frames) {
          for (int j = 0; j < frame.handoffs().size(); j += 2) {
            var shift = frame.handoffs().get(j);
            var day = frame.handoffs().get(j + 1);
            assertEquals(id("shift"), shift.destinationStage());
            assertEquals(id("day"), day.destinationStage());
            assertEquals(shift.payloadDigest(), day.payloadDigest());
            assertEquals(shift.calculationIndex(), day.calculationIndex());
          }
        }
      }
      System.out.printf("meter-readback %s frames=%d handoffs=%d%n", MeterPlan.IDS.get(i),
          frames.size(), frames.stream().mapToInt(f -> f.handoffs().size()).sum());
    }
  }

  /** 生产回调客户端连接受控回环服务。原请求、摘要、授权头和拒绝响应都必须严格匹配。 */
  private static void verifyCallback(Start start, PackageDigest wrong) throws Exception {
    var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var token = UUID.randomUUID().toString();
    var calls = new AtomicInteger();
    var origin = URI.create("http://127.0.0.1:" + http.getAddress().getPort());
    var client = new RuntimeControlClient(start.host(), () -> origin, token, Duration.ofSeconds(5));
    try {
      http.createContext("/internal/control/runtime/meter", exchange -> {
        try (exchange) {
          if (!"POST".equals(exchange.getRequestMethod())
              || !("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("X-Gewu-Worker-Control-Authorization"))
              || !Arrays.equals(WorkerPreparationCodec.write(start).getBytes(UTF_8), exchange.getRequestBody().readAllBytes())
              || calls.incrementAndGet() > 2) {
            exchange.sendResponseHeaders(403, -1);
            return;
          }
          var reply = new RuntimeControlClient.Reply(calls.get() == 1 ? start.digest() : wrong, null);
          var bytes = WorkerPreparationCodec.write(reply).getBytes(UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
        }
      });
      http.start();
      client.meter(start);
      assertEquals("RUNTIME_CONTROL_REPLY_MISMATCH", assertThrows(IllegalStateException.class,
          () -> client.meter(start)).getMessage());
      assertEquals("FENCED_WRITER", assertThrows(SecurityException.class, () -> client.meter(start)).getMessage());
      assertEquals(3, calls.get());
    } finally {
      http.stop(0);
    }
  }

  private static <T> T read(MvcResult result, Class<T> type) {
    return WorkerPreparationCodec.read(result.getResponse().getContentAsByteArray(), type);
  }

  private static void denied(MockMvc mvc, String token, Start start, String code) throws Exception {
    var response = invoke(mvc, token, "advance", WorkerPreparationCodec.write(start), 503);
    var cause = response.getResolvedException();
    assertNotNull(cause);
    if (!code.equals(cause.getMessage())) throw cause;
    System.out.println("meter-rejected " + code);
  }
}
