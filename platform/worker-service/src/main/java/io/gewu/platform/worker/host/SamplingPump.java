package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.SamplingChannel.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.*;
import io.gewu.platform.worker.host.RuntimeSamplingStage.Binding;
import io.gewu.platform.worker.ingress.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 一次有界采样接管。单源物理分区、每阶段一个逻辑分区。不推测起点，不把空轮询当作交付。 */
public final class SamplingPump implements AutoCloseable {
  public record Local(Map<String, Object> kafka, String targets, Function<String, String> credential) {
    @Override public String toString() { return "SamplingPump.Local"; }
  }

  /** 固定会话内的交接基点。只作前缀比对，真实状态和待查尝试都从原日志重建。 */
  record Checkpoint(List<Stage> heads, Map<Partition, DeliveryJournal.Anchor> anchors,
                    PointSubscription.Progress subscription, PartitionCommit.Boundary ingress,
                    ResidentValidity.Checkpoint validity) {}

  private final Checkpoint previous;
  private PartitionCommit.Boundary ingressHead;
  private final RuntimeSamplingSession session;
  private final Path root;
  private final Local local;
  private final Start start;
  private final Storage storage;
  private final PartitionRoutes routes;
  private final MultiRoleSnapshot snapshot;
  private final SamplingPlan.Description graph;
  private final SamplingValidity.Profile validity;
  private final Map<Partition, Binding> lanes = new LinkedHashMap<>();
  private final Map<Partition, DeliveryJournal.Binding> sinks = new LinkedHashMap<>();
  private final Deque<AutoCloseable> resources = new ArrayDeque<>();
  private final List<Effect> effects = new ArrayList<>();
  private final List<SamplingChannel.Lane> positions = new ArrayList<>();
  private PointSubscription subscriber;
  private PointEndpoint point;
  private PartitionJournal consumer;
  private final Identity space;
  private final Identity run;
  private final Identity version;
  private int auxiliary;
  private long runtimeNanos, deliveryNanos, pointNanos, ingressNanos, pollNanos, commitNanos;
  private final SamplingProbe probe = new SamplingProbe(System::nanoTime);

  SamplingChannel.Snapshot observe() { return probe.snapshot(digest()); }

  SamplingPump(RuntimeSamplingSession session, Path workspace, Local local, SamplingReservation.Reserve prepared,
               PartitionRoutes routes, Start start, Checkpoint previous) throws Exception {
    this.previous = previous;
    this.session = session;
    this.local = local;
    this.start = start;
    this.storage = start.storage();
    this.routes = routes;
    var command = prepared.command();
    space = new Identity(command.spaceId());
    run = new Identity(command.runScope());
    version = prepared.version();
    if (!space.value().equals(storage.spaceId()) || !run.value().equals(storage.runId())
        || !command.plan().planFingerprint().value().equals(storage.planFingerprint()))
      throw new SecurityException("CHANNEL_SCOPE_MISMATCH");

    graph = SamplingPlan.compile(command.plan());
    var ref = prepared.ref();
    var scope = new AssetBindingSnapshot.ReadScope(space, Set.of(ref.groupId()));
    snapshot = (MultiRoleSnapshot) new AssetBindingSnapshotJsonCodec().readAny(prepared.snapshot(), ref, scope);
    validity = storage.validitySourceKey() == null ? null
        : SamplingValidity.profile(command.plan(), snapshot, storage);
    root = workspace.resolve("runtime-" + start.originDigest().value().substring(7));
    if (previous == null) Files.createDirectory(root);
    else if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("ARCHIVE_REQUIRED");
    auxiliary = start.writers().size() * 2;
    requireStorage(0);
  }

  Checkpoint checkpoint(Result result) {
    var anchors = new LinkedHashMap<Partition, DeliveryJournal.Anchor>();
    sinks.keySet().forEach(id -> anchors.put(id, lanes.get(id).receipts().anchor()));
    return new Checkpoint(result.summary().stages(), Map.copyOf(anchors),
        subscriber == null ? null : subscriber.progress().orElseThrow(), ingressHead, null);
  }

  private PackageDigest digest() {
    return PackageDigest.ofBytes(WorkerPreparationCodec.write(start).getBytes(UTF_8));
  }

