package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.PowerIngress.Taken;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import static io.gewu.platform.worker.host.EventStateCodec.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 功率原报和分钟积分各自持有计算日志。推进才接管写者，查询只核对原始事务与已持有的不可变正文。 */
final class PowerPump {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final Identity OUT = new Identity("out");
  private final Reserve request;
  private final OperatorPlanAdmission.Compiled compiled;
  private final EventPackages packages;
  private final Start start;
  private final SamplingPump.Local local;
  private final RuntimeAccess.Control control;
  private final Runnable live;
  private final PowerSource source;
  private final Route route;
  private final Path root;
  private final RuntimeArchive archive;
  private PowerOutbox outbox;

  PowerPump(Path workspace, Reserve request, OperatorPlanAdmission.Compiled compiled, EventPackages packages,
            EventChannel.Prepared prepared, Start start, SamplingPump.Local local, RuntimeAccess.Control control,
            Runnable live, boolean execute) throws IOException {
    this.request = request;
    this.compiled = compiled;
    this.packages = packages;
    this.start = start;
    this.local = local;
    this.control = control;
    this.live = live;
    route = start.route();
    source = start.requireSource(request.command(), request.assets());
    if (!request.host().equals(start.host()) || !prepared.receipt().equals(start.receipt()))
      throw new SecurityException("CHANNEL_SCOPE_MISMATCH");

    live.run();
    control.power(start);
    for (int i = 0; i < start.writers().size(); i++) {
      var writer = start.writers().get(i);
      if (writer.index() != i || !writer.format().equals(request.format())
          || !prepared.origins().get(i).head().equals(writer.origin()))
        throw new SecurityException("PARTITION_DENIED");
      control.check(start.receipt(), writer.authority());
    }
    var key = digest(List.of("power-archive-v1", route.clusterId(), route.journalId(),
        prepared.origins().stream().map(EventChannel.Origin::head).toList()));
    root = workspace.resolve("power-" + key.value().substring(7));
    if (execute && !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root);
    archive = new RuntimeArchive(root, WorkerPreparationCodec.MAX_BYTES);
  }

  private void guard() {
    live.run();
    try {
      if (Files.getFileStore(root).getUsableSpace() < route.reserveBytes())
        throw new IllegalStateException("CHANNEL_STORAGE_UNAVAILABLE");
    } catch (IOException error) {
      throw new IllegalStateException("CHANNEL_STORAGE_UNAVAILABLE", error);
    }
  }

  private void authorize() {
    guard();
    control.power(start);
  }

  private KafkaBatchLog.Binding log(int index) {
    return new KafkaBatchLog.Binding(route.clusterId(), Uuid.fromString(route.journalId()),
        new TopicPartition(route.journalTopic(), index * 2));
  }

  /** 原审计计划从不读取目标配置。交付日志与积分计算分区相邻，由当前固定槽独占到释放。 */
  PowerOutbox bind(PowerOutbox current, boolean execute) {
    if (start.delivery() == null) return null;
    if (current == null && !execute) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    if (current == null) {
      var log = new KafkaBatchLog.Binding(route.clusterId(), Uuid.fromString(route.journalId()),
          new TopicPartition(route.journalTopic(), 3));
      current = new PowerOutbox(start, local, log, control, archive, this::guard);
    }
    outbox = current;
    return current;
  }

  private EventPartition open(int index) {
    var writer = start.writers().get(index);
    var access = new RuntimeAccess(start.receipt(), writer.authority(), control, this::guard);
    var journal = access.open(local.kafka(), log(index), archive, writer.origin());
    try {
      return new EventPartition(journal, archive, compiled.partitions(), request.fingerprint(), packages.node(index),
          index == 0 ? PowerPlan.INTEGRAL : null, null, index == 1 ? outbox : null);
    } catch (RuntimeException | Error error) {
      journal.close();
      throw error;
    }
  }

  private ManagedTimeHost host(PowerIngress ingress, Partition partition) {
    var capacity = request.capacity();
    var limits = new ManagedTimeHost.Limits(ingress.subscription().branches().size(), route.maxRecords(),
        capacity.partitionBytes(), Long.MAX_VALUE, Math.toIntExact(capacity.partitionTimers()), 4096, 1024);
    return packages.powerHost(compiled, source, ingress.subscription(), partition, limits, request.target().capabilities());
  }

  /** 只允许原派发显式恢复。RuntimeAccess 先查原意向、隔离旧事务并重放完整前缀，未决时不得越过。 */
  void advance() {
    authorize();
    try (var ingress = new PowerIngress(request, start, source, this::authorize);
         var first = open(0); var second = open(1); var host = host(ingress, second.part)) {
      if (first.size() < second.size() || first.size() - second.size() > 1)
        throw new IllegalStateException("POWER_PREFIX_MISMATCH");
      for (int i = 0; i < first.size(); i++) {
        var input = WorkerPreparationCodec.read(first.input(i), Taken.class);
        ingress.restore(input, i + 1L);
        forward(first, second, host, input, i);
      }
      while (!ingress.complete()) {
        var step = ingress.take(local.kafka(), first.size() + 1L);
        var input = step.input();
        var frame = input.frame();
        var domain = packages.node(0).requirements().partition().keyDomain();
        authorize();
        if (input.proof() == null) {
          var event = source.capture(frame.sample(), PartitionUpdate.decode(frame.source()));
          EventPartition.EVENTS.requireContract(event, packages.node(0).outputContracts().get("out"));
          var result = SamplingFrame.result(new ExecutionPlan.PortRef(PowerPlan.SOURCE, OUT), event,
              frame.recordedAtMillis(), List.of());
          first.forwardSource(bytes(input), RuntimeIdentities.sampling(frame.sample(), domain, List.of(result)), event);
        } else {
          var cause = new Calculation(new BusinessKey(domain, frame.subject()), null,
              new Identity(input.proof().proofId()), List.of());
          first.forwardSource(bytes(input), cause, null);
        }
        step.install().run();
        forward(first, second, host, input, first.size() - 1);
      }
    }
  }

