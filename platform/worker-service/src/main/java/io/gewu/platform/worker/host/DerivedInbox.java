package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Action;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import io.gewu.platform.worker.ingress.BranchTimeline.Position;
import java.util.*;
import java.util.function.Consumer;

/**
 * 单条受管派生边的接管日志。来自上游已确认原批的输出和可信截止标记共用一个连续顺序。
 * 计算日志、接管日志和消费日志独立持权。重开时按原边界核对原件，不以当前时钟改写首次接管。
 */
public final class DerivedInbox implements IngressTarget.Source, java.util.function.Function<Frame, List<InputEvent>> {
  public static final Identity VERSION = new Identity("derived-inbox-v1");
  public enum Progress { EMPTY, SCANNED, RECORDED }

  /** 证明正文由控制侧保管。授权方须核实冻结边、上游前缀、时效策略、封闭值与摘要。 */
  public record Seal(Boundary producerHead, long through, PackageDigest proof) {
    public Seal { List.of(producerHead, proof); }
  }
  public interface Authority {
    void requireAccess(ManagedExchange.Grant grant, Permit producer, Permit inbox);
    void requireSeal(ManagedExchange.Grant grant, Seal seal);
  }

  public record Origin(Boundary batch, long epoch, int step, int message, StageInput item) {}
  public record Evidence(Origin origin, EventRecord original, long sequence, long takenAtMillis, Seal priorSeal) {}
  private record Receipt(Origin origin, Seal seal, long takenAtMillis) {}
  private record Accepted(Event event, Frame frame, InputEvent input, Evidence evidence) {}

  private final ManagedExchange edge;
  private final IngressBranch branch;
  private final StageInbox.Upstream source;
  private final Permit owner;
  private final PartitionJournal journal;
  private final Authority authority;
  private final List<Accepted> history = Collections.synchronizedList(new ArrayList<>());
  private final ArrayDeque<Origin> queued = new ArrayDeque<>();
  private final Set<Identity> consumed = new HashSet<>();
  private Boundary scanned;
  private Boundary head;
  private Seal prior;
  private volatile boolean stopped;

  /** 只有没有未决尝试时才可传空。明确未提交也必须沿用原接管顺序、原时与截止证明。 */
  public DerivedInbox(ManagedExchange edge, StageInbox.Upstream source, Permit owner,
                      PartitionJournal journal, Authority authority, Optional<PartitionBatch> retained,
                      Consumer<PartitionBatch> retain) {
    this.edge = edge;
    this.source = source;
    this.owner = owner;
    this.journal = journal;
    this.authority = authority;
    branch = edge.grant().branch();
    scanned = edge.producerStart();
    head = edge.inboxStart(owner.partition());
    if (!scanned.equals(source.journal().start()) || !scanned.partition().equals(source.owner().partition())
        || !head.equals(journal.start()) || !VERSION.equals(journal.stateVersion()))
      throw new IllegalArgumentException("DERIVED_JOURNAL_MISMATCH");
    requireAccess();
    var end = journal.recoveryHead(owner);
    var pending = retained.map(batch -> journal.lookup(batch.reference()).outcome()).orElse(Outcome.COMMITTED);
    if (pending == Outcome.UNKNOWN) throw new IllegalStateException("DERIVED_QUERY_REQUIRED");

    while (head.commitSeq() < end.commitSeq()) replay(journal.committed(head.commitSeq() + 1), false, retain);
    if (!end.equals(head)) throw new IllegalStateException("DERIVED_HEAD_CONFLICT");
    if (pending == Outcome.NOT_COMMITTED) replay(retained.orElseThrow(), true, retain);
  }

  private void replay(PartitionBatch batch, boolean retry, Consumer<PartitionBatch> retain) {
    if (!batch.predecessor().equals(head) || batch.steps().size() != 1 || !VERSION.equals(batch.stateVersion()))
      throw new IllegalStateException("DERIVED_REPLAY_CONFLICT");
    var step = batch.steps().get(0);
    var receipt = WorkerPreparationCodec.read(PartitionUpdate.decode(step.source()), Receipt.class);
    var target = receipt.origin() == null ? receipt.seal().producerHead() : receipt.origin().batch();
    while (scanned.commitSeq() < target.commitSeq() && queued.isEmpty())
      if (!scan()) throw new IllegalStateException("DERIVED_SOURCE_GAP");
    var accepted = project(receipt);
    if (!step.equals(step(accepted))) throw new IllegalStateException("DERIVED_REPLAY_CONFLICT");
    if (retry) append(receipt, retain);
    else install(receipt, accepted, batch.reference().result());
  }

