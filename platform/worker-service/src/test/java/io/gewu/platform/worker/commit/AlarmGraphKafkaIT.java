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
import io.gewu.platform.plan.AlarmChannel.*;
import io.gewu.platform.plan.EventChannel.Key;
import io.gewu.platform.plan.EventChannel.Prepared;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.api.PreparationController;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import io.gewu.platform.worker.client.RuntimeControlClient;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.ingress.AlarmIngress;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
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
public class AlarmGraphKafkaIT {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final Identity INPUT = id("input");
  private final Path output = Path.of("target/alarm-proof");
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

    @Override public void alarm(Start start) {
      if (revoked || !accepted.equals(start)) throw new SecurityException("ALARM_CONTROL_REQUIRED");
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
      if (lost && proof.requested().partition().stageId().equals(id("sustained-alarm"))
          && proof.requested().commitSeq() == 6) {
        lost = false;
        evidence.add("lost " + WorkerPreparationCodec.write(attempt));
        throw new IllegalStateException("LOST_AFTER_KAFKA_COMMIT");
      }
      var resolved = new Attempt(attempt.before(), attempt.candidate(), attempt.beforePositions(),
          attempt.afterPositions(), proof.outcome());
      confirmed.put(proof.requested(), proof);
      originals.put(proof.requested(), resolved);
      latest.put(owner.head().partition(), resolved);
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
    var call = post("/internal/worker/alarm/" + path).contentType("application/json").content(raw.getBytes(UTF_8));
    if (token != null) call.header("X-Gewu-Worker-Control-Authorization", "Bearer " + token);
    var result = mvc.perform(call).andReturn();
    if (expected != result.getResponse().getStatus() && result.getResolvedException() != null)
      throw result.getResolvedException();
    assertEquals(expected, result.getResponse().getStatus());
    return result;
  }

  public static final long BASE = 1798336800000L;

  /** 共用同一份 15 报和两设备 22 项隔离标记。公开范围仅测试，不能作为现场进度。 */
  public static List<Mark> script(KafkaProducer<String, String> producer, String input,
                                  List<String> evidence) throws Exception {
    var marks = new ArrayList<Mark>();
    long next = 0;
    // 40 秒只有一台，50 秒重新齐员。110、200、3600 秒只签进度，不补原报。
    for (var row : new int[][]{{0,90,2}, {40,90,1}, {50,90,2}, {75,90,2}, {100,90,2}, {110,0,0},
        {130,78,2}, {150,83,2}, {170,78,2}, {200,0,0}, {3600,0,0}}) {
      var at = BASE + row[0] * 1000L;
      for (int i = 0; i < row[2]; i++) {
        var raw = WorkerPreparationCodec.write(Map.of("deviceId", "D" + (101 + i), "timestamp", at,
            "properties", Map.of("de", (double) row[1], "nde", 18.0)));
        assertEquals(next++, producer.send(new ProducerRecord<>(input, 0, null, raw)).get(15, SECONDS).offset());
        evidence.add("row " + raw);
      }
      for (int i = 101; i <= 102; i++)
        marks.add(new Mark("P" + i, "D" + i, 0, next, at, "test-control", "proof-" + marks.size()));
    }
    assertEquals(15, next);
    evidence.add("marks " + WorkerPreparationCodec.write(marks));
    return List.copyOf(marks);
  }