  private void forward(EventPartition first, EventPartition second, ManagedTimeHost host, Taken input, int index) {
    var routes = first.original(index).routes();
    if (routes.size() != 1) throw new IllegalStateException("POWER_HANDOFF_REQUIRED");
    var transfer = routes.get(0);
    var frame = input.frame();
    var expected = input.proof() == null ? EventPartition.EVENTS.encode(
        source.capture(frame.sample(), PartitionUpdate.decode(frame.source()))).getBytes(UTF_8) : bytes(input);
    if (!Arrays.equals(expected, archive.read(transfer.route().payloadDigest())))
      throw new IllegalStateException("POWER_HANDOFF_CONFLICT");
    if (index < second.size()) {
      if (!Arrays.equals(second.input(index), CODEC.write(transfer).getBytes(UTF_8)))
        throw new IllegalStateException("POWER_PREFIX_MISMATCH");
      return;
    }
    if (index != second.size()) throw new IllegalStateException("POWER_PREFIX_MISMATCH");
    authorize();
    second.receive(host, frame, transfer, source.stream().ref().sourceInstanceId(), route.sourcePartition());
  }

  private Image image(RuntimeCommit frame, int index) {
    compiled.partitions().requireFrame(frame);
    var image = EventStateCodec.read(archive.read(frame.stateDigest()));
    if (!request.fingerprint().equals(image.graph()) || !frame.predecessor().partition().equals(image.partition())
        || !image.actions().equals(frame.pendingActions()))
      throw new IllegalStateException("POWER_STATE_MISMATCH");
    start.requireTargets(frame);
    if (index == 1 && outbox != null) outbox.verify(frame, image.outputs());
    image.restore(packages.node(index), null);
    return image;
  }

  /** 从原归档取结果，并对照日志中的计算键和对应的来源交接。这里不打开积分算子或接管 Kafka 写者。 */
  PowerChannel.Result lookup() {
    live.run();
    control.power(start);
    var stages = new ArrayList<SamplingChannel.Stage>();
    var history = new ArrayList<List<RuntimeCommit>>();
    for (var writer : start.writers()) {
      var frames = PowerLog.read(local.kafka(), log(writer.index()), start, writer, control, archive);
      history.add(frames);
      stages.add(new SamplingChannel.Stage(CODEC.reference(frames.get(frames.size() - 1)), frames.size(), null));
    }
    var first = history.get(0);
    var second = history.get(1);
    if (first.size() != second.size()) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    var values = new ArrayList<String>();
    long late = 0;
    try (var ingress = new PowerIngress(request, start, source, live)) {
      for (int i = 0; i < first.size(); i++) {
        var upstream = first.get(i);
        var downstream = second.get(i);
        var original = archive.read(upstream.inputs().get(0).inputDigest());
        var taken = WorkerPreparationCodec.read(original, Taken.class);
        ingress.restore(taken, i + 1L);
        var reading = image(upstream, 0);
        var integral = image(downstream, 1);
        if (upstream.handoffs().size() != 1 || !downstream.handoffs().isEmpty()
            || reading.outputs().size() != (taken.proof() == null ? 1 : 0))
          throw new IllegalStateException("POWER_HANDOFF_REQUIRED");
        var ref = CODEC.reference(upstream);
        var attempt = control.original(start.receipt(), start.writers().get(0).authority(), ref).orElseThrow();
        var transfer = CODEC.transfer(upstream, new Lookup(2, attempt.candidate(), attempt.outcome()), 0);
        var payload = taken.proof() == null ? reading.outputs().get(0).getBytes(UTF_8) : original;
        if (!Arrays.equals(payload, archive.read(transfer.route().payloadDigest()))
            || !Arrays.equals(CODEC.write(transfer).getBytes(UTF_8), archive.read(downstream.inputs().get(0).inputDigest())))
          throw new IllegalStateException("POWER_HANDOFF_CONFLICT");
        var results = downstream.calculations().stream().flatMap(c -> c.results().stream()).toList();
        if (results.size() != integral.outputs().size()) throw new IllegalStateException("POWER_OUTPUT_CONFLICT");
        for (int j = 0; j < results.size(); j++) {
          var event = EventPartition.EVENTS.decode(integral.outputs().get(j));
          EventPartition.EVENTS.requireContract(event, packages.node(1).outputContracts().get("out"));
          var result = results.get(j);
          if (!PowerPlan.INTEGRAL.equals(result.nodeId()) || !OUT.equals(result.portId())
              || !result.resultKey().equals(event.eventId())
              || result.effectiveAtMillis() != event.eventTime().instant().toEpochMilli()
              || !event.entityKey().equals(new PublicValue.TextValue(taken.frame().subject().value())))
            throw new IllegalStateException("POWER_OUTPUT_CONFLICT");
          values.add(integral.outputs().get(j));
        }
        late = integral.late();
      }
      if (!ingress.complete()) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
      control.power(start);
      live.run();
      var settlements = outbox == null ? List.<Settlement>of() : outbox.evidence(stages.get(1).head(), values.size());
      return new PowerChannel.Result(start.digest(), route.nextOffset(), stages, ingress.lanes(), values, late, settlements);
    }
  }
}