  /** 一轮最多扫描一个已提交批，不接受调用方提交的原件、来源 trace 或自选序号。 */
  private boolean scan() {
    if (scanned.equals(source.journal().recoveryHead(source.owner()))) return false;
    var batch = source.journal().committed(scanned.commitSeq() + 1);
    if (!scanned.equals(batch.predecessor()) || !batch.writer().partition().equals(edge.grant().producer()))
      throw new IllegalStateException("DERIVED_SOURCE_GAP");
    var boundary = batch.reference().result();
    var target = edge.grant().consumer();
    for (int i = 0; i < batch.steps().size(); i++) {
      var step = batch.steps().get(i);
      if (!step.trigger().groupId().equals(branch.subject())) continue;
      for (int j = 0; j < step.downstream().size(); j++) {
        var message = step.downstream().get(j);
        if (target.stageId().equals(message.stage()) && target.partitionId().equals(message.partition()))
          queued.add(new Origin(boundary, batch.writer().ownerEpoch(), i, j, message));
      }
    }
    scanned = boundary;
    return true;
  }

  public synchronized Progress advance(long takenAtMillis, Consumer<PartitionBatch> retain) {
    requireAccess();
    if (queued.isEmpty() && !scan()) return Progress.EMPTY;
    if (queued.isEmpty()) return Progress.SCANNED;
    append(new Receipt(queued.getFirst(), null, takenAtMillis), retain);
    return Progress.RECORDED;
  }

  /** 截止单独占接管位置。不以队列空闲、空轮询或者本机时钟替代上游进度证明。 */
  public synchronized void seal(Seal seal, long recordedAtMillis, Consumer<PartitionBatch> retain) {
    requireAccess();
    if (!source.journal().recoveryHead(source.owner()).equals(seal.producerHead()))
      throw new IllegalStateException("DERIVED_SEAL_PREFIX");
    append(new Receipt(null, seal, recordedAtMillis), retain);
  }

  private Accepted project(Receipt receipt) {
    var at = receipt.takenAtMillis();
    long seq = Math.incrementExact(head.commitSeq());
    if (at < 0 || !history.isEmpty() && history.get(history.size() - 1).frame().recordedAtMillis() > at)
      throw new IllegalArgumentException("DERIVED_CLOCK_REGRESSION");
    var lane = branch.inputs().get(0);
    var payload = PartitionUpdate.encode(WorkerPreparationCodec.write(receipt).getBytes(UTF_8));
    Frame frame;
    InputEvent input = null;
    Evidence evidence = null;
    long offset;
    Identity item;
    if (receipt.origin() != null) {
      var origin = receipt.origin();
      if (!origin.equals(queued.peek()) || receipt.seal() != null || consumed.contains(origin.item().messageId()))
        throw new IllegalStateException("DERIVED_ORIGINAL_CONFLICT");
      var original = edge.verify(origin.item());
      input = edge.deliver(original, at);
      evidence = new Evidence(origin, original, seq, at, prior);
      offset = head.nextPosition();
      item = origin.item().messageId();
      var position = new DataStreamContract.RecordPosition(branch.stream(), lane.lane().partition(), offset);
      var report = new SamplingEvent.Report(position, lane.lane().device(), input.event().eventTime().instant().toEpochMilli(),
          Set.copyOf(lane.points()), PackageDigest.ofBytes(PartitionUpdate.decode(payload)));
      var reading = new Reading(RuntimeMessage.VERSION, branch.branchId(), report, TimeSource.SAMPLE,
          at, at, seq, 0, 0, branch.validForMillis());
      frame = new Frame(branch.branchId(), branch.subject(), Action.DATA, seq, at, payload,
          new RuntimeJsonCodec().write(reading), lane.points(), null, prior == null ? null : prior.through(), null, List.of());
    } else {
      var seal = Objects.requireNonNull(receipt.seal());
      if (!queued.isEmpty() || !scanned.equals(seal.producerHead()) || prior != null && prior.through() >= seal.through())
        throw new IllegalStateException("DERIVED_SEAL_PREFIX");
      authority.requireSeal(edge.grant(), seal);
      boolean strict = branch.policy() == Policy.STRICT;
      Long progress = strict ? seal.through() : null;
      var marker = new Marker(seq, at, strict ? null : seal.through(), progress);
      var position = new Position(lane.lane(), head.nextPosition(), seq, false, progress, null, null, null, at);
      frame = new Frame(branch.branchId(), branch.subject(), strict ? Action.PROGRESS : Action.CUTOFF,
          seq, at, null, null, List.of(), marker, seal.through(), null, List.of(position));
      item = new Identity(seal.proof().value());
      offset = seq;
    }
    var trigger = new Trigger(branch.stream().sourceInstanceId(), lane.lane().partition(), offset, item, branch.subject());
    var event = new Event(head.nextPosition(), Kind.INPUT, trigger, payload);
    return new Accepted(event, frame, input, evidence);
  }

