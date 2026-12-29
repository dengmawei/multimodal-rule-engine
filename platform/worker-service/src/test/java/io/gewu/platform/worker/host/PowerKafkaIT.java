package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 单节点独占回环 Kafka。授权和控制意向库为替身，输入、两阶段日志、归档及恢复均走生产路径。 */
class PowerKafkaIT {
  private static final long BASE = 1798336800000L;
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();

  private static final class Control implements RuntimeAccess.Control {
    final Map<Partition, Attempt> latest = new HashMap<>();
    final Map<Boundary, Attempt> originals = new HashMap<>();
    final List<RuntimeCommit> frames = new ArrayList<>();
    Start accepted;
    boolean revoked;
    boolean lease;
    boolean lose;
    Boundary unknown;
    int settlements;

    @Override public void power(Start start) {
      if (revoked || !start.equals(accepted)) throw new SecurityException("POWER_CONTROL_REQUIRED");
    }

    @Override public void check(Receipt receipt, Authority owner) {
      if (revoked || accepted == null || !accepted.receipt().equals(receipt) || accepted.writers().stream().noneMatch(w ->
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
      var candidate = CODEC.reference(frame);
      var attempt = new Attempt(owner.head(), candidate, Map.of("input", owner.head().commitSeq()),
          Map.of("input", frame.inputs().get(0).nextPosition()), Outcome.UNKNOWN);
      assertNull(originals.put(candidate, attempt));
      latest.put(candidate.partition(), attempt);
      frames.add(frame);
    }

    @Override public void settle(Receipt receipt, Authority owner, Lookup proof) {
      check(receipt, owner);
      var attempt = originals.get(proof.requested());
      assertEquals(Outcome.UNKNOWN, attempt.outcome());
      assertEquals(Outcome.COMMITTED, proof.outcome());
      settlements++;
      if (lose && proof.requested().partition().stageId().equals(PowerPlan.INTEGRAL)
          && proof.requested().commitSeq() == 25) {
        lose = false;
        unknown = proof.requested();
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
      return Optional.ofNullable(originals.get(candidate));
    }

    @Override public void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings) {
      if (accepted.delivery() == null) fail("审计计划没有目标写权");
      check(receipt, owner);
      if (!lease || !accepted.digest().equals(bindings) || epoch != 1
          || !owner.head().partition().stageId().equals(PowerPlan.INTEGRAL))
        throw new SecurityException("DELIVERY_LEASE_DENIED");
    }
  }

  @Test void persistentMinuteAndUnknownOriginal(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        exercise(root, kafka, admin, false, null);
        exercise(root, kafka, admin, true, null);
      }
    }
  }

