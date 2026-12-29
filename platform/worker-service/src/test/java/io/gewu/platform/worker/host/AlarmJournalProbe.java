package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 与控制探针分模块显式运行。回执和进度均由隔离夹具提供，不向正式会话申请运行。 */
class AlarmJournalProbe {
  private static Path output(String name) {
    var sample = UUID.fromString(System.getProperty("alarm.sample"));
    return Path.of("target", "alarm-journal-" + sample + "-" + name + ".json");
  }

  private static void save(AlarmJournalExport.Sample sample) throws Exception {
    var bytes = WorkerPreparationCodec.write(sample).getBytes(UTF_8);
    assertTrue(bytes.length <= WorkerPreparationCodec.MAX_BYTES);
    Files.write(output(sample.mode()), bytes, StandardOpenOption.CREATE_NEW);
  }

  @Test void originalReopensKeepTheirRealEpochsAndAddresses(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      for (var mode : List.of("local", "external")) {
        var dir = Files.createDirectory(root.resolve(mode));
        var samples = new ArrayList<AlarmJournalExport.Sample>();
        new AlarmOutboxIT().exercise(kafka, dir, new OriginalPumpReports(mode, dir), samples::add);
        assertEquals(1, samples.size());
        assertNull(samples.get(0).issued());
        save(samples.get(0));
      }
    }
  }

  @Test void oneFixedLeaseFromBeforeTheFirstFrame(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        var input = "temperatures-" + UUID.randomUUID();
        var log = "alarm-" + UUID.randomUUID();
        var topics = admin.createTopics(List.of(new NewTopic(input, 1, (short) 1)
            .configs(Map.of("message.timestamp.type", "LogAppendTime")),
            new NewTopic(log, 10, (short) 1)
                .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
        topics.all().get(30, SECONDS);
        var cluster = admin.describeCluster().clusterId().get(15, SECONDS);
        var topic = topics.topicId(input).get(15, SECONDS).toString();
        var journal = topics.topicId(log).get(15, SECONDS);
        var run = "run-" + UUID.randomUUID();
        var target = new ExecutionPlan.HttpReceipt(id("alarm-loopback"), new Revision("1"),
            EventStateCodec.digest(List.of("isolated-event-contract", "fixed", "sustained-alarm.out")));
        try (var graph = new AlarmGraphFixture(root, KafkaPointReader.sourceIdentity(admin, input), run);
             var producer = new KafkaProducer<>(kafka.settings(), new StringSerializer(), new StringSerializer());
             var peer = new PowerHttpIT.Peer(Files.createDirectory(root.resolve("receiver")), target, false, true)) {
          var marks = AlarmGraphKafkaIT.script(producer, input, new ArrayList<>());
          assertEquals(22, marks.size());
          var request = graph.request;
          var template = request.command();
          var original = template.plan();
          var plan = AlarmPlan.alarm(EventStateCodec.digest(List.of("fixed", original.graphFingerprint(), target)),
              original.nodes(), target);
          var storage = new SamplingChannel.Storage(template.spaceId(), run, plan.planFingerprint().value(), cluster,
              input, 0, 0, log, journal.toString(), 40000, null, 15, 16777216);
          var client = new PackageMaterialClient("http://127.0.0.1:" + graph.server.getAddress().getPort(),
              UUID.randomUUID().toString(), Duration.ofSeconds(10));
          var archive = new RuntimeArchive(Files.createDirectory(root.resolve("archive")), WorkerPreparationCodec.MAX_BYTES);
          var layout = request.compile(AlarmGraphFixture.AVAILABLE).partitions();
          // 五个原算子包独立加载。原审计命令只作包夹具和 mapping 来源校验，不能给目标图签发回执。
          try (var packages = EventPackages.load(root, client, request.host().sdkDigest(), template, original);
               var stages = new Fixed(kafka, peer, archive, layout, packages, plan, storage)) {
            var issued = stages.prepare(request, plan, storage, topic, marks);
            var sample = stages.run(request, plan, issued);
            save(sample);
          }
        }
      }
    }
  }

  private static KafkaBatchLog.Binding address(SamplingChannel.Storage storage, int partition) {
    return new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
        new TopicPartition(storage.journalTopic(), partition));
  }

  private static final class Fixed extends AlarmOutboxIT.Bound {
    Fixed(SchedulerKafka kafka, PowerHttpIT.Peer peer, RuntimeArchive archive, LogicalPartitionPlan layout,
          EventPackages packages, ExecutionPlan plan, SamplingChannel.Storage storage) {
      super(kafka, peer, archive, layout, packages, plan.planFingerprint(), address(storage, 5));
    }

    AlarmJournalExport.Issued prepare(AlarmChannel.Reserve request, ExecutionPlan plan,
                                       SamplingChannel.Storage storage, String topic,
                                       List<AlarmChannel.Mark> marks) throws Exception {
      var template = request.command();
      var frozen = ExecutionPlanCodec.freeze(plan);
      var host = new WorkerPreparation.IdentityProof("fixture-worker", "session-" + UUID.randomUUID(),
          request.host().sdkDigest());
      var command = new WorkerPreparation.Command("command-" + UUID.randomUUID(), host.workerId(), host.sessionId(),
          template.spaceId(), template.runId(), template.runScope(), template.graphId(), "2",
          WorkerPreparation.fingerprint(template.graphId(), "2", frozen.digest().value()),
          frozen.digest().value(), frozen.payload(), template.bindings());
      var stored = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
          new PackageDigest(command.planPayloadDigest()), command.planPayload()));
      assertEquals(plan, stored);
      assertEquals(peer.target, stored.alarmDelivery());
      assertEquals(storage.planFingerprint(), stored.planFingerprint().value());
      assertEquals(request.ref().contentDigest(), stored.nodes().get(0).connector().descriptorDigest());
      assertEquals(5, stored.nodes().size());
      var bindings = new HashMap<String, WorkerPreparation.Binding>();
      command.bindings().forEach(b -> assertNull(bindings.put(b.packageDigest(), b)));
      var writers = new ArrayList<SamplingChannel.Writer>();
      for (int i = 0; i < stored.nodes().size(); i++) {
        var spec = stored.nodes().get(i);
        assertEquals(packages.node(i), spec.resolved());
        var binding = bindings.remove(spec.resolved().packageDigest().value());
        assertNotNull(binding);
        assertEquals(spec.catalogGeneration().value(), binding.catalogGeneration());
        assertEquals(spec.validationAttempt().value(), binding.validationAttemptId());
        var part = new Partition(request.ref().spaceId(), id(command.runScope()), request.version(),
            spec.resolved().nodeId(), id("p0"));
        var entry = new AlarmTestLog(kafka, archive, part, request.format(), graph,
            i == 2 ? AlarmTestLog.Mode.FIXED : AlarmTestLog.Mode.AUDIT, address(storage, i * 2));
        logs.add(entry);
        var owner = entry.journal.current();
        writers.add(new SamplingChannel.Writer(entry.origin, owner.ownerEpoch(), owner.permitId(),
            request.format(), i, i == 2 ? 1 : 0));
      }
      assertTrue(bindings.isEmpty());

      // 只签隔离测试回执，首帧前冻结。明确保留带目标图的正式命令拒绝。
      var receipt = new WorkerPreparation.Receipt(command.commandId(), host.workerId(), host.sessionId(),
          command.runId(), command.digest(), WorkerPreparation.Receipt.OPERATORS_PREPARED);
      receipt.require(command);
      assertEquals(WorkerPreparation.Receipt.OPERATORS_PREPARED, receipt.state());
      var delivery = new AlarmChannel.Delivery("test-" + UUID.randomUUID(), command.graphId(), command.graphRevision(),
          request.ref().groupId(), peer.target, peer.lookupClient().binding().endpoint());
      var start = new AlarmChannel.Start(host, receipt, storage, writers, System.currentTimeMillis() + 180000,
          topic, 15, marks, delivery);
      start.requireSource(request.assets());
      assertEquals(marks, start.marks());
      assertEquals(2, start.deliveryWriter().index());
      assertEquals(address(storage, 4), logs.get(2).binding());
      assertEquals(address(storage, 5), log);
      assertEquals("ALARM_DELIVERY_RUNTIME_UNAVAILABLE", assertThrows(IllegalArgumentException.class,
          () -> start.requirePlan(command, request.assets())).getMessage());
      for (var entry : logs) {
        assertEquals(entry.origin, entry.journal.current().head());
        assertTrue(kafka.alarmRecords(entry.binding()).isEmpty());
      }
      assertTrue(kafka.alarmRecords(log).isEmpty());
      assertTrue(peer.rows("put-requests").isEmpty());
      assertTrue(peer.rows("lookup-requests").isEmpty());
      assertTrue(peer.rows("applied").isEmpty());
      return new AlarmJournalExport.Issued(command, start, request.ref(), request.snapshot());
    }

    @Override void append(int i, byte[] raw, ManagedTimeHost.Snapshot state, long clock, Calculation cause,
                          List<AlarmBatch.Output> outputs) {
      // 固定代不注入原双模式的换代故障，逐批使用同一个正式告警分区。
      parts.get(i).alarm(raw, state, 0, clock, cause, outputs);
    }

    AlarmJournalExport.Sample run(AlarmChannel.Reserve request, ExecutionPlan plan,
                                  AlarmJournalExport.Issued issued) throws Exception {
      var start = issued.start();
      var group = new BusinessKey(id("groups"), start.delivery().groupId());
      var digest = start.digest();
      Runnable check = () -> {
        assertEquals(digest, start.digest());
        assertTrue(System.currentTimeMillis() < start.until());
        assertEquals(start.deliveryWriter().deliveryEpoch(), epoch);
      };
      for (int i = 0; i < logs.size(); i++) {
        var next = i == 4 ? null : packages.node(i + 1).nodeId();
        parts.add(i == 2 ? open(group.value()) : new EventPartition(logs.get(i).journal, archive, layout,
            graph, packages.node(i), next, group.value()));
      }
      check.run();
      assertEquals(start.delivery().endpointDigest(), scope.endpoint());
      try (var ingress = new AlarmIngress(kafka.settings(), request.assets(), parts.get(0).part,
          start, id("hourly"), check)) {
        for (int i = 2; i < logs.size(); i++)
          hosts.add(AlarmReceiptLossIT.host(i, packages, request, parts.get(i).part, ingress.branch()));
        var parser = new AlarmSource(request.assets(), packages, parts.get(0), group);
        int steps = 0;
        while (!ingress.complete()) {
          var step = ingress.take(parts.get(0).size() + 1L);
          parser.take(step.input(), false);
          step.install().run();
          var frame = step.input().frame();
          if (frame.marker() != null) {
            forward(request, packages, group, frame, steps++);
            if (steps == 6) {
              assertEquals(1, parts.get(2).outputs().size());
              assertEquals(UNKNOWN, outbox.publish().orElseThrow().evidence().finding());
              assertEquals(1, holds);
            }
          }
        }
        assertEquals(11, steps);
        assertEquals(15, ingress.next());
        assertEquals(37, parts.get(0).size());
      }

      assertEquals(2, parts.get(2).outputs().size());
      assertEquals(1, parts.get(4).outputs().size());
      var counts = EventPartition.EVENTS.decode(parts.get(4).outputs().get(0)).payload().values();
      assertEquals(new PublicValue.Int64Value(1), counts.get("triggers"));
      assertEquals(new PublicValue.Int64Value(1), counts.get("recoveries"));
      assertEquals(1, peer.rows("put-requests").size());
      var first = seal;
      check.run();
      assertEquals(UNKNOWN, outbox.publish().orElseThrow().evidence().finding());
      Files.createFile(peer.store.resolve("lookup-resumed"));
      assertEquals(CONFIRMED, outbox.publish().orElseThrow().evidence().finding());
      var trigger = AlarmAuthoritySample.confirmed(kafka, log, outbox.receipts, first);
      assertEquals(1, holds);
      check.run();
      assertEquals(CONFIRMED, outbox.publish().orElseThrow().evidence().finding());
      var recovery = AlarmAuthoritySample.confirmed(kafka, log, outbox.receipts, seal);
      assertEquals(2, holds);
      assertTrue(outbox.publish().isEmpty());
      assertEquals(2, peer.rows("applied").size());
      assertTrue(peer.rows("conflicts").isEmpty());
      var received = Files.readAllLines(peer.store.resolve("receipt-events.tsv"));
      assertEquals(4, received.size());
      for (int i = 0; i < received.size(); i++) {
        var fields = received.get(i).split("\t", -1);
        var original = (i == 3 ? seal : first).attempt();
        assertEquals(List.of("PUT", "GET", "GET", "PUT").get(i), fields[0]);
        assertEquals(List.of("MOVE", "BLOCKED", "FOUND", "MOVE").get(i), fields[1]);
        assertEquals(peer.target.targetId().value(), fields[2]);
        assertEquals(original.effectId().value(), fields[3]);
        assertEquals(original.attemptId().value(), fields[4]);
        assertEquals(original.target().payloadDigest().value(), fields[5]);
        original.target().requirePayload(Files.readAllBytes(peer.store.resolve(original.effectId().value() + ".effect")));
      }
      return AlarmJournalExport.capture("fixed", this, plan, issued, first, trigger, seal, recovery, epoch);
    }
  }
}
