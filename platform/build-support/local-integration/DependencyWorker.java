package io.gewu.platform.worker.host;

import static io.gewu.examples.fields.Samples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.sdk.*;
import integration.PressureChannel;
import io.gewu.platform.worker.WorkerServiceApplication;
import io.gewu.platform.worker.application.PreparationLedger;
import org.springframework.boot.SpringApplication;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.publication.PublicationPolicy;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.*;
import tools.jackson.databind.json.JsonMapper;

/** 两种隔离演练共用相同的算子与快照。自动调度只从本轮 Kafka 收件，不读取手动换权标记。 */
public final class DependencyWorker extends FieldPipelineFixture {
  private final Map<String, ExecutionPlan.NodeSpec> nodes = new HashMap<>();
  private final Map<String, Operator> operators = new HashMap<>();
  private final Map<String, Loaded> inputs = new HashMap<>();
  private static final Identity VERSION = id("pressure-state");
  private Path round;
  private Permit writer;
  private MultiRoleSnapshot pumps;
  private OutputBranches outputs;

  public static void main(String[] args) throws Exception {
    var context = SpringApplication.run(WorkerServiceApplication.class, Arrays.copyOfRange(args, 6, args.length));
    var worker = new DependencyWorker();
    worker.root = Path.of("").toAbsolutePath();
    worker.round = Path.of(args[0]);
    try {
      worker.start();
      if (args[5].startsWith("auto-")) worker.listen(args, context.getBean(PreparationLedger.class).identity());
      else worker.execute(args);
    } catch (Throwable failure) {
      failure.printStackTrace();
      System.exit(1);
    } finally {
      worker.close();
    }
  }

  private String await(String name) throws Exception {
    var path = round.resolve(name);
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
    while (!Files.exists(path)) {
      if (System.nanoTime() > deadline) throw new AssertionError(name);
      Thread.sleep(100);
    }
    return Files.readString(path);
  }

  private void publish(String name, String data) throws Exception {
    Files.move(Files.writeString(root.resolve("ready"), data), round.resolve(name), StandardCopyOption.ATOMIC_MOVE);
  }

  private void prepare(Partition part) throws Exception {
    var bytes = Files.readAllBytes(round.resolve("scoped-pressure.json"));
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(bytes), new String(bytes, UTF_8));
    var snapshotText = Files.readString(round.resolve("snapshot.json"));
    var digest = JsonMapper.builder().build().readTree(snapshotText).at("/ref/contentDigest").asString();
    var ref = new SnapshotRef(part.spaceId(), GROUP, REV, new PackageDigest(digest));
    pumps = (MultiRoleSnapshot) new AssetBindingSnapshotJsonCodec().readAny(snapshotText, ref,
        new ReadScope(part.spaceId(), Set.of(GROUP)));