  private Step step(Accepted accepted) {
    var event = accepted.event();
    return new Step(event.position(), Kind.INPUT, event.trigger(), event.source(),
        List.of(), List.of(), List.of(), List.of());
  }

  private void append(Receipt receipt, Consumer<PartitionBatch> retain) {
    var accepted = project(receipt);
    var batch = new PartitionBatch(owner, head, new Identity(UUID.randomUUID().toString()), VERSION, List.of(step(accepted)));
    journal.checkCapacity(batch);
    try {
      retain.accept(batch);
      var decision = journal.submitHandoff(batch, () -> {
        requireAccess();
        if (receipt.seal() != null) authority.requireSeal(edge.grant(), receipt.seal());
      });
      if (decision.outcome() != Outcome.COMMITTED || !decision.attempt().equals(batch.reference()))
        throw new IllegalStateException("DERIVED_QUERY_REQUIRED");
      install(receipt, accepted, decision.attempt().result());
    } catch (RuntimeException | Error failure) {
      stopped = true;
      throw failure;
    }
  }

  private void install(Receipt receipt, Accepted accepted, Boundary result) {
    if (receipt.origin() == null) prior = receipt.seal();
    else consumed.add(queued.removeFirst().item().messageId());
    head = result;
    history.add(accepted);
  }

  /** 只允许对本日志实际接管的原帧解码。缓冲排空及重启沿用同一原件和传输身份。 */
  @Override public List<InputEvent> apply(Frame frame) { return decode(frame); }

  void requireConsumer(RuntimeCommit.Partition partition, io.gewu.platform.sdk.ResolvedNode node) {
    edge.requireConsumer(partition, node);
  }

  public List<InputEvent> decode(Frame frame) {
    requireAccess();
    var row = history.get(Math.toIntExact(frame.takeoverSeq() - 1));
    if (!row.frame().equals(frame) || row.input() == null) throw new IllegalArgumentException("DERIVED_FRAME_CONFLICT");
    return List.of(row.input());
  }

  public Optional<Evidence> evidence(long position) {
    requireAccess();
    return Optional.ofNullable(history.get(Math.toIntExact(position)).evidence());
  }

  @Override public void requireAccess() {
    if (stopped) throw new IllegalStateException("DERIVED_QUERY_REQUIRED");
    authority.requireAccess(edge.grant(), source.owner(), owner);
  }

  @Override public void requireTarget(Partition target) {
    requireAccess();
    if (!edge.grant().consumer().equals(target)) throw new IllegalArgumentException("DERIVED_TARGET_MISMATCH");
  }

  @Override public Optional<Event> input(Partition target, long position) {
    requireTarget(target);
    if (position < 0 || position >= history.size()) return Optional.empty();
    var accepted = history.get(Math.toIntExact(position));
    var event = accepted.event();
    return Optional.of(new Event(position, Kind.INPUT, event.trigger(),
        PartitionUpdate.encode(WorkerPreparationCodec.write(accepted.frame()).getBytes(UTF_8))));
  }

  @Override public void requireAccepted(PartitionBatch batch) {
    requireTarget(batch.writer().partition());
    for (var step : batch.steps()) {
      if (step.kind() == Kind.TIMER) continue;
      var expected = input(batch.writer().partition(), step.position()).orElseThrow();
      if (!step.trigger().equals(expected.trigger()) || !step.source().equals(expected.source()))
        throw new IllegalStateException("DERIVED_CONSUMER_CONFLICT");
    }
  }
}