  private void requireStorage(long additions) {
    try {
      if (System.currentTimeMillis() >= start.until()
          || Files.getFileStore(root).getUsableSpace() < Math.addExact(storage.reserveBytes(), additions))
        throw new IllegalStateException("CHANNEL_STORAGE_OR_LEASE_UNAVAILABLE");
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("CHANNEL_STORAGE_UNAVAILABLE", failure);
    }
  }

  private <T extends AutoCloseable> T own(T resource) {
    resources.push(resource);
    return resource;
  }

  @Override public void close() throws Exception {
    probe.clear();
    // 常驻释放失败不得丢失资源引用，父槽继续占额直到后续清理成功。
    if (storage.continuous()) {
      while (!resources.isEmpty()) {
        resources.element().close();
        resources.pop();
      }
      return;
    }
    Exception first = null;
    while (!resources.isEmpty()) {
      try { resources.pop().close(); }
      catch (Exception failure) {
        if (first == null) first = failure;
        else first.addSuppressed(failure);
      }
    }
    if (first != null) throw first;
  }

  private KafkaBatchLog.Binding log(int index) {
    return new KafkaBatchLog.Binding(storage.clusterId(), Uuid.fromString(storage.journalId()),
        new TopicPartition(storage.journalTopic(), index));
  }

  /** 接入日志、点日志和下游订阅均使用独立物理分区与独立许可。计算帧只接受 RuntimeAccess。 */
  private Permit permit(String stage, Identity scope, Writer owner) {
    var id = new Partition(space, scope, version, new Identity(stage), new Identity("p0"));
    long epoch = start.segment() == null ? owner.epoch() : Math.addExact(owner.epoch(), start.segment().number() - 1);
    return new Permit(id, epoch, new Identity("channel-" + PlanningFingerprint.of(
        "sampling-auxiliary-v1", List.of(digest().value(), stage, scope.value())).value().substring(7)));
  }

  private PartitionJournal auxiliary(Permit permit, PartitionCommit.Boundary origin, Identity format,
                                     Runnable authorized) {
    var access = new PartitionJournal.Access() {
      @Override public void requireWriter(Permit actual) {
        if (!permit.equals(actual)) throw new SecurityException("CHANNEL_WRITER_DENIED");
        authorized.run();
      }
      @Override public void requireAccepted(PartitionBatch batch) {
        requireWriter(batch.writer());
        requireStorage(0);
      }
    };
    return own(KafkaBatchLog.open(local.kafka(), log(auxiliary++), origin, format, permit, access));
  }

  private PartitionJournal pointLog(Permit permit, Runnable authorized) {
    var key = permit.partition();
    var origin = new PartitionCommit.Boundary(key, 0, 0, PlanningFingerprint.of("sampling-point-origin-v1",
        List.of(key.spaceId(), key.runScope(), key.version(), key.stageId(), key.partitionId(), start.originDigest().value())));
    return auxiliary(permit, origin, new Identity("point-stream-v1"), authorized);
  }

