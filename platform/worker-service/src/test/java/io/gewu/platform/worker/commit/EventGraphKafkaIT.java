package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.EventChannel.*;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.api.PreparationController;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import io.gewu.platform.worker.host.*;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import io.gewu.platform.worker.ingress.EventIngress.Taken;
import java.nio.file.*;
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
import tools.jackson.core.JacksonException;

/** 真实回环 Kafka、精确包和独立日志回读。控制权限与已签发截止为测试边界。 */
class EventGraphKafkaIT {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final Identity INPUT = id("input");
  private final Path output = Path.of("target/event-proof");
  private final List<String> evidence = new ArrayList<>();

  private final class Control implements RuntimeAccess.Control {
    private final Map<Partition, Attempt> latest = new HashMap<>();
    private final Map<Boundary, Attempt> originals = new HashMap<>();
    private Start accepted;
    private boolean lost;
    private boolean revoked;
    private boolean missing;
    private int registrations;
    private int queries;
    private int admissions;

    @Override public void event(Start start) {
      if (revoked || !accepted.equals(start)) throw new SecurityException("EVENT_CONTROL_REQUIRED");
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
      if (lost && proof.requested().partition().stageId().equals(id("window"))
          && proof.requested().commitSeq() == 4) {
        lost = false;
        evidence.add("lost " + WorkerPreparationCodec.write(attempt));
        throw new IllegalStateException("LOST_AFTER_KAFKA_COMMIT");
      }
      var resolved = new Attempt(attempt.before(), attempt.candidate(), attempt.beforePositions(),
          attempt.afterPositions(), proof.outcome());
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
      if (missing) return Optional.empty();
      return Optional.ofNullable(originals.get(candidate));
    }

