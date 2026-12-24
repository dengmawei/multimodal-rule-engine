package integration;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.control.ControlServiceApplication;
import io.gewu.platform.control.application.PartitionCoordinator;
import io.gewu.platform.control.application.PartitionPlacement;
import io.gewu.platform.control.application.PartitionPlacement.Assignment;
import io.gewu.platform.control.client.HttpWorkerPreparationClient;
import io.gewu.platform.control.persistence.KafkaPartitionJournal;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import tools.jackson.databind.json.JsonMapper;

/** 只供隔离控制进程使用。提供受信会话名单、两次采样及故障注入切点，不指定持有者或代次。 */
public final class PressureDispatch implements PartitionCoordinator.Access {
  private final Map<Identity, Integer> routes = new HashMap<>();
  private final List<PartitionPlacement.Worker> workers = new ArrayList<>();
  private final List<Map<String, Object>> trace = new ArrayList<>();
  private final String broker, cluster, topic;
  private final Uuid topicId;
  private final Path root;
  private final Boundary start;
  private final PackageDigest sdk;
  private final Set<String> required = new TreeSet<>();
  private static final Duration GRACE = Duration.ofSeconds(1);

  public static void main(String[] args) throws Exception {
    ControlServiceApplication.main(Arrays.copyOfRange(args, 5, args.length));
    try {
      new PressureDispatch(args).run();
    } catch (Throwable failure) {
      failure.printStackTrace();
      System.exit(1);
    }
  }

  private PressureDispatch(String[] args) throws Exception {
    root = Path.of(args[0]);
    broker = args[2];
    cluster = args[3];
    topic = args[4];
    try (var admin = Admin.create(Map.of("bootstrap.servers", broker))) {
      topicId = admin.describeTopics(List.of(topic)).allTopicNames().get(30, SECONDS).get(topic).topicId();
    }
    var part = new Partition(new Identity(args[1]), new Identity("pressure-run"), new Identity("v1"),
        new Identity("point"), new Identity("p0"));
    var bytes = Files.readAllBytes(root.resolve("scoped-pressure.json"));
    var plan = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(bytes), new String(bytes, UTF_8));
    start = new Boundary(part, 0, 0, plan.digest());
    ExecutionPlanCodec.read(plan).nodes().forEach(node -> required.addAll(node.resolved().requiredCapabilities()));

