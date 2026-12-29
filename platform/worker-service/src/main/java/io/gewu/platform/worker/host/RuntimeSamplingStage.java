package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.TargetDelivery;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.*;
import java.util.*;

/**
 * 由宿主调度的一次一帧分区会话。只有已确认头可驱动下一次回调，未知时连同交付预留一起封存。
 * 输入按本分区的接管序号推进，来源 Kafka 位置或上游完整引用另随原文保管，不把轮询次数当成位点。
 */
public final class RuntimeSamplingStage {
  /** 日志和端点均由外层会话持有。打开前须完成原尝试查证和新代隔离，交付另核独立租约。 */
  public record Binding(RuntimeJournal journal, RuntimeArchive archive, DeliveryJournal receipts,
                        TargetDelivery delivery) {
    public Binding {
      List.of(journal, archive);
      if ((delivery == null) != (receipts == null)) throw new IllegalArgumentException("GRAPH_DELIVERY_MISMATCH");
    }
  }

  /** 当前会话的已接管整报。调用方每次读取须核实读权、分区、冻结分支及接管序号，空值仅表示尚无输入。 */
  @FunctionalInterface public interface Source {
    Optional<BranchTimeline.Frame> read(Partition target, long position);
  }

  private record Accepted(Event event, Transfer transfer, Binding upstream) {}

  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private final Binding binding;
  private final SamplingKernel kernel;
  private final PartitionRoutes routes;
  private final SamplingFrame frames;
  private final Partition partition;
  private final Identity channel;
  private final Map<Partition, Binding> upstream = new LinkedHashMap<>();
  private Authority installed;
  private SamplingFrame.Image image;
  private Source source;
  private SamplingProbe probe;
  private boolean connected;
  private boolean stopped;

  void observe(SamplingProbe probe) {
    this.probe = probe;
    probe.attach(installed);
  }

  static PartitionCommit.Partition address(Partition p) {
    return new PartitionCommit.Partition(p.spaceId(), p.runScope(), p.version(), p.stageId(), p.partitionId());
  }

  RuntimeSamplingStage(Binding binding, SamplingKernel kernel, PartitionRoutes routes, PackageDigest base) {
    this.binding = binding;
    this.kernel = kernel;
    this.routes = routes;
    installed = binding.journal().current();
    partition = installed.head().partition();
    if (!address(partition).equals(kernel.id) || installed.nextPositions().size() != 1
        || installed.permitId() == null || installed.unresolved() != null
        || (role() == Role.SINK) != (binding.delivery() != null))
      throw new IllegalArgumentException("GRAPH_AUTHORITY_MISMATCH");

    channel = installed.nextPositions().keySet().iterator().next();
    frames = new SamplingFrame(kernel, partition, base, routes.plan(PartitionRoutes.Scope.of(kernel.id)),
        binding.archive());
    image = frames.restore(installed, binding.journal());
    if (binding.delivery() != null) {
      kernel.topology.requireSink(binding, partition);
      catchUp();
    }
    current();
  }

  /** 丢失计算确认或扫描回执后，先按原引用补齐交付前缀，不重做业务计算。 */
  private void catchUp() {
    var receipts = binding.receipts();
    receipts.requireWriter();
    var scanned = receipts.scanned();
    if (!partition.equals(scanned.partition()) || scanned.commitSeq() > installed.head().commitSeq())
      throw new IllegalStateException("GRAPH_DELIVERY_MISMATCH");
    while (scanned.commitSeq() < installed.head().commitSeq()) {
      var ref = binding.journal().reference(Math.incrementExact(scanned.commitSeq()));
      scan(ref);
      scanned = receipts.scanned();
    }
    if (!installed.head().equals(scanned) || receipts.unresolved() != null || binding.delivery().reserved() != null)
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
  }

  private void scan(Boundary ref) {
    if (binding.delivery().scan(ref) != Decision.RESTORE_COMMITTED || !binding.receipts().scanned().equals(ref))
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
  }