    @Override public void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings) {
      fail("审计端不得触发外发");
    }
  }

  /** 与正式入口一样使用固定会话头和 WorkerPreparationCodec，不在测试日志打印请求或令牌。 */
  private static MvcResult invoke(MockMvc mvc, String token, String path, String raw, int expected) throws Exception {
    var call = post("/internal/worker/event/" + path).contentType("application/json").content(raw.getBytes(UTF_8));
    if (token != null) call.header("X-Gewu-Worker-Control-Authorization", "Bearer " + token);
    var result = mvc.perform(call).andReturn();
    assertEquals(expected, result.getResponse().getStatus());
    if (expected == 400) assertEquals(Map.of("code", "WORKER_REQUEST_INVALID"),
        WorkerPreparationCodec.read(result.getResponse().getContentAsByteArray(), Map.class));
    return result;
  }

  @Test void httpDualPointContract(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        for (boolean complete : List.of(false, true)) httpCase(root, kafka, admin, complete);
      }
    }
  }

  private static CreateTopicsResult createTopics(Admin admin, String input, String log) throws Exception {
    var topics = admin.createTopics(List.of(new NewTopic(input, 1, (short) 1)
        .configs(Map.of("message.timestamp.type", "LogAppendTime")),
        new NewTopic(log, 6, (short) 1)
            .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
    topics.all().get(30, SECONDS);
    return topics;
  }

  private void httpCase(Path root, SchedulerKafka kafka, Admin admin, boolean complete) throws Exception {
    String input = "source-" + UUID.randomUUID(), log = "journal-" + UUID.randomUUID();
    var topics = createTopics(admin, input, log);
    String run = "run-" + UUID.randomUUID();
    try (var graph = new EventGraphFixture(root, KafkaPointReader.sourceIdentity(admin, input), run, true);
         var ledger = new PreparationLedger(graph.request.host(), 1);
         var producer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
      var control = new Control();
      var runtime = graph.runtime(ledger, control);
      var token = UUID.randomUUID().toString();
      var local = new Local(root, graph.request.host().sdkDigest(), token);
      var channel = new SamplingPump.Local(kafka.settings(), "", name -> fail("禁止外发"));
      var mvc = MockMvcBuilders.standaloneSetup(new PreparationController(ledger, null, local,
          new MockEnvironment(), Optional.empty(), Optional.of(runtime), Optional.of(channel))).build();
      var response = invoke(mvc, token, "reserve", WorkerPreparationCodec.write(graph.request), 200);
      var prepared = WorkerPreparationCodec.read(response.getResponse().getContentAsByteArray(), Prepared.class);
      assertEquals(3, prepared.origins().size());
      var storage = new SamplingChannel.Storage("plant", run, graph.request.command().plan().planFingerprint().value(),
          admin.describeCluster().clusterId().get(15, SECONDS), input, 0, 0, log,
          topics.topicId(log).get(15, SECONDS).toString(), 15000, null, 4, 16777216);

      // 先获前三条 Kafka 追加确认，再按成员签发同窗截止。两组只改变整报是否携带非驱动端。
      var rows = new int[][]{{1, 0, 10}, {2, 0, 40}, {1, 9000, 30}, {1, 5000, 20}};
      var marks = new ArrayList<Mark>();
      for (int i = 0; i < rows.length; i++) {
        if (i == 3) {
          long issued = System.currentTimeMillis();
          for (var member : graph.request.assets().members()) marks.add(new Mark(member.value(), i, 10000,
              issued, "cutoff-" + member.value()));
        }
        var row = rows[i];
        var values = new LinkedHashMap<String, Double>();
        values.put("de", (double) row[2]);
        if (complete) values.put("nde", 18.0);
        var raw = WorkerPreparationCodec.write(Map.of("deviceId", "D" + row[0], "timestamp", row[1], "properties", values));
        assertEquals(i, producer.send(new ProducerRecord<>(input, 0, null, raw)).get(15, SECONDS).offset());
      }
      var start = start(prepared, storage, topics.topicId(input).get(15, SECONDS).toString(), 1, marks);
      control.accepted = start;
      var body = WorkerPreparationCodec.write(start);
      assertTrue(start.equals(WorkerPreparationCodec.read(body.getBytes(UTF_8), Start.class)));
      invoke(mvc, null, "advance", body, 403);
      var malformed = invoke(mvc, token, "advance", "{", 400);
      assertInstanceOf(JacksonException.class, malformed.getResolvedException());
      var invalid = invoke(mvc, token, "advance", body.replace("\"nextOffset\":4", "\"nextOffset\":0"), 400);
      var cause = invalid.getResolvedException();
      assertInstanceOf(JacksonException.class, cause);
      assertInstanceOf(IllegalArgumentException.class, cause.getCause());
      assertEquals("INVALID_EVENT_CHANNEL", cause.getCause().getMessage());
      assertEquals(0, control.admissions);

      var executed = invoke(mvc, token, "advance", body, complete ? 200 : 400);
      assertTrue(control.admissions > 0);
      if (!complete) {
        var error = assertInstanceOf(WireException.class, executed.getResolvedException());
        assertEquals("/properties/nde", error.diagnostic().location().jsonPointer());
        assertEquals(DataStreamJsonCodec.class.getName(), error.getStackTrace()[0].getClassName());
        assertEquals("parse", error.getStackTrace()[0].getMethodName());
        assertEquals(0, control.registrations);
        assertTrue(control.latest.isEmpty());
        for (var writer : start.writers()) {
          var binding = new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
              new TopicPartition(log, writer.index() * 2));
          try (var reader = new KafkaBatchLog(kafka.settings(), binding)) {
            reader.readCommitted(bytes -> fail("整报解析失败不得产生任何计算帧"));
          }
        }
        System.out.println("event-http missing-nde status=400 admitted=true pointer=/properties/nde registered=0");
        return;
      }
      var result = WorkerPreparationCodec.read(executed.getResponse().getContentAsByteArray(), EventChannel.Result.class);
      assertEquals(start.digest(), result.request());
      assertEquals(4, result.nextOffset());
      assertEquals(1, result.late());
      assertEquals(List.of(6L, 6L, 2L), result.stages().stream().map(SamplingChannel.Stage::next).toList());
      assertEquals(14, control.registrations);
      assertEquals(1, result.values().size());
      var value = new EventRecordJsonCodec().decode(result.values().get(0));
      assertEquals(26, ((PublicValue.DecimalValue) value.payload().values().get("mean")).value().intValueExact());
      System.out.println("event-http dual-point status=200 admitted=true next=4 registered=14 stages=6/6/2 late=1 mean=26");
    }
  }

  @Test void nativeJournalAndTakeover(@TempDir Path root) throws Exception {
    Files.createDirectories(output);
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        run(kafka, admin, root, false);
        run(kafka, admin, root, true);
      }
    } finally {
      Files.write(output.resolve("events.txt"), evidence, UTF_8);
    }
  }

  private Start start(Prepared prepared, SamplingChannel.Storage storage, String topicId, long epoch,
                      List<Mark> marks) {
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var origin : prepared.origins()) writers.add(new SamplingChannel.Writer(origin.head(), epoch,
        id("grant-" + writers.size() + "-" + epoch), origin.format(), writers.size(), 0));
    return new Start(prepared.reservation().session(), prepared.receipt(), storage, writers,
        System.currentTimeMillis() + 120000, topicId, 4, marks);
  }

  private void run(SchedulerKafka kafka, Admin admin, Path root, boolean delayed) throws Exception {
    String input = "source-" + UUID.randomUUID(), log = "journal-" + UUID.randomUUID();
    String run = delayed ? "late" : "timely";
    var topics = createTopics(admin, input, log);
    var topicId = topics.topicId(input).get(15, SECONDS).toString();
    var control = new Control();
    try (var graph = new EventGraphFixture(root, KafkaPointReader.sourceIdentity(admin, input), run)) {
      var request = graph.request;
      evidence.add(run + " packages=" + WorkerPreparationCodec.write(request.command().bindings()));
      var settings = new SamplingPump.Local(kafka.settings(), "", name -> fail("不得访问外发凭据"));
      var storage = new SamplingChannel.Storage("plant", run, request.command().plan().planFingerprint().value(),
          admin.describeCluster().clusterId().get(15, SECONDS), input, 0, 0, log,
          topics.topicId(log).get(15, SECONDS).toString(), 15000, null, 4, 16777216);

      try (var producer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
        var rows = new int[][]{{1, 0, 10}, {2, 0, 40}, {1, 5000, 20}, {1, 9000, 30}};
        for (int i : delayed ? List.of(0, 1, 3, 2) : List.of(0, 1, 2, 3)) {
          var row = rows[i];
          var body = """
              {"deviceId":"D%d","timestamp":%d,"properties":{"de":%d}}
              """.formatted(row[0], row[1], row[2]);
          var record = producer.send(new ProducerRecord<>(input, 0, "key", body)).get(15, SECONDS);
          evidence.add(run + " source " + record.offset() + " " + record.timestamp() + " " + body.strip());
        }
      }

      var key = new EventChannel.Key(request.host(), request.command());
      EventChannel.Result result = null;
      List<Mark> marks = null;
      int count = 0;
      for (int pass = delayed ? 0 : 1; pass <= 2; pass++) {
        if (delayed && pass == 1) {
          try (var ledger = new PreparationLedger(request.host(), 1)) {
            var session = graph.prepare(ledger, control);
            session.reserve(request);
            control.missing = true;
            assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(IllegalStateException.class,
                () -> session.advance(control.accepted, settings)).getMessage());
            control.missing = false;
            assertEquals(8, control.registrations);
            evidence.add(run + " missingOriginal=QUERY_ORIGINAL_COMMIT registered=8");
          }
        }
        try (var ledger = new PreparationLedger(request.host(), 1)) {
          var session = graph.prepare(ledger, control);
          var prepared = session.reserve(request);
          if (marks == null) {
            long cutoff = System.currentTimeMillis() + 2500;
            int position = delayed ? 3 : 4;
            marks = List.of(new Mark("P101", position, 10000, cutoff, "close-one"),
                new Mark("P102", position, 10000, cutoff, "close-two"));
          }
          var start = start(prepared, storage, topicId, Math.max(pass, 1), marks);
          if (pass == 2) {
            var old = control.accepted.writers().get(0).authority();
            control.accepted = start;
            assertThrows(SecurityException.class, () -> control.check(start.receipt(), old));
          }
          var swapped = new ArrayList<>(start.writers());
          Collections.swap(swapped, 0, 1);
          var wrong = new Start(start.host(), start.receipt(), storage, swapped, start.until(), topicId, 4, marks);
          control.accepted = wrong;
          assertEquals("PARTITION_DENIED", assertThrows(SecurityException.class,
              () -> session.advance(wrong, settings)).getMessage());
          control.accepted = start;
          control.revoked = true;
          assertThrows(SecurityException.class, () -> session.advance(start, settings));
          control.revoked = false;
          if (pass == 0) {
            control.lost = true;
            assertEquals("LOST_AFTER_KAFKA_COMMIT", assertThrows(IllegalStateException.class,
                () -> session.advance(start, settings)).getMessage());
            assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(IllegalStateException.class,
                () -> session.advance(start, settings)).getMessage());
            assertEquals(8, control.registrations);
            continue;
          }
          var current = session.advance(start, settings);
          assertEquals(start.digest(), current.request());
          assertEquals(4, current.nextOffset());
          assertEquals(List.of(6L, 6L, 2L), current.stages().stream().map(SamplingChannel.Stage::next).toList());
          assertEquals(delayed ? 1 : 0, current.late());
          assertEquals(2, current.lanes().size());
          assertTrue(current.lanes().stream().allMatch(l -> l.next() == 4 && l.firstReceivedAt() != null
              && l.progress() == null && !l.idle()));
          assertEquals(1, current.values().size());
          var event = new EventRecordJsonCodec().decode(current.values().get(0));
          assertEquals(new PublicValue.TextValue("G1"), event.entityKey());
          assertEquals(10000, event.eventTime().instant().toEpochMilli());
          assertEquals(delayed ? 26 : 28, ((PublicValue.DecimalValue)
              event.payload().values().get("mean")).value().intValueExact());
          assertEquals(14, control.registrations);
          if (pass == 1) {
            if (delayed) assertTrue(control.queries >= 2);
            result = current;
            count = control.registrations;
          } else {
            assertEquals(result.stages(), current.stages());
            assertEquals(result.values(), current.values());
            assertEquals(result.lanes(), current.lanes());
            assertEquals(count, control.registrations);
            assertTrue(control.queries >= 3);
          }
          assertEquals(current, session.advance(start, settings));
          control.revoked = true;
          assertThrows(SecurityException.class, () -> session.advance(start, settings));
          control.revoked = false;
          evidence.add(run + " pass=" + pass + " registered=" + control.registrations + " queries=" + control.queries
              + " late=" + current.late() + " lanes=" + WorkerPreparationCodec.write(current.lanes()));
          session.release(key);
        }
      }

      for (int i = 0; i < 3; i++) {
        var binding = new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
            new TopicPartition(log, 2 * i));
        var stage = result.stages().get(i);
        var frames = new ArrayList<RuntimeCommit>();
        try (var reader = new KafkaBatchLog(kafka.settings(), binding)) {
          reader.readCommitted(bytes -> {
            var frame = CODEC.read(new String(bytes, UTF_8), RuntimeCommit.class);
            assertArrayEquals(bytes, CODEC.write(frame).getBytes(UTF_8));
            assertEquals(frames.size(), frame.inputs().get(0).position());
            assertEquals(frames.size() + 1L, frame.commitSeq());
            if (!frames.isEmpty()) assertEquals(CODEC.reference(frames.get(frames.size() - 1)), frame.predecessor());
            frames.add(frame);
            evidence.add(run + " frame=" + CODEC.write(frame));
          });
        }
        assertEquals(stage.next(), frames.size());
        var last = frames.get(frames.size() - 1);
        assertEquals(stage.evidence().frame(), CODEC.write(last));
        assertEquals(stage.head(), CODEC.reference(last));
        try (var paths = Files.list(root)) {
          var file = last.stateDigest().value().substring(7);
          var folder = paths.filter(d -> Files.isRegularFile(d.resolve(file))).findFirst().orElseThrow();
          var archive = new RuntimeArchive(folder, WorkerPreparationCodec.MAX_BYTES);
          for (var frame : frames) {
            evidence.add(run + " state=" + new String(archive.read(frame.stateDigest()), UTF_8));
            if (i > 0) evidence.add(run + " transfer=" + new String(
                archive.read(frame.inputs().get(0).inputDigest()), UTF_8));
            for (var handoff : frame.handoffs())
              evidence.add(run + " payload=" + new String(archive.read(handoff.payloadDigest()), UTF_8));
          }
        }
        if (i == 0) {
          try (var paths = Files.list(root)) {
            var file = last.inputs().get(0).inputDigest().value().substring(7);
            var folder = paths.filter(d -> Files.isRegularFile(d.resolve(file))).findFirst().orElseThrow();
            var archive = new RuntimeArchive(folder, WorkerPreparationCodec.MAX_BYTES);
            long data = 0;
            int deadlines = 0;
            for (var frame : frames) {
              var bytes = archive.read(frame.inputs().get(0).inputDigest());
              var taken = WorkerPreparationCodec.read(bytes, Taken.class);
              evidence.add(run + " input=" + new String(bytes, UTF_8));
              if (taken.proof() == null) {
                assertEquals(data++, taken.frame().reading().report().position().position());
                assertNotNull(frame.calculations().get(0).sampleGroupId());
              } else {
                assertEquals(marks.get(deadlines++), taken.proof());
                assertEquals(data, taken.proof().nextOffset());
                assertTrue(taken.frame().recordedAtMillis() >= taken.proof().plannedMillis());
                assertEquals(taken.proof().proofId(), frame.calculations().get(0).triggerId().value());
                assertNull(frame.calculations().get(0).sampleGroupId());
              }
            }
            assertEquals(2, deadlines);
            assertEquals(4, data);
          }
        }
        if (i == 1) assertEquals(2, last.pendingActions().size());
        if (i == 2) {
          assertTrue(frames.get(0).calculations().stream().allMatch(c -> c.results().isEmpty()));
          assertEquals(1, last.calculations().get(0).results().size());
        }
      }
      evidence.add(run + " value=" + result.values().get(0));
    }
  }
}