  private DeliveryEndpoint endpoint(Writer writer, DeliveryJournal journal, DeliveryJournal.Binding binding,
                                    SamplingPlan.Node sink) {
    var output = start.outputs().stream().filter(o -> o.stage().equals(binding.partition().stageId()))
        .findFirst().orElse(null);
    String name = binding.targetId().value();
    String revision = binding.bindingVersion().value();
    if (output == null) {
      var prefix = name + "/" + revision + "/";
      var entries = Arrays.stream(local.targets().split(",")).filter(row -> row.startsWith(prefix)).toList();
      if (entries.size() != 1) throw new SecurityException("TARGET_BINDING_DENIED");
      var target = new ResultDelivery.Target(binding.targetId(), binding.bindingVersion());
      var trace = storage.continuous() ? ResidentJob.trace(start) : null;
      var http = new HttpTarget(target, entries.get(0).substring(prefix.length()),
          local.credential().apply(name + "." + revision), Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1,
          false, trace == null ? null : timing -> org.slf4j.LoggerFactory.getLogger(getClass()).info(
              "resident-http {} stage={} partition={} target={} revision={} method={} from={} through={}",
              trace, sink.stageId(), binding.partition().partitionId().value(), name, revision,
              timing.method(), timing.from(), timing.through()));
      return new DeliveryEndpoint.Http(http);
    }
    if (!output.node().value().equals(sink.nodeId()) || !binding.targetId().equals(output.target())
        || !binding.bindingVersion().equals(output.binding()) || point != null)
      throw new SecurityException("POINT_BINDING_DENIED");

    long opening = System.nanoTime();
    var route = new PointStream.Binding(output.target(), output.point(), output.binding(), output.node(),
        output.field(), storage.validMillis(), Set.copyOf(output.upstream()));
    var writerPermit = permit("channel-points", run, writer);
    var readerPermit = permit("channel-subscription", new Identity(storage.subscriber()), writer);
    var producer = pointLog(writerPermit, journal::requireWriter);
    consumer = pointLog(readerPermit, journal::requireWriter);
    var permissions = new PointStream.Access() {
      public void requireWrite(Permit owner, PointStream.Binding actual) {
        if (!writerPermit.equals(owner) || !route.equals(actual)) throw new SecurityException("POINT_WRITE_DENIED");
        journal.requireWriter();
      }
      public void requireRead(Permit owner, PointStream.Binding actual, Identity principal) {
        if (!readerPermit.partition().runScope().equals(principal)) throw new SecurityException("POINT_READ_DENIED");
        requireWrite(owner, actual);
      }
    };
    point = new PointEndpoint(journal, binding, producer, writerPermit, List.of(route), permissions, 128,
        storage.continuous());
    var link = new PointSubscription.Route(writerPermit.partition(), route.point(), route.revision(),
        new Identity("observe"), new Identity("p0"));
    subscriber = new PointSubscription(consumer, readerPermit, link, this::retain);
    if (previous == null) subscriber.start(point.stream(), Instant.now());
    else {
      if (!subscriber.progress().orElseThrow().equals(previous.subscription()))
        throw new IllegalStateException("POINT_GAP");
      subscriber.resume(point.stream());
    }
    pointNanos += System.nanoTime() - opening;
    return point;
  }

  private void retain(PartitionBatch batch) {
    var bytes = WorkerPreparationCodec.write(batch).getBytes(UTF_8);
    requireStorage(bytes.length);
    new RuntimeArchive(root, 4194304).retain(PackageDigest.ofBytes(bytes), bytes);
  }

