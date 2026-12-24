package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.control.ControlServiceApplication;
import io.gewu.platform.control.application.PartitionCoordinator;
import io.gewu.platform.control.application.PointRunObservations;
import io.gewu.platform.control.application.PointRunObservations.*;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.control.domain.PointDiagnosis.*;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.persistence.KafkaPartitionJournal;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.SpringApplication;

/** 仅联验时装入控制进程。真实控制服务处理所有 HTTP 请求，探针只驱动宿主及故障时序。 */
public final class RunDiagnosisProbe {
  private static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"));
  private static final Identity GROUP = new Identity("G1");
  private static final Identity WORKER = new Identity("pump-host");

  private static void await(String name) throws Exception {
    long until = System.nanoTime() + SECONDS.toNanos(300);
    while (!Files.exists(ROOT.resolve(name))) {
      if (System.nanoTime() >= until) throw new IllegalStateException(name);
      Thread.sleep(100);
    }
  }

  public static void main(String[] args) throws Exception {
    var context = SpringApplication.run(ControlServiceApplication.class, args);
    // 工作台启动、建图和补绑由外部驱动依次完成。分段等待以定位停滞步骤，
    // 只有最后的 drive 才表示两份资产快照及输入均已就绪。
    await("workspace-ready");
    await("graph-created");
    await("drive");
    var properties = new Properties();
    try (var file = Files.newInputStream(ROOT.resolve("probe.properties"))) { properties.load(file); }
    var space = new Identity(properties.getProperty("space"));
    var graph = new Identity(properties.getProperty("graph"));
    var scope = new ReadScope(space, Set.of(GROUP));
    var codec = new AssetBindingSnapshotJsonCodec();
    var snapshots = new ArrayList<AssetBindingSnapshot>();
    for (String revision : List.of("1", "2")) {
      var ref = new SnapshotRef(space, GROUP, new Revision(revision), new PackageDigest(properties.getProperty("r" + revision)));
      snapshots.add(codec.read(Files.readString(ROOT.resolve("r" + revision + ".json")), ref, scope));
    }
    var a = new Target(new Identity("A"), new Revision("7"));
    var b = new Target(new Identity("B"), new Revision("1"));
    var sink = new HttpResultSink(a, properties.getProperty("origin"), properties.getProperty("token"), Duration.ofSeconds(5));
    var authority = context.getBean(RunPreparationAuthority.class);
    var bearer = "Bearer " + properties.getProperty("reviewer");
    var actor = authority.authorize(bearer, space.value());
    var command = new RunStart.Command("admission", graph.value(), graph.value(),
        properties.getProperty("revision"), properties.getProperty("fingerprint"));
    var frozen = authority.plan(bearer, actor, command);
    if (!ExecutionPlanCodec.read(frozen).planFingerprint().value().equals(command.planFingerprint())) {
      throw new IllegalStateException("PLAN_MISMATCH");
    }
    var owner = new Scope(actor.tenantId(), actor.orgId(), actor.spaceId(), actor.serviceActor());
    var run = Run.from(owner, "run-pump", "G1 循环泵驱动端均温", graph, frozen, snapshots.get(0));
    var running = run.running();
    // 发布存储尚未接入。只有 V4 发布元数据由场景提供，机组成员取自独占资产库的不可变快照。
    var published = new Release(graph, new Identity("V4"), snapshots.get(1), 15000, List.of(a, b));
    var router = new PointRouter(List.of(new PointRouter.Selection(Files.readString(ROOT.resolve("r1.json")),
        snapshots.get(0).ref(), running.validityMillis())), scope);
    var key = new Partition(space, new Identity("run-pump-scope"), running.version(), new Identity("mean"), GROUP);
    var start = new Boundary(key, 0, 0, router.planDigest());
    var messages = Files.readAllLines(ROOT.resolve("readings.jsonl"));
    var source = snapshots.get(0).stream().ref().sourceInstanceId();
    var access = new PartitionCoordinator.Access() {
      public boolean canRead(Identity worker, Partition p) { return worker.equals(WORKER) && key.equals(p); }
      public boolean canWrite(Identity worker, Permit permit) { return canRead(worker, permit.partition()); }
      public Input accepted(Boundary before) {
        int n = Math.toIntExact(before.nextPosition());
        var trigger = new Trigger(source, 1, n, new Identity("de"), GROUP);
        return new Input(n, n + 1, trigger, PackageDigest.ofBytes(messages.get(n).getBytes(UTF_8)));
      }
    };

    var config = Map.<String,Object>of("bootstrap.servers", properties.getProperty("broker"));
    String cluster = properties.getProperty("cluster");
    var topic = new TopicPartition("diagnosis-" + cluster, 0);
    try (var admin = Admin.create(config)) {
      var created = admin.createTopics(List.of(new NewTopic(topic.topic(), 1, (short) 1)
          .configs(Map.of("retention.ms", "-1", "retention.bytes", "-1", "cleanup.policy", "delete"))));
      var topicId = created.topicId(topic.topic()).get(30, SECONDS);
      var observations = context.getBean(PointRunObservations.class);
      var journal = new KafkaPartitionJournal(config, topic, cluster, topicId);
      try (var control = new PartitionCoordinator(start, access, journal)) {
        var grant = control.assign(0, start, WORKER);
        try (var handle = observations.track(run, control, () -> published, List.of(sink))) {
          for (int i = 0; i < 3; i++) {
            var raw = messages.get(i);
            var step = router.accept(scope, 1, i, raw);
            var batch = new PointHandoff.BatchId(key.runScope(), router.planDigest(), step.source());
            var update = PointCommit.freeze(key, i, raw.getBytes(UTF_8), batch, step, running.targets());
            control.submit(WORKER, update.prepare(grant.permit(), control.head()));
            if (i == 1) {
              Files.createFile(ROOT.resolve("missing-committed"));
              await("complete-members");
            }
          }
          await("send");
          var lost = control.deliverNext(grant, sink).orElseThrow().progress();
          if (lost.state() != State.UNKNOWN) throw new IllegalStateException("expected lost receipt");
          await("persist");
          var ack = control.deliverNext(grant, sink).orElseThrow().progress();
          if (ack.state() != State.ACKNOWLEDGED) throw new IllegalStateException("missing receipt");

          var before = control.head();
          var input = access.accepted(before);
          try {
            router.accept(scope, 1, 3, messages.get(3));
            throw new AssertionError("old sample accepted");
          } catch (IllegalStateException failure) {
            if (!"EVENT_TIME_REGRESSION".equals(failure.getMessage())) throw failure;
            handle.failed(WORKER, grant.permit(), before, input, Failure.EVENT_TIME_REGRESSION);
            Files.writeString(ROOT.resolve("failure.json"), WorkerPreparationCodec.write(Map.of(
                "trigger", input.trigger(), "eventId", input.trigger().triggerId().value(),
                "reason", failure.getMessage(), "before", before)));
          }
          await("observed");
        }
      }

      // 重新打开事务日志核对已提交前缀和逐目标进度，不复用浏览器读模型。
      try (var audit = new PartitionCoordinator(start, access, new KafkaPartitionJournal(config, topic, cluster, topicId))) {
        var last = audit.committed(3).frame();
        var delivery = last.outbox().get(0);
        var saved = audit.delivery(delivery.effectId()).progress();
        Files.writeString(ROOT.resolve("audit.json"), WorkerPreparationCodec.write(Map.of(
            "second", audit.committed(2).frame().reference(), "head", audit.head(), "progress", saved,
            "attemptId", new Attempt(a, delivery.effectId(), delivery.payloadDigest(), saved.attemptNo()).attemptId().value(),
            "outputId", delivery.result().outputId().value(), "effectId", delivery.effectId().value(),
            "eventId", last.input().trigger().triggerId().value())));
      }
      Files.createFile(ROOT.resolve("audited"));
    }
  }
}