  public Partition partition() { return partition; }
  public Role role() { return kernel.role(); }

  public synchronized Authority current() {
    if (stopped || !installed.equals(binding.journal().current()))
      throw new IllegalStateException("GRAPH_REOPEN_REQUIRED");
    return installed;
  }

  public synchronized void connect(IngressRun ingress, MultiRoleSnapshot assets) {
    ingress.requireTarget(kernel.id);
    connect((target, position) -> ingress.input(address(target), position)
        .map(item -> BranchTimeline.Frame.decode(item.source())), assets);
  }

  public synchronized void connect(Source input, MultiRoleSnapshot assets) {
    current();
    if (connected) throw new IllegalStateException("GRAPH_ALREADY_BOUND");
    kernel.attach(assets);
    source = Objects.requireNonNull(input);
    connected = true;
  }

  /** 全部真实上游都要在场。沿各自日志顺序扫描，分区间的接管次序由下游帧和各来源游标共同固定。 */
  public synchronized void connect(Collection<Binding> inputs) {
    current();
    if (connected || role() == Role.SOURCE) throw new IllegalStateException("GRAPH_INBOX_MISMATCH");
    var expected = new HashSet<>(routes.sources(kernel.id));
    var ordered = new TreeMap<Partition, Binding>(Comparator.comparing((Partition p) -> p.stageId().value())
        .thenComparing(p -> p.partitionId().value()));
    for (var input : inputs) {
      var id = input.journal().current().head().partition();
      if (!expected.remove(address(id))) throw new IllegalArgumentException("GRAPH_INBOX_MISMATCH");
      ordered.put(id, input);
    }
    if (!expected.isEmpty() || ordered.isEmpty() && !kernel.keys().isEmpty()
        || !ordered.keySet().containsAll(image.cursors().keySet()))
      throw new IllegalArgumentException("GRAPH_INBOX_MISMATCH");
    image.cursors().forEach((id, ref) -> {
      if (ordered.get(id).journal().lookup(ref).outcome() != Outcome.COMMITTED)
        throw new IllegalStateException("GRAPH_UPSTREAM_GAP");
    });
    upstream.putAll(ordered);
    connected = true;
  }

  private Accepted read(long position) {
    if (source != null) {
      return source.read(partition, position).map(frame -> {
        if (frame.action() != BranchTimeline.Action.DATA) throw new IllegalArgumentException("GRAPH_TIMELY_DATA_REQUIRED");
        var reading = frame.reading();
        if (!reading.branchId().equals(frame.branchId()) || reading.takeoverSeq() != frame.takeoverSeq())
          throw new IllegalArgumentException("GRAPH_REPORT_CONFLICT");
        var bytes = WorkerPreparationCodec.write(frame).getBytes(UTF_8);
        return new Accepted(SamplingTopology.event(position, frame.sample(), bytes), null, null);
      }).orElse(null);
    }

    Accepted next = null;
    for (var entry : upstream.entrySet()) {
      var candidate = read(entry.getValue(), image.cursors().get(entry.getKey()), position);
      if (candidate != null && (next == null
          || kernel.topology.clock(candidate.event()) < kernel.topology.clock(next.event())))
        next = candidate;
    }
    return next;
  }

  private Accepted read(Binding input, Boundary cursor, long position) {
    var journal = input.journal();
    Boundary through = null;
    do {
      // 同一来源只扫到初次观察的头。跳过其它目的帧后，下一帧仍独立核权。
      var read = journal.readAfter(cursor, through);
      if (read.isEmpty()) return null;
      var row = read.get();
      through = row.through();
      var ref = row.proof().requested();
      var frame = row.frame();
      frames.layout.requireFrame(frame);
      Transfer found = null;
      for (int i = 0; i < frame.handoffs().size(); i++) {
        var route = frame.handoffs().get(i);
        if (!route.destinationStage().equals(partition.stageId())
            || !route.destinationPartition().equals(partition.partitionId())) continue;
        // 此路径每次回调对同一目的只交接一份整报。不能吞掉来自其他写入器的第二份责任。
        if (found != null) throw new IllegalStateException("GRAPH_AMBIGUOUS_HANDOFF");
        found = CODEC.transfer(frame, journal.lookup(ref), i);
      }
      if (found != null) {
        var bytes = input.archive().read(found.route().payloadDigest());
        var calculation = frame.calculations().get(found.route().calculationIndex());
        var event = kernel.topology.transferred(position, found, calculation, bytes);
        return new Accepted(event, found, input);
      }
      cursor = ref;
    } while (!cursor.equals(through));
    return null;
  }