  private void bind(Writer writer) {
    var authority = writer.authority();
    var id = RuntimeSamplingStage.address(authority.head().partition());
    if (writer.index() != lanes.size() || lanes.containsKey(id) || !id.runScope().equals(run)
        || !id.spaceId().equals(space) || !id.version().equals(version) || !id.partitionId().value().equals("p0"))
      throw new SecurityException("CHANNEL_PARTITION_MISMATCH");

    if (previous != null) {
      var head = previous.heads().stream().filter(s -> s.head().partition().equals(writer.origin().partition()))
          .findFirst().orElseThrow();
      authority = new RuntimeCommit.Authority(head.head(), writer.epoch(), writer.permit(),
          Map.of(new Identity("input"), head.next()), writer.format(), null);
    }
    var archive = new RuntimeArchive(root, 4194304);
    var access = new RuntimeAccess(start.receipt(), authority, session.control());
    long opening = System.nanoTime();
    var journal = own(access.open(local.kafka(), log(writer.index() * 2), archive, writer.origin()));
    runtimeNanos += System.nanoTime() - opening;
    if (writer.deliveryEpoch() == 0) {
      lanes.put(id, new Binding(journal, archive, null, null));
      return;
    }

    var node = graph.nodes().stream().filter(n -> n.stageId().equals(id.stageId().value())
        && n.role() == ExecutionPlan.Role.SINK).findFirst().orElseThrow();
    var input = graph.routes().stream().filter(r -> r.toNode().equals(node.nodeId())).findFirst().orElseThrow();
    var write = node.writes().get(0);
    var target = new DeliveryJournal.Binding(writer.origin().partition(), new Identity(input.fromNode()),
        new Identity(input.fromPort()), new Identity(write.resourceId()), new Revision(write.bindingRevision()));
    opening = System.nanoTime();
    var receipts = own(DeliveryJournal.open(local.kafka(), log(writer.index() * 2 + 1), writer.origin(),
        start.deliveryEpoch(writer), access.delivery(journal, start.binding(writer)),
        previous == null ? null : Objects.requireNonNull(previous.anchors().get(id))));
    deliveryNanos += System.nanoTime() - opening;
    var endpoint = endpoint(writer, receipts, target, node);
    var grant = new TargetDelivery.Access() {
      public byte[] read(RuntimeCommit.Target item) { return archive.read(item.payloadDigest()); }
      public int size(RuntimeCommit.Target item) { return read(item).length; }
      public void requireDelivery(DeliveryJournal.Binding actual, DeliveryEndpoint receiver,
                                  TargetDelivery.Operation operation) {
        if (!target.equals(actual) || receiver != endpoint) throw new SecurityException("TARGET_BINDING_DENIED");
        // TargetDelivery 的同一 authorize 已查本日志当前写权。这里另核固定端点与绑定。
      }
      public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
        if (!frame.predecessor().equals(journal.current().head()))
          throw new SecurityException("CHANNEL_PARTITION_MISMATCH");
        SamplingPump.this.requireStorage(additions.bytes());
      }
    };
    var capacity = new TargetDelivery.Limits(128, 1048576);
    var delivery = new TargetDelivery(receipts, grant, capacity,
        Map.of(target, new TargetDelivery.Route(endpoint, capacity, capacity)), timing -> {
          if (storage.continuous()) return;
          for (var attempt : timing.attempts())
            effects.add(new Effect(target.targetId().value(), timing.operation().name(), attempt.effectId().value(),
                attempt.attemptId().value(), attempt.target().payloadDigest().value(), timing.elapsedNanos(),
                timing.confirmed()));
        });
    sinks.put(id, target);
    lanes.put(id, new Binding(journal, archive, receipts, delivery));
  }

  private SharedIngress.Subscription subscription(Partition source) {
    var content = snapshot.content();
    if (content.streams().size() != 1) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
    var stream = content.streams().iterator().next();
    var branches = new ArrayList<IngressBranch>();
    var members = new ArrayList<>(content.members().keySet());
    members.sort(Comparator.comparing(Identity::value));
    for (var asset : members) {
      var devices = new TreeMap<String, List<Identity>>();
      content.bindings().get(asset).forEach((role, binding) -> {
        if (!stream.ref().equals(binding.stream())) throw new IllegalArgumentException("STREAM_MISMATCH");
        devices.computeIfAbsent(binding.point().deviceId().value(), id -> new ArrayList<>())
            .add(content.componentRoles().get(role).pointCode());
      });
      var inputs = devices.entrySet().stream().map(entry -> new IngressBranch.Input(
          new IngressBranch.Lane(storage.sourcePartition(), new Identity(entry.getKey())), entry.getValue())).toList();
      branches.add(new IngressBranch(stream.ref(), asset, asset, RuntimeWindow.Policy.TIMELY,
          RuntimeWindow.ProgressSource.NONE, 0, storage.validMillis(), inputs));
    }
    var ingress = new Partition(space, run, version, new Identity("channel-ingress"), source.partitionId());
    return SharedIngress.Subscription.timed(new SharedIngress.Key(stream, snapshot.ref().contentDigest(), run),
        ingress, Map.of(storage.sourcePartition(), storage.startOffset()), source.stageId(), branches);
  }

  /** 仅允许平台追加时间作为首次接收证明。读取的原记录在独立入口日志接管后才可派发。 */
  record Inlet(IngressRun ingress, SharedIngress.Subscription subscription,
                       PartitionJournal journal, Permit permit) {}

  private Inlet attach(RuntimeSamplingStage stage) {
    var id = RuntimeSamplingStage.address(stage.partition());
    var subscription = subscription(id);
    var writer = start.writers().stream().filter(row -> row.origin().partition().equals(stage.partition()))
        .findFirst().orElseThrow();
    var permit = permit(subscription.ingress().stageId().value(), run, writer);
    // current 在同一槽内核对已安装头，并经 RuntimeAccess 回调控制端。每次读取和提交仍分别核权。
    Runnable check = stage::current;
    long opening = System.nanoTime();
    var journal = auxiliary(permit, subscription.start(), subscription.version(), check);
    ingressNanos += System.nanoTime() - opening;
    var ingress = new IngressRun(subscription, routes, (actual, owner) -> {
      if (!actual.equals(subscription) || !owner.equals(permit)) throw new SecurityException("INGRESS_DENIED");
      check.run();
    }, permit, journal, (s, p, c) -> { throw new SecurityException("CONTROL_DENIED"); }, Clock.systemUTC());
    var segment = start.segment();
    if (previous != null && !previous.ingress().equals(journal.recoveryHead(permit))
        || segment != null && ingress.next().get(storage.sourcePartition()) != segment.from())
      throw new IllegalStateException("CHANNEL_PREFIX_MISMATCH");
    stage.connect(ingress, snapshot);
    return new Inlet(ingress, subscription, journal, permit);
  }

  private long consume(RuntimeSamplingStage stage) {
    var inlet = attach(stage);
    var ingress = inlet.ingress();
    var subscription = inlet.subscription();
    var journal = inlet.journal();
    var permit = inlet.permit();
    var segment = start.segment();
    long reading = System.nanoTime();
    try (var reader = new SharedKafkaReader(local.kafka(), storage.sourceTopic(), subscription.key(), 1048576,
        SharedKafkaReader.FirstReceipt.platformAppendTime())) {
      // 已知积压先在原日志消化。按实际 Kafka 位点截断，不能用条数换算稀疏 offset。
      for (int i = 0; i < storage.maxRecords() && (segment == null || !segment.drain()); i++) {
        var request = ingress.request(storage.sourcePartition());
        if (segment != null && request.cursor().from() >= storage.endOffsetExclusive()) break;
        requireStorage(0);
        var read = reader.poll(request, Duration.ofSeconds(5));
        if (read.isEmpty() || segment != null && read.get().offset() >= storage.endOffsetExclusive()) break;
        long committing = System.nanoTime();
        if (!request.commit(read.get(), this::retain)) throw new IllegalStateException("INGRESS_NOT_COMMITTED");
        commitNanos += System.nanoTime() - committing;
      }
    }
    pollNanos = System.nanoTime() - reading - commitNanos;
    for (var branch : subscription.branches()) {
      var status = ingress.status(branch.branchId());
      for (var row : status.positions())
        positions.add(new SamplingChannel.Lane(branch.branchId().value(), row.lane().partition(),
            row.lane().device().value(), row.next(), row.firstReceivedAtMillis(), row.progressMillis(),
            row.idle(), status.blocking().contains(row.lane())));
    }
    ingressHead = journal.recoveryHead(permit);
    return ingress.next().get(storage.sourcePartition());
  }

  private int deliver() {
    int unresolved = 0;
    for (var entry : sinks.entrySet()) {
      var binding = lanes.get(entry.getKey());
      var delivery = binding.delivery();
      var target = entry.getValue();
      for (int i = 0; i < 128; i++) {
        // 重开时未决项已在交付日志恢复。只能 GET 原尝试，未查明前不能再领新责任。
        if (delivery.status(target).unknown() != 0) {
          var lookup = delivery.poll(target, TargetDelivery.Operation.LOOKUP);
          if (lookup.isEmpty() || delivery.status(target).unknown() != 0) break;
          continue;
        }
        var result = delivery.poll(target, TargetDelivery.Operation.SEND);
        if (result.isEmpty()) break;
        if (delivery.status(target).unknown() != 0) {
          // 未知时只查原尝试，严禁更换请求重发。
          var found = delivery.poll(target, TargetDelivery.Operation.LOOKUP);
          if (found.isEmpty() || !found.get().attempt().equals(result.get().attempt())
              || delivery.status(target).unknown() != 0) break;
        }
      }
      unresolved += delivery.backlog().items();
    }
    return unresolved;
  }

  private List<String> subscribed() {
    var values = new ArrayList<String>();
    var before = subscriber.receipt(point.stream());
    long confirmed = before.progress().confirmed();
    var progress = subscriber.poll(point.stream(), 128);
    var receipt = subscriber.receipt(point.stream());
    if (!progress.equals(receipt.progress())) throw new IllegalStateException("POINT_GAP");
    for (long n = before.consumer().commitSeq() + 1; n <= receipt.consumer().commitSeq(); n++)
      for (var step : consumer.committed(n).steps())
        for (var message : step.downstream()) {
          var event = WorkerPreparationCodec.read(PartitionUpdate.decode(message.payload()), PointEvent.class);
          if (event.position() != confirmed + values.size() + 1 || !event.point().equals(progress.route().point()))
            throw new IllegalStateException("POINT_GAP");
          values.add(event.value());
        }
    if (progress.confirmed() != confirmed + values.size() || progress.confirmed() != progress.head()) throw new IllegalStateException("POINT_GAP");
    return List.copyOf(values);
  }

  /** 只投影同一已提交头的原帧与原交付。跨帧累计值从独立交付日志读取。 */
  private Stage measure(RuntimeSamplingStage stage) {
    var owner = stage.current();
    var head = owner.head();
    long next = owner.nextPositions().get(new Identity("input"));
    if (head.commitSeq() == 0) return new Stage(head, next, null);
    var key = RuntimeSamplingStage.address(head.partition());
    var lane = lanes.get(key);
    var codec = new io.gewu.platform.json.RuntimeJsonCodec();
    var frame = codec.write(lane.journal().committed(head));
    var target = sinks.get(key);
    if (target == null) return new Stage(head, next,
        new Evidence(frame, null, null, 0, 0, 0, 0, 0, List.of(), probe.detail(head)));
    var receipts = lane.receipts();
    // 周期节点尚未到期时可能已扫描多帧但没有产生交付责任，不可按未出现的绑定查逐笔索引。
    var scanned = receipts.scanned();
    var status = lane.delivery().status(target);
    // 末帧的责任在索引尾部，不能只查整个运行的前 128 项。
    int skip = Math.toIntExact(Math.max(0, status.confirmed() + status.backlog().items() - 128));
    var items = receipts.bindings().contains(target) ? receipts.items(target, skip, 128)
        : List.<DeliveryJournal.Item>of();
    var attempts = items.stream()
        .filter(item -> item.responsibility().position().committed().equals(head))
        .flatMap(item -> item.attempts().stream()).map(item -> codec.write(item.delivery())).toList();
    return new Stage(head, next, new Evidence(frame, target.targetId().value(), target.bindingVersion().value(),
        scanned.commitSeq(), status.backlog().items(), status.inFlight().items(),
        status.unknown(), status.confirmed(), attempts, probe.detail(head)));
  }

  /** 物理分区按实际计算布局在入口后分配。另领辅助写权，不复用入口或交付的许可。 */
  private ResidentValidity validity(Inlet inlet) {
    if (validity == null) return null;
    var writer = start.writers().stream().filter(row ->
        row.origin().partition().stageId().value().equals(validity.stage())).findFirst().orElseThrow();
    var owner = permit("channel-validity", run, writer);
    var origin = new PartitionCommit.Boundary(owner.partition(), 0, 0, PlanningFingerprint.of(
        "sampling-validity-origin-v1", List.of(start.originDigest().value(), validity.snapshot(), validity.source(),
            validity.relation(), validity.stage(), Long.toString(validity.age()))));
    Runnable authorized = () -> session.checkValidity(start);
    authorized.run();
    var log = auxiliary(owner, origin, new Identity("sampling-validity-v1"), authorized);
    var binding = lanes.get(RuntimeSamplingStage.address(writer.origin().partition()));
    var prefix = new ValidityPrefix(validity, inlet, binding, storage.sourcePartition());
    return new ResidentValidity(start, prefix, owner, log,
        previous == null ? null : Objects.requireNonNull(previous.validity()), authorized, this::retain);
  }

  private ResidentSampling resident;

  boolean serve(ResidentJob job) throws Exception {
    probe.trackHeads(job.trace());
    for (var writer : start.writers()) bind(writer);
    var stages = session.activate(start.receipt(), lanes.values()).runtimeStages();
    Inlet inlet = null;
    for (var stage : stages) {
      stage.observe(probe);
      if (stage.role() == ExecutionPlan.Role.SOURCE) {
        if (inlet != null) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
        inlet = attach(stage);
      } else {
        var sources = routes.sources(RuntimeSamplingStage.address(stage.partition()));
        stage.connect(sources.stream().map(lanes::get).toList());
      }
    }
    if (inlet == null) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
    var reader = own(new SharedKafkaReader(local.kafka(), storage.sourceTopic(), inlet.subscription().key(),
        1048576, SharedKafkaReader.FirstReceipt.platformAppendTime()));
    resident = new ResidentSampling(start, job, probe, inlet, reader, stages, sinks, lanes, subscriber,
        point, this::retain, () -> requireStorage(0), validity(inlet));
    return resident.run();
  }

  void lastKnown() {
    if (resident != null) resident.lastKnown();
  }

  Checkpoint freeze(boolean complete) {
    return resident.freeze(complete);
  }

  Result run() throws Exception {
    try (var cost = SamplingCost.begin()) {
      return run(cost);
    }
  }

  private Result run(SamplingCost cost) throws Exception {
    long started = probe.begin();
    long binding = System.nanoTime();
    for (var writer : start.writers()) bind(writer);
    long activating = System.nanoTime();
    var stages = session.activate(start.receipt(), lanes.values()).runtimeStages();
    long activated = System.nanoTime();
    long nextOffset = -1;
    int quantum = storage.maxRecords();
    for (var stage : stages) {
      stage.observe(probe);
      if (stage.role() == ExecutionPlan.Role.SOURCE) {
        if (nextOffset >= 0) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
        nextOffset = consume(stage);
      } else {
        var sources = routes.sources(RuntimeSamplingStage.address(stage.partition()));
        if (sources.size() != 1) quantum = 1;
        stage.connect(sources.stream().map(lanes::get).toList());
      }
    }
    if (nextOffset < 0) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
    long prepareCalls = cost.calls();
    long prepareControl = cost.callbackUs();
    long executing = System.nanoTime();
    long through = System.currentTimeMillis();
    boolean advanced;
    int budget = 128 * stages.size();
    boolean drain = start.segment() != null && start.segment().drain();
    do {
      if (drain) break;
      advanced = false;
      // 单前驱链可在本轮原报上限内批量交接，每帧仍独立核权、提交和领取。
      // 多路归并和带发布定时器的目标保持逐帧轮转，不能按批量重排同一键的回调。
      for (var stage : stages) {
        int limit = stage.role() == ExecutionPlan.Role.SINK ? 1 : quantum;
        for (int i = 0; i < limit && stage.advance(through).isPresent(); i++) {
          if (--budget < 0) throw new IllegalStateException("CHANNEL_BUDGET_REACHED");
          advanced = true;
        }
      }
    } while (advanced);
    // 计算停稳后按本次绑定开放交付索引，不能把已交接条数充作目标积压。
    sinks.forEach((id, target) -> probe.delivery(target, lanes.get(id).delivery()));
    long executingCalls = cost.calls() - prepareCalls;
    long executeControl = cost.callbackUs() - prepareControl;
    long delivering = System.nanoTime();
    int unresolved = deliver();
    var values = subscriber == null ? List.<String>of() : subscribed();
    var heads = stages.stream().map(this::measure).toList();
    long measured = System.nanoTime();
    // 绑定和接管、计算、外发和订阅分别核时，队列年龄始终由原件交接时刻给出。
    org.slf4j.LoggerFactory.getLogger(getClass()).info(
        "sampling-pump run={} prepareUs={} executeUs={} deliveryAndReadbackUs={}"
            + " runtimeOpenUs={} deliveryOpenUs={} pointUs={} activateUs={} ingressOpenUs={} pollUs={} commitUs={}"
            + " opens={} replayUs={} fenceUs={} prefixUs={} prepareCalls={} prepareControlUs={}"
            + " executeCalls={} executeControlUs={} calls={} controlUs={} segment={}{}",
        run.value(), (executing - binding) / 1000, (delivering - executing) / 1000, (measured - delivering) / 1000,
        runtimeNanos / 1000, deliveryNanos / 1000, pointNanos / 1000, (activated - activating) / 1000,
        ingressNanos / 1000, pollNanos / 1000, commitNanos / 1000,
        cost.opens(), cost.replayUs(), cost.fenceUs(), cost.prefixUs(), prepareCalls, prepareControl,
        executingCalls, executeControl, cost.calls(), cost.callbackUs(),
        start.segment() == null ? 0 : start.segment().number(), cost.breakdown());
    return new Result(digest(), nextOffset, heads, List.copyOf(effects),
        subscriber == null ? null : (long) values.size(), values, unresolved, started, System.currentTimeMillis(),
        List.copyOf(positions));
  }
}