  void exercise(Path root, SchedulerKafka kafka, Admin admin, boolean sparse, PowerHttpIT.Peer peer) throws Exception {
    var topic = "power-input-" + UUID.randomUUID();
    var journal = "power-log-" + UUID.randomUUID();
    var created = admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)
        .configs(Map.of("message.timestamp.type", "LogAppendTime")), new NewTopic(journal, 4, (short) 1)
        .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
    created.all().get(30, SECONDS);
    var control = new Control();
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, 524288, 128, 262144, 64);
    try (var fixture = new PowerGraphFixture(root, false, PowerSource.Evidence.MEASURED_GOOD,
             KafkaPointReader.sourceIdentity(admin, topic), control, capacity, peer == null ? null : peer.target);
         var producer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer())) {
      var request = fixture.request;
      var session = fixture.runtime.events();
      var prepared = session.reserve(request);
      var writers = new ArrayList<SamplingChannel.Writer>();
      for (var origin : prepared.origins()) writers.add(new SamplingChannel.Writer(origin.head(), 1,
          id("permit-" + writers.size()), origin.format(), writers.size(), peer != null && writers.size() == 1 ? 1 : 0));
      var input = Path.of("../build-support/local-integration/pump-samples/v2/two-minutes.json");
      long next = 0;
      ProducerRecord<String, String> held = null;
      for (var row : new JsonMapper().readTree(Files.readString(input)).get("actions")) {
        if (!row.has("sample")) continue;
        long seconds = row.get("sample").longValue();
        if (sparse && seconds % 60 != 0) continue;
        var device = row.at("/local/0").stringValue().equals("D1") ? "D101" : "D102";
        var fields = row.get("fields");
        var raw = """
            {"deviceId":"%s","timestamp":%d,"properties":{"inlet":%s,"outlet":%s,"temp":%d,"power":%d}}
            """.formatted(device, BASE + seconds * 1000, fields.get("inlet").stringValue(),
                fields.get("outlet").stringValue(), fields.get("temperature").intValue(), fields.get("power").intValue());
        var record = new ProducerRecord<>(topic, 0, device, raw);
        if (sparse && next == 5) held = record;
        else assertEquals(next, producer.send(record).get(15, SECONDS).offset());
        next++;
      }
      assertEquals(sparse ? 6 : 50, next);
      var route = new Route("plant", "op-run", request.command().plan().planFingerprint().value(),
          request.ref().contentDigest().value(), admin.describeCluster().clusterId().get(15, SECONDS),
          topic, created.topicId(topic).get(15, SECONDS).toString(), 0, 0, next, journal,
          created.topicId(journal).get(15, SECONDS).toString(), 15000, 64, 16777216);
      var marks = new ArrayList<Mark>();
      long countRecords = next;
      if (!sparse) assertThrows(IllegalArgumentException.class, () -> new Route(route.spaceId(),
          route.operationId(), route.planFingerprint(), route.snapshotDigest(), route.clusterId(), route.sourceTopic(),
          route.sourceTopicId(), 0, 0, countRecords, route.journalTopic(), route.journalId(), 15000, 49, 16777216));
      for (int minute : List.of(1, 2)) for (int pump : List.of(1, 2))
        marks.add(new Mark("P10" + pump, "D10" + pump, 0, minute == 2 ? next : sparse ? 2 : 24,
            BASE + minute * 60000, "issuer-" + pump, "proof-" + minute + "-" + pump));
      var destination = peer == null ? null : peer.delivery();
      var start = new Start(request.host(), prepared.receipt(), "start-power", route, writers, marks,
          System.currentTimeMillis() + 180000, destination);
      var noTarget = new SamplingPump.Local(kafka.settings(), "", ignored -> { throw new AssertionError(); });
      var local = peer == null ? noTarget : peer.local(kafka.settings());
      assertThrows(SecurityException.class, () -> session.power(start, local, true));
      assertTrue(control.frames.isEmpty());
      control.accepted = start;
      if (peer != null) {
        assertThrows(SecurityException.class, () -> session.power(start, noTarget, true));
        assertThrows(SecurityException.class, () -> session.power(start, local, true));
        assertTrue(control.frames.isEmpty());
        control.lease = true;
        peer.rejectMismatch(session, start, request, kafka.settings());
      } else {
        var injected = new ArrayList<>(writers);
        var integral = writers.get(1);
        injected.set(1, new SamplingChannel.Writer(integral.origin(), integral.epoch(), integral.permit(),
            integral.format(), 1, 1));
        var target = new ExecutionPlan.HttpReceipt(id("energy"), new Revision("7"), request.fingerprint());
        var extra = new Delivery("graph", "1", target, request.fingerprint());
        assertThrows(SecurityException.class, () -> new Start(start.host(), start.receipt(), start.requestId(),
            route, injected, marks, start.until(), extra).requireSource(request.command(), request.assets()));
      }
      var wrong = new ArrayList<>(marks);
      wrong.set(0, new Mark("P101", "D102", 0, marks.get(0).nextOffset(), BASE + 60000, "issuer-2", "wrong"));
      assertThrows(SecurityException.class, () -> new Start(start.host(), start.receipt(), start.requestId(),
          route, writers, wrong, start.until(), destination).requireSource(request.command(), request.assets()));
      assertThrows(IllegalArgumentException.class, () -> new Start(start.host(), start.receipt(), start.requestId(),
          route, writers, List.of(marks.get(0), marks.get(0)), start.until(), destination));
      assertThrows(SecurityException.class, () -> new Start(start.host(), start.receipt(), start.requestId(),
          route, writers, marks.subList(0, 3), start.until(), destination).requireSource(request.command(), request.assets()));
      assertThrows(IllegalStateException.class, () -> session.power(start, local, false));
      if (!sparse) {
        control.lose = true;
        assertEquals("LOST_AFTER_KAFKA_COMMIT", assertThrows(IllegalStateException.class,
            () -> session.power(start, local, true)).getMessage());
        assertEquals(Outcome.UNKNOWN, control.originals.get(control.unknown).outcome());
        assertEquals("QUERY_ORIGINAL_COMMIT", assertThrows(IllegalStateException.class,
            () -> session.power(start, local, false)).getMessage());
        assertEquals(50, control.frames.size());
        assertEquals(50, control.settlements);
      } else {
        // 授权位置已经签出，但末报尚未追加。整段不可读时拒绝，不允许抢先登记前五报。
        assertEquals("POWER_SOURCE_RANGE_UNAVAILABLE", assertThrows(IllegalStateException.class,
            () -> session.power(start, local, true)).getMessage());
        assertTrue(control.frames.isEmpty());
        assertEquals(0, control.settlements);
        assertEquals(5, producer.send(Objects.requireNonNull(held)).get(15, SECONDS).offset());
      }

      var result = session.power(start, local, true);
      if (peer != null) {
        control.lease = false;
        assertThrows(SecurityException.class, () -> session.power(start, local, true));
        assertThrows(SecurityException.class, () -> session.power(start, local, false));
        control.lease = true;
        result = peer.verify(session, start, local, result, sparse);
      } else {
        assertTrue(result.settlements().isEmpty());
        assertTrue(control.frames.stream().flatMap(f -> f.calculations().stream()).flatMap(c -> c.results().stream())
            .allMatch(r -> r.targets().isEmpty()));
      }
      if (!sparse) assertEquals(Outcome.COMMITTED, control.originals.get(control.unknown).outcome());
      assertEquals(next, result.nextOffset());
      assertEquals(2, result.stages().size());
      assertEquals(2, result.lanes().size());
      for (var lane : result.lanes()) assertEquals(BASE + 120000L, lane.progress());
      for (var stage : result.stages()) assertEquals(next + 4, stage.head().commitSeq());
      assertEquals(2 * (next + 4), control.frames.size());
      assertEquals(4, result.values().size());
      var identities = new HashSet<String>();
      for (var value : result.values()) {
        var event = new EventRecordJsonCodec().decode(value);
        var fields = event.payload().values();
        long end = event.eventTime().instant().toEpochMilli() - BASE;
        assertTrue(identities.add(((TextValue) event.entityKey()).value() + "/" + end));
        assertEquals(new DecimalValue(new BigDecimal(sparse ? "0.250000" : "1.000000")), fields.get("confirmed"));
        assertEquals(new Int64Value(sparse ? 45000 : 0), fields.get("missingMillis"));
        assertEquals(BASE + end - (sparse ? 60000 : 5000),
            ((TimestampValue) fields.get("sampleTime")).instant().toEpochMilli());
        assertEquals(new Int64Value(sparse ? 15000 : 60000), fields.get("coveredMillis"));
        assertEquals(Set.of(sparse ? "UNKNOWN" : "GOOD"), event.quality().flags());
        if (sparse) {
          assertEquals(NullValue.INSTANCE, fields.get("full"));
          assertEquals(new TextValue("EXPIRED"), fields.get("reason"));
        } else assertEquals(fields.get("confirmed"), fields.get("full"));
      }
      assertEquals(Set.of("P101/60000", "P102/60000", "P101/120000", "P102/120000"), identities);
      var count = control.settlements;
      assertEquals(result, session.power(start, local, false));
      assertEquals(result, session.power(start, local, true));
      assertEquals(count, control.settlements);
      assertEquals(2 * (next + 4), control.originals.size());
      if (!sparse || peer != null) {
        // 仅为后续独立控制回归传递本轮原件，不携带传输凭据、配置目录或本机地址。
        var prefix = peer == null ? "target/power-kafka-" : sparse ? "target/power-http-sparse-" : "target/power-http-";
        Files.write(Path.of(prefix + "request.json"), EventStateCodec.bytes(request));
        Files.write(Path.of(prefix + "origins.json"), EventStateCodec.bytes(prepared));
        Files.write(Path.of(prefix + "start.json"), EventStateCodec.bytes(start));
        Files.write(Path.of(prefix + "result.json"), EventStateCodec.bytes(result));
        if (peer != null) Files.write(Path.of(prefix + "committed.json"), EventStateCodec.bytes(
            control.originals.values().stream().filter(a -> a.outcome() == Outcome.COMMITTED)
                .map(Attempt::candidate).toList()));
      }
      control.revoked = true;
      assertThrows(SecurityException.class, () -> session.power(start, local, false));
      assertThrows(SecurityException.class, () -> session.power(start, local, true));
      control.revoked = false;
      var terminal = control.frames.get(control.frames.size() - 1);
      var fileName = terminal.stateDigest().value().substring(7);
      try (var files = Files.walk(root)) {
        var path = files.filter(file -> file.getFileName().toString().equals(fileName)).findFirst().orElseThrow();
        Files.write(path, new byte[]{1});
      }
      assertEquals("ARCHIVE_CONTENT_INVALID", assertThrows(IllegalStateException.class,
          () -> session.power(start, local, false)).getMessage());
      assertEquals(count, control.settlements);
    }
  }
}