  /** 由宿主在自己的有界执行池轮询。每个分区独立串行，慢目标由交付池另行 poll。 */
  public synchronized Optional<Boundary> advance(long nowMillis) {
    var before = current();
    if (!connected) throw new IllegalStateException("GRAPH_SOURCE_REQUIRED");
    long position = before.nextPositions().get(channel);
    var accepted = read(position);
    var next = image.state().next;
    boolean timer = next != null && next.at() <= nowMillis
        && (accepted == null || kernel.topology.clock(accepted.event()) > next.at());
    if (!timer && accepted == null) return Optional.empty();

    var event = timer ? kernel.timer(position, next) : accepted.event();
    current();
    if (probe != null && !timer && accepted.transfer() != null) probe.dequeue(accepted.transfer());
    var work = kernel.evaluate(image.state(), event, partition);
    var inputs = new ArrayList<Input>();
    var cursors = new HashMap<>(image.cursors());
    PackageDigest receipt = null;
    if (!timer) {
      // 回调期间可能已撤权。只认可同一来源、原位置、原摘要的接管证据。
      if (accepted.upstream() != null) {
        var ref = accepted.transfer().upstream();
        if (accepted.upstream().journal().lookup(ref).outcome() != Outcome.COMMITTED)
          throw new IllegalStateException("GRAPH_UPSTREAM_GAP");
        cursors.put(ref.partition(), ref);
      } else if (!accepted.equals(read(position))) {
        throw new IllegalStateException("GRAPH_SOURCE_CONFLICT");
      }
      var raw = PartitionUpdate.decode(event.source());
      receipt = PackageDigest.ofBytes(raw);
      binding.archive().retain(receipt, raw);
      var bytes = (accepted.transfer() == null ? new SamplingEventJsonCodec().writeEvent(work.reading().sample())
          : CODEC.write(accepted.transfer())).getBytes(UTF_8);
      var digest = PackageDigest.ofBytes(bytes);
      binding.archive().retain(digest, bytes);
      inputs.add(new Input(channel, position, Math.incrementExact(position), digest));
    }

    var candidate = new SamplingFrame.Image(work.state(), Map.copyOf(cursors), receipt);
    var state = frames.encode(candidate);
    var frame = frames.prepare(before, image.state(), work, state, inputs);
    if (role() == Role.SOURCE) CODEC.requireSample(frame, 0, 0, work.reading().sample());
    current();
    if (binding.delivery() != null) {
      binding.receipts().requireWriter();
      binding.delivery().reserve(frame, before);
    }

    // 任何未知结果都要求隔离写者并按原意向重开。不得用下一次轮询代替原尝试查证。
    stopped = true;
    long submitting = System.currentTimeMillis();
    var after = binding.journal().append(frame, state, target -> binding.archive().read(target.payloadDigest()));
    if (probe != null) probe.submitted(after, submitting);
    if (binding.delivery() != null) scan(after.head());
    installed = after;
    image = candidate;
    stopped = false;
    if (probe != null) {
      var sourceFrame = role() == Role.SOURCE ? BranchTimeline.Frame.decode(event.source()) : null;
      probe.committed(after, frame, work, sourceFrame, role());
    }
    return Optional.of(after.head());
  }

  synchronized void stop() { stopped = true; }
}