    for (var spec : ExecutionPlanCodec.read(frozen).nodes()) nodes.put(spec.resolved().nodeId().value(), spec);
    assertEquals(Set.of("source", "join", "calc", "point", "http"), nodes.keySet());
    for (var name : List.of("source", "join", "calc", "point")) {
      var spec = nodes.get(name);
      var node = spec.resolved();
      var path = round.resolve(node.operatorType() + ".zip");
      assertEquals(node.packageDigest(), PackageDigest.ofBytes(Files.readAllBytes(path)));
      try (var zip = new ZipFile(path.toFile())) {
        var manifest = PassiveOperatorLoader.manifest(zip);
        var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
        var context = new OperatorExecutionContext(part.runScope(), node, spec.resourceSnapshots());
        try (var scope = new PluginInvocationScope(factory.getClass().getClassLoader())) {
          var op = factory.create(node, context);
          op.open();
          opened.add(op);
          operators.put(name, op);
          if (name.equals("point")) continue;
          Map<String, EventContract> ports = switch (name) {
            case "join" -> nodes.get("source").resolved().outputContracts();
            case "calc" -> Map.of("input", nodes.get("join").resolved().outputContracts().get("row"));
            default -> Map.of();
          };
          inputs.put(name, new Loaded(node, manifest, context, (SamplingGroupOperator) op, ports));
        }
      }
    }
    var edge = edges(nodes.get("calc").resolved(), Map.of("result", "row")).byPort().get("result").get(0);
    var sink = nodes.get("point");
    outputs = new OutputBranches(part, edge, List.of(new OutputBranches.Branch(sink.resolved(),
        sink.resourceSnapshots().get(id("point")), (ReceiptOutput) operators.get("point"))));
  }

  /** 第二次仅上报入口。关联状态及发布游标均从第一批已提交的变更恢复。 */
  private PartitionBatch compute(PartitionJournal log, double inlet, String attempt) {
    var prior = log.head().nextPosition() == 0 ? null : log.committed(1).steps().get(0);
    return compute(log.head(), prior, inlet, attempt);
  }

  private PartitionBatch compute(Boundary head, Step prior, double inlet, String attempt) {
    var position = head.nextPosition();
    var policy = outputs.policy(id("point"));
    var state = policy.initial();
    Optional<SamplingGroupRunner.Snapshot> restored = Optional.empty();
    if (position == 1) {
      var changes = prior.changes();
      var slots = new HashMap<String, String>();
      var join = nodes.get("join").resolved();
      for (var change : changes) {
        if (change.node().equals(join.nodeId()))
          slots.put(change.slot().value(), new String(PartitionUpdate.decode(change.replacement()), UTF_8));
      }
      assertFalse(slots.isEmpty());
      restored = Optional.of(new SamplingGroupRunner.Snapshot(writer.partition().runScope(), join.nodeId(),
          join.packageDigest(), id("P101"), slots));
      state = policy.restore(changes.stream().filter(c -> c.node().equals(id("point"))).findFirst().orElseThrow());
    }
    var readings = position == 0 ? Map.of("inlet", inlet, "outlet", 1.2) : Map.of("inlet", inlet);
    var stream = pumps.content().streams().iterator().next().ref();
    var sample = sample(pumps, "P101", stream, id("device"), position, 1798070400000L + position * 1000, readings);
    var event = PartitionScheduler.Event.sampling(position, sample.sampling());
    var row = inputs.get("join").runner().invoke(sample.sampling(), inputs.get("source").source(sample), CLOCK, restored);
    assertEquals(1, row.outputs().size());
    var result = calculate(inputs.get("calc").runner(), sample, row.outputs().get(0).value());
    var part = writer.partition();
    var identity = new ResultDelivery.Result(part.spaceId(), part.runScope(), id("calc"), event.trigger(), id("row"), 0);
    var candidate = outputs.accept(Map.of(id("point"), state), identity,
        new EventRecord(identity.outputId(), result, Map.of()), result.eventTime().instant().toEpochMilli());
    assertEquals(1, candidate.points().size());
    var changes = new ArrayList<>(candidate.changes());
    row.state().values().forEach((key, value) -> changes.add(new Change(Store.STATE, row.state().nodeId(),
        row.state().subject(), id(key), PartitionUpdate.encode(value.getBytes(UTF_8)))));
    var step = new Step(position, event.kind(), event.trigger(), event.source(), changes, candidate.points(),
        List.of(), List.of());
    return new PartitionBatch(writer, head, id(attempt), VERSION, List.of(step));
  }

  private void listen(String[] args, WorkerPreparation.IdentityProof self) throws Exception {
    var part = new Partition(id(args[1]), id("pressure-run"), id("v1"), id("point"), id("p0"));
    prepare(part);
    try (var channel = new PressureChannel(args[2], args[4], Integer.parseInt(args[5].substring(5)))) {
      while (true) {
        var work = channel.receive(PressureChannel.Work.class);
        assertEquals(self, work.target());
        assertEquals(part, work.permit().partition());
        assertEquals(part, work.head().partition());
        writer = work.permit();
        var previous = work.previous() == null ? null
            : WorkerPreparationCodec.read(PartitionUpdate.decode(work.previous()), Step.class);
        var batch = compute(work.head(), previous, work.inlet(), "pressure-" + work.head().nextPosition());
        var step = batch.steps().get(0);
        var input = new Input(step.position(), step.nextPosition(), step.trigger(),
            PackageDigest.ofBytes(PartitionUpdate.decode(step.source())));
        var delta = PartitionUpdate.encode(WorkerPreparationCodec.write(step).getBytes(UTF_8));
        var candidate = new PartitionUpdate(input, step.source(), delta, List.of()).prepare(writer, work.head());
        channel.send(PressureChannel.RESULTS, new PressureChannel.Reply(self, candidate));
        if (work.head().nextPosition() == 1) return;
      }
    }
  }

  private void execute(String[] args) throws Exception {
    int epoch = Integer.parseInt(args[5]);
    var part = new Partition(id(args[1]), id("pressure-run"), id("v1"), id("point"), id("p0"));
    writer = new Permit(part, epoch, id(await("grant-" + epoch)));
    prepare(part);
    Map<String, Object> settings = Map.of("bootstrap.servers", args[2]);
    KafkaBatchLog.Binding binding;
    try (var admin = Admin.create(settings)) {
      var topic = admin.describeTopics(List.of(args[4])).allTopicNames().get(30, TimeUnit.SECONDS).get(args[4]);
      binding = new KafkaBatchLog.Binding(args[3], topic.topicId(), new TopicPartition(args[4], 0));
    }
    var start = new Boundary(part, 0, 0, PackageDigest.ofBytes(new byte[0]));
    // 刻意保留旧宿主的本地许可。只有 Kafka 的事务隔离可在迟到写入时阻止它。
    var access = new PartitionJournal.Access() {
      public void requireWriter(Permit permit) { assertEquals(writer, permit); }
      public void requireAccepted(PartitionBatch batch) { requireWriter(batch.writer()); }
    };
    try (var log = KafkaBatchLog.open(settings, binding, start, VERSION, writer, access)) {
      assertEquals(epoch - 1, log.head().commitSeq());
      if (epoch == 2) {
        publish("takeover", "READY");
        var late = WorkerPreparationCodec.read(await("late").getBytes(UTF_8), Attempt.class);
        assertEquals(Outcome.NOT_COMMITTED, log.lookup(late).outcome());
      }
      var batch = compute(log, epoch == 1 ? .50 : .55, "write-" + epoch);
      assertEquals(Outcome.COMMITTED, log.submit(batch).outcome());
      assertEquals(batch, log.committed(epoch));
      if (epoch == 1) {
        publish("first", "COMMITTED");
        await("takeover");
        var late = compute(log, .90, "late");
        var unknown = assertThrows(PartitionJournal.Uncertain.class, () -> log.submit(late));
        Throwable cause = unknown;
        while (cause.getCause() != null) cause = cause.getCause();
        assertTrue(cause instanceof ProducerFencedException || cause instanceof InvalidProducerEpochException,
            cause.toString());
        publish("fenced", cause.getClass().getSimpleName());
        publish("late", WorkerPreparationCodec.write(unknown.attempt()));
        return;
      }
      publish("second", "COMMITTED");
    }

    // 换新会话再次从 broker 读已提交前缀，禁止直接把内存候选交给控制侧。
    writer = new Permit(part, 3, id("audit"));
    try (var log = KafkaBatchLog.open(settings, binding, start, VERSION, writer, access)) {
      assertEquals(2, log.head().commitSeq());
      assertEquals(2, log.head().nextPosition());
      for (int i = 1; i <= 2; i++) {
        var committed = log.committed(i);
        assertEquals(i, committed.writer().ownerEpoch());
        var update = committed.steps().get(0).points().get(0);
        assertEquals(id("point"), update.point());
        assertEquals(id("7"), update.binding());
        publish("committed-" + i + ".json", new String(PartitionUpdate.decode(update.payload()), UTF_8));
      }
      publish("audit", "NOT_COMMITTED");
    }
  }
}