    var hosts = new Properties();
    try (var in = Files.newInputStream(root.resolve("workers.properties"))) { hosts.load(in); }
    sdk = new PackageDigest(hosts.getProperty("sdk"));
    for (int i = 1; i <= 2; i++) {
      var proof = new IdentityProof(hosts.getProperty(i + ".worker"), hosts.getProperty(i + ".session"), sdk.value());
      var client = new HttpWorkerPreparationClient("http://127.0.0.1:" + Integer.parseInt(hosts.getProperty(i + ".port")),
          hosts.getProperty(i + ".token"), Duration.ofSeconds(5));
      var evidence = client.pointHost();
      assertEquals(proof, evidence.identity());
      assertTrue(evidence.capabilities().containsAll(required));
      trace.add(Map.of("event", "admission", "worker", proof.workerId(), "slots", evidence.availableSlots(),
          "session", PartitionPlacement.session(proof).value(), "capabilities", required));
      workers.add(new PartitionPlacement.Worker(proof, client::pointHost));
      assertNull(routes.put(PartitionPlacement.session(proof), i));
    }
  }

  public boolean canRead(Identity worker, Partition part) {
    return start.partition().equals(part) && routes.containsKey(worker);
  }

  public boolean canWrite(Identity worker, Permit permit) { return canRead(worker, permit.partition()); }

  /** 独立按演练采样清单计算已接管输入摘要，拒绝候选自报偏移或替换载荷。 */
  public Input accepted(Boundary head) {
    long position = head.nextPosition();
    assertTrue(position == 0 || position == 1);
    var rev = new Revision("1");
    var stream = new StreamRef(head.partition().spaceId(), new Identity("sensors"), new Identity("pumps"), rev, rev);
    var device = new Identity("device");
    var inlet = new Identity("inlet");
    var outlet = new Identity("outlet");
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(SourceCatalog.Source.of(stream), device),
        new Identity("P101"), SamplingEvent.Policy.PER_REPORT, Set.of(inlet, outlet));
    var fields = position == 0 ? Map.of("inlet", .50, "outlet", 1.20) : Map.of("inlet", .55);
    var report = new SamplingEvent.Report(new RecordPosition(stream, 0, position), device,
        1798070400000L + position * 1000, position == 0 ? Set.of(inlet, outlet) : Set.of(inlet),
        PackageDigest.ofBytes(new TreeMap<>(fields).toString().getBytes(UTF_8)));
    return SamplingCommit.input(rule.accept(report, Optional.empty(), Optional.empty()).orElseThrow(),
        position, position + 1);
  }

  private PartitionCoordinator open() {
    var log = new KafkaPartitionJournal(Map.of("bootstrap.servers", broker), new TopicPartition(topic, 0), cluster, topicId);
    return new PartitionCoordinator(start, this, log);
  }

  private Candidate compute(PressureChannel bus, PartitionCoordinator log, Assignment owner) throws Exception {
    var head = owner.head();
    var previous = head.commitSeq() == 0 ? null : log.committed(head.commitSeq()).update().delta();
    var permit = owner.grant().permit();
    bus.send(routes.get(owner.grant().worker()), new PressureChannel.Work(owner.target(), permit, head,
        previous, head.nextPosition() == 0 ? .50 : .55));
    var reply = bus.receive(PressureChannel.Reply.class);
    assertEquals(owner.target(), reply.sender());
    var frame = reply.candidate().frame();
    assertEquals(head, frame.predecessor());
    assertEquals(permit, frame.writer());
    assertEquals(accepted(head), frame.input());
    trace.add(Map.of("event", "candidate", "worker", owner.target().workerId(), "epoch", permit.ownerEpoch(),
        "position", head.nextPosition(), "restoredThrough", head.commitSeq(),
        "input", frame.input().inputDigest().value(), "delta", frame.deltaDigest().value()));
    return reply.candidate();
  }

  private Assignment takeover(PartitionPlacement scheduler, Assignment original) throws Exception {
    // 故障注入方只能读出实际持有者并终止它。控制进程自行探测失联，无换权信号。
    publish("inflight", original.target().workerId());
    long deadline = System.nanoTime() + SECONDS.toNanos(90);
    long missing = 0;
    int pauses = 0;
    while (System.nanoTime() < deadline) {
      var decision = scheduler.reconcile();
      if (decision.isEmpty()) {
        if (pauses++ == 0) missing = System.nanoTime();
      } else if (!decision.get().grant().equals(original.grant())) {
        var next = decision.get();
        assertTrue(pauses > 0);
        assertNotEquals(original.target().workerId(), next.target().workerId());
        assertEquals(2, next.grant().permit().ownerEpoch());
        trace.add(Map.of("event", "takeover", "from", original.target().workerId(), "to", next.target().workerId(),
            "graceMillis", GRACE.toMillis(), "pausedPolls", pauses,
            "firstPausedPollToGrantMillis", NANOSECONDS.toMillis(System.nanoTime() - missing)));
        return next;
      }
      Thread.sleep(200);
    }
    throw new AssertionError("takeover timeout");
  }

  private void run() throws Exception {
    Candidate first, delayed, resumed;
    Assignment original, next;
    try (var log = open(); var bus = new PressureChannel(broker, topic, PressureChannel.RESULTS)) {
      var scheduler = new PartitionPlacement(log, workers, sdk, required, GRACE, System::nanoTime);
      original = scheduler.reconcile().orElseThrow();
      first = compute(bus, log, original);
      var old = original.grant().worker();
      assertEquals(Outcome.COMMITTED, log.submit(old, first).outcome());

      var still = scheduler.reconcile().orElseThrow();
      assertEquals(original.grant(), still.grant());
      delayed = compute(bus, log, still);
      assertEquals(Outcome.UNKNOWN, log.lookup(old, delayed.frame()).outcome());
      next = takeover(scheduler, original);
      assertEquals(first.frame().reference(), next.head());
      var fenced = assertThrows(IllegalStateException.class, () -> log.submit(old, delayed));
      assertEquals("PARTITION_FENCED", fenced.getMessage());
      assertEquals(Outcome.NOT_COMMITTED, log.lookup(old, delayed.frame()).outcome());
      trace.add(Map.of("event", "oldAttempt", "before", "UNKNOWN", "submit", fenced.getMessage(),
          "after", "NOT_COMMITTED"));
      resumed = compute(bus, log, next);
      assertEquals(delayed.frame().input(), resumed.frame().input());
      assertEquals(Outcome.COMMITTED, log.submit(next.grant().worker(), resumed).outcome());
    }

    // 重开真实 Kafka 日志，原会话重选不能凭空增加代次，原帧仍须可查证。
    try (var log = open()) {
      var recovered = new PartitionPlacement(log, workers, sdk, required, GRACE, System::nanoTime);
      assertEquals(next.grant(), recovered.reconcile().orElseThrow().grant());
      assertEquals(2, log.head().nextPosition());
      assertEquals(2, log.head().commitSeq());
      assertEquals(first, log.committed(1));
      assertEquals(resumed, log.committed(2));
      assertEquals(Outcome.NOT_COMMITTED, log.lookup(original.grant().worker(), delayed.frame()).outcome());
      for (int i = 1; i <= 2; i++) {
        var candidate = log.committed(i);
        var step = JsonMapper.builder().build().readTree(PartitionUpdate.decode(candidate.update().delta()));
        assertEquals(1, step.path("points").size());
        assertEquals("point", step.at("/points/0/point/value").asString());
        assertEquals("7", step.at("/points/0/binding/value").asString());
        publish("committed-" + i + ".json", new String(PartitionUpdate.decode(
            step.at("/points/0/payload").asString()), UTF_8));
      }
      trace.add(Map.of("event", "replay", "epoch", log.owner().permit().ownerEpoch(),
          "commitSeq", log.head().commitSeq(), "nextPosition", log.head().nextPosition()));
      publish("dispatch.json", WorkerPreparationCodec.write(trace));
    }
  }

  private void publish(String name, String value) throws Exception {
    Files.move(Files.writeString(root.resolve(name + ".tmp"), value), root.resolve(name), StandardCopyOption.ATOMIC_MOVE);
  }
}