  @Test void confirmedGroupAlarm(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        run(root, kafka, admin);
      }
    }
  }

  private static Start start(Prepared prepared, SamplingChannel.Storage storage, String topic, int epoch, List<Mark> marks) {
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var origin : prepared.origins()) writers.add(new SamplingChannel.Writer(origin.head(), epoch,
        id("grant-" + writers.size() + "-" + epoch), origin.format(), writers.size(), 0));
    return new Start(prepared.reservation().session(), prepared.receipt(), storage, writers,
        System.currentTimeMillis() + 180000, topic, 15, marks);
  }

  private void run(Path root, SchedulerKafka kafka, Admin admin) throws Exception {
    var input = "temperatures-" + UUID.randomUUID();
    var log = "alarm-" + UUID.randomUUID();
    var topics = admin.createTopics(List.of(new NewTopic(input, 1, (short) 1)
        .configs(Map.of("message.timestamp.type", "LogAppendTime")),
        new NewTopic(log, 10, (short) 1)
            .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
    topics.all().get(30, SECONDS);
    var run = "run-" + UUID.randomUUID();
    var topic = topics.topicId(input).get(15, SECONDS).toString();
    try (var graph = new AlarmGraphFixture(root, KafkaPointReader.sourceIdentity(admin, input), run);
         var producer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
      var request = graph.request;
      evidence.add("packages " + WorkerPreparationCodec.write(request.command().bindings()));
      var storage = new SamplingChannel.Storage("plant", run, request.command().plan().planFingerprint().value(),
          admin.describeCluster().clusterId().get(15, SECONDS), input, 0, 0, log,
          topics.topicId(log).get(15, SECONDS).toString(), 40000, null, 15, 16777216);
      var control = new Control();
      var marks = script(producer, input, evidence);
      long next = marks.get(marks.size() - 1).nextOffset();
      AlarmChannel.Result completed = null;
      for (int pass = 0; pass < 4; pass++) {
        try (var ledger = new PreparationLedger(request.host(), 1)) {
          var runtime = graph.runtime(ledger, control);
          var token = UUID.randomUUID().toString();
          var local = new Local(root, request.host().sdkDigest(), token);
          var channel = new SamplingPump.Local(kafka.settings(), "", name -> fail("禁止外发"));
          var mvc = MockMvcBuilders.standaloneSetup(new PreparationController(ledger, null, local,
              new MockEnvironment(), Optional.empty(), Optional.of(runtime), Optional.of(channel))).build();
          var key = WorkerPreparationCodec.write(new Key(request.host(), request.command()));
          var format = invoke(mvc, token, "format", key, 200);
          assertEquals(request.format(), read(format, CodecRef.class));
          var reserve = WorkerPreparationCodec.write(request);
          var prepared = read(invoke(mvc, token, "reserve", reserve, 200), Prepared.class);
          assertEquals(5, prepared.origins().size());
          assertEquals(prepared, read(invoke(mvc, token, "reserve", reserve, 200), Prepared.class));
          assertEquals(prepared, read(invoke(mvc, token, "origins", key, 200), Prepared.class));
          var start = start(prepared, storage, topic, pass == 1 || pass == 3 ? 2 : 1, marks);
          if (pass == 1) {
            // 未决尝试尚属于原代次，换代不得跳过原批查证。
            control.accepted = start;
            int before = control.registrations;
            denied(mvc, token, start, "ATTEMPT_MISMATCH");
            assertEquals(before, control.registrations);
            continue;
          }
          var body = WorkerPreparationCodec.write(start);
          if (pass == 0) {
            invoke(mvc, null, "advance", body, 403);
            verifyCallback(start, request.fingerprint());
            emptyPoll(kafka, request, start);
            var parent = new Key(request.host(), request.command());
            assertThrows(SecurityException.class, () -> runtime.events().origins(parent));
            assertThrows(SecurityException.class, () -> runtime.events().release(parent));
            control.accepted = start(prepared, storage, "other", 1, marks);
            denied(mvc, token, control.accepted, "ALARM_SOURCE_MISMATCH");
            control.accepted = start(prepared, storage, topic, 1, marks.stream()
                .filter(m -> m.member().equals("P101")).toList());
            denied(mvc, token, control.accepted, "TRUSTED_PROGRESS_REQUIRED");
            var badDevice = new ArrayList<>(marks);
            badDevice.set(0, new Mark("P101", "D102", 0, 2, BASE, "test-control", "wrong-device"));
            control.accepted = start(prepared, storage, topic, 1, badDevice);
            denied(mvc, token, control.accepted, "MARKER_DEVICE_MISMATCH");
            var swapped = new ArrayList<>(start.writers());
            Collections.swap(swapped, 2, 3);
            control.accepted = new Start(start.host(), start.receipt(), storage, swapped,
                start.until(), topic, next, marks);
            denied(mvc, token, control.accepted, "PARTITION_DENIED");
            control.accepted = start;
            control.revoked = true;
            denied(mvc, token, start, "ALARM_CONTROL_REQUIRED");
            control.revoked = false;
            assertEquals(0, control.registrations);
            control.lost = true;
            denied(mvc, token, start, "LOST_AFTER_KAFKA_COMMIT");
            denied(mvc, token, start, "QUERY_ORIGINAL_COMMIT");
            continue;
          }
          var old = control.accepted.writers().get(0).authority();
          control.accepted = start;
          if (pass == 3) assertThrows(SecurityException.class, () -> control.check(start.receipt(), old));
          var current = read(invoke(mvc, token, "advance", body, 200), AlarmChannel.Result.class);
          assertEquals(start.digest(), current.request());
          assertEquals(15, current.nextOffset());
          assertEquals(0, current.late());
          assertEquals(List.of(37L,11L,11L,11L,11L), current.stages().stream().map(SamplingChannel.Stage::next).toList());
          assertEquals(81, control.registrations);
          assertEquals(current, read(invoke(mvc, token, "advance", body, 200), AlarmChannel.Result.class));
          if (completed != null) {
            assertEquals(completed.stages(), current.stages());
            assertEquals(completed.alarms(), current.alarms());
            assertEquals(completed.values(), current.values());
            assertEquals(completed.lanes(), current.lanes());
          }
          completed = current;
          control.revoked = true;
          denied(mvc, token, start, "ALARM_CONTROL_REQUIRED");
          control.revoked = false;
          assertEquals(prepared.receipt(), read(invoke(mvc, token, "release", key, 200), Receipt.class));
        }
      }

      assertNotNull(completed);
      assertTrue(control.queries > 0);
      assertEquals(81, control.registrations);
      assertEquals(2, completed.lanes().size());
      for (var lane : completed.lanes()) {
        assertEquals("P" + lane.device().substring(1), lane.branch());
        assertEquals(15, lane.next());
        assertEquals(BASE + 3600000, lane.progress());
        assertFalse(lane.blocking() || lane.idle());
      }
      var codec = new EventRecordJsonCodec();
      var alarms = completed.alarms().stream().map(codec::decode).toList();
      assertEquals(List.of(BASE + 110000, BASE + 200000),
          alarms.stream().map(e -> e.eventTime().instant().toEpochMilli()).toList());
      assertEquals(List.of(new PublicValue.TextValue("TRIGGERED"), new PublicValue.TextValue("RECOVERED")),
          alarms.stream().map(e -> e.payload().values().get("transition")).toList());
      assertEquals(1, alarms.stream().map(e -> e.payload().values().get("episodeId")).distinct().count());
      assertEquals(1, completed.values().size());
      var counts = codec.decode(completed.values().get(0)).payload().values();
      assertEquals(new PublicValue.Int64Value(1), counts.get("triggers"));
      assertEquals(new PublicValue.Int64Value(1), counts.get("recoveries"));
      assertEquals(new PublicValue.Int64Value(2), counts.get("transitions"));
      assertEquals(PublicValue.NullValue.INSTANCE, counts.get("groups"));
      assertEquals(new PublicValue.TextValue("MISSING_OBJECT"), counts.get("groupsStatus"));
      evidence.add("result " + WorkerPreparationCodec.write(completed));
      readback(kafka, storage, completed, root, request, control);
      Files.createDirectories(output);
      Files.write(output.resolve("alarm.txt"), evidence, UTF_8);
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
      http.createContext("/internal/control/runtime/alarm", exchange -> {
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
      client.alarm(start);
      assertEquals("RUNTIME_CONTROL_REPLY_MISMATCH", assertThrows(IllegalStateException.class,
          () -> client.alarm(start)).getMessage());
      assertEquals("FENCED_WRITER", assertThrows(SecurityException.class, () -> client.alarm(start)).getMessage());
      assertEquals(3, calls.get());
    } finally {
      http.stop(0);
    }
  }

  /** 在物理尾端等待尚不存在的下一条。核权回调终止轮询时不能有任何位置或时间推进。 */
  private static void emptyPoll(SchedulerKafka kafka, Reserve request, Start start) {
    var s = start.storage();
    var tail = new SamplingChannel.Storage(s.spaceId(), s.runId(), s.planFingerprint(), s.clusterId(), s.sourceTopic(),
        0, start.nextOffset(), s.journalTopic(), s.journalId(), s.validMillis(), null, 1, s.reserveBytes());
    var future = new Start(start.host(), start.receipt(), tail, start.writers(), start.until(), start.sourceTopicId(),
        16, List.of(new Mark("P101", "D101", 0, 16, BASE, "test-control", "wait-one"),
            new Mark("P102", "D102", 0, 16, BASE, "test-control", "wait-two")));
    var checks = new AtomicInteger();
    try (var ingress = new AlarmIngress(kafka.settings(), request.assets(), start.writers().get(0).origin().partition(),
        future, id("hourly"), () -> {
          if (checks.incrementAndGet() == 6) throw new SecurityException("FENCED_WRITER");
        })) {
      var before = ingress.lanes();
      assertEquals("FENCED_WRITER", assertThrows(SecurityException.class, () -> ingress.take(1)).getMessage());
      assertEquals(15, ingress.next());
      assertEquals(before, ingress.lanes());
      assertTrue(before.stream().allMatch(l -> l.progress() == null && l.firstReceivedAt() == null));
      assertFalse(ingress.complete());
    }
  }

  private void readback(SchedulerKafka kafka, SamplingChannel.Storage storage, AlarmChannel.Result completed,
                        Path root, Reserve request, Control control) throws Exception {
    var events = new EventRecordJsonCodec();
    for (int i = 0; i < AlarmPlan.IDS.size(); i++) {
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
            assertEquals(request.ref().groupId(), calculation.key().value());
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
            var event = events.decode(original);
            assertTrue(event.trace().isEmpty());
            outputs.add(original);
            evidence.add("payload " + original);
            if (i == 2) {
              var proof = control.confirmed.get(CODEC.reference(frame));
              var destination = completed.stages().get(3).head().partition();
              var wrong = completed.stages().get(4).head().partition();
              assertThrows(SecurityException.class, () -> AlarmChannel.mapping(request, wrong, frame, proof, 0, payload));
              assertThrows(SecurityException.class, () -> AlarmChannel.mapping(request, destination, frame, proof, 0,
                  (original + " ").getBytes(UTF_8)));
              var verified = AlarmChannel.mapping(request, destination, frame, proof, 0, payload);
              assertEquals(Map.of("sourceNodeId", id("sustained-alarm"), "sourcePortId", id("out")), verified.trace());
            }
            if (i == 3) assertEquals(PublicValue.NullValue.INSTANCE, event.payload().values().get("objectId"));
          }
        }
      }
      assertEquals(List.of(15, 15, 2, 2, 0).get(i), outputs.size());
      if (i == 2) assertEquals(completed.alarms(), outputs);
      if (i == 0) {
        var missing = events.decode(outputs.get(2));
        assertEquals(BASE + 40000, missing.eventTime().instant().toEpochMilli());
        assertEquals(new PublicValue.BooleanValue(false), missing.payload().values().get("membersComplete"));
        assertEquals(PublicValue.NullValue.INSTANCE, missing.payload().values().get("meanTemperature"));
      }
      System.out.printf("alarm-readback %s frames=%d handoffs=%d%n", AlarmPlan.IDS.get(i), frames.size(), outputs.size());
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
    System.out.println("alarm-rejected " + code);
  }
}
