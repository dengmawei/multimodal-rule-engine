package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import java.util.*;
import java.util.function.Function;
import static java.nio.charset.StandardCharsets.UTF_8;

/** v2 计算分区单写者。先保管正文和控制库意向，再写 Kafka，结果未知必须隔离旧事务后查回原摘要。 */
public final class RuntimeJournal implements AutoCloseable {
  public interface Access {
    void check(Authority owner);
    void reserve(Authority owner, RuntimeCommit frame);
    void settle(Authority owner, Lookup result);
  }

  private final RuntimeJsonCodec codec = new RuntimeJsonCodec();
  private final KafkaBatchLog log;
  private final Access access;
  private final RuntimeArchive archive;
  private final Boundary start;
  private final Map<Long, Boundary> index = new HashMap<>();
  private Authority current;
  private boolean stopped;

  /** origin 是该物理日志的冻结起点。owner 为控制库最后已确认头，pending 只可来自原意向。 */
  public RuntimeJournal(Map<String, Object> settings, KafkaBatchLog.Binding binding,
                        RuntimeArchive archive, Access access, Authority origin,
                        Authority owner, Boundary pending) {
    this.archive = archive;
    this.start = origin.head();
    this.access = access;
    this.log = new KafkaBatchLog(settings, binding);
    if (origin.unresolved() != null || owner.unresolved() != null || owner.permitId() == null
        || !origin.head().partition().equals(owner.head().partition())
        || !origin.stateFormat().equals(owner.stateFormat())
        || pending != null && (!pending.partition().equals(owner.head().partition())
            || pending.commitSeq() != owner.head().commitSeq() + 1 || pending.ownerEpoch() != owner.ownerEpoch()))
      throw new IllegalArgumentException("JOURNAL_OWNER_INVALID");

    current = origin;
    try {
      access.check(owner);
      log.replayRecords(bytes -> {
        var frame = codec.read(new String(bytes, UTF_8), RuntimeCommit.class);
        if (!Arrays.equals(bytes, codec.write(frame).getBytes(UTF_8)))
          throw new IllegalStateException("JOURNAL_NON_CANONICAL");
        if (frame.ownerEpoch() > owner.ownerEpoch()
            || frame.ownerEpoch() == owner.ownerEpoch() && !owner.permitId().equals(frame.permitId())
            || current.head().ownerEpoch() == frame.ownerEpoch() && !frame.permitId().equals(current.permitId()))
          throw new IllegalStateException("JOURNAL_PERMIT_CONFLICT");
        if (frame.commitSeq() > owner.head().commitSeq()) {
          requireHead(owner);
          if (!codec.reference(frame).equals(pending)) throw new IllegalStateException("UNREGISTERED_COMMIT");
        }

        frame.requireAppend(new Authority(current.head(), frame.ownerEpoch(), frame.permitId(),
            current.nextPositions(), current.stateFormat(), null));
        verifyContent(frame);
        install(frame, bytes);
      });
      access.check(owner);
      boolean found = current.head().equals(pending);
      if (!found) requireHead(owner);
      if (pending != null) access.settle(owner, new Lookup(2, pending,
          found ? Outcome.COMMITTED : Outcome.NOT_COMMITTED));
      if (!found) current = owner;
      access.check(current);
    } catch (RuntimeException failure) {
      close();
      throw failure;
    }
  }

  private void requireHead(Authority owner) {
    if (!current.head().equals(owner.head()) || !current.nextPositions().equals(owner.nextPositions()))
      throw new IllegalStateException("JOURNAL_HEAD_MISMATCH");
  }

  private void verifyContent(RuntimeCommit frame) {
    archive.read(frame.stateDigest());
    for (var calc : frame.calculations())
      for (var result : calc.results())
        for (var target : result.targets()) archive.read(target.payloadDigest());
    for (var handoff : frame.handoffs()) archive.read(handoff.payloadDigest());
  }

  private void install(RuntimeCommit frame, byte[] bytes) {
    var head = codec.reference(frame);
    archive.retain(head.frameDigest(), bytes);
    var positions = new HashMap<>(current.nextPositions());
    frame.inputs().forEach(input -> positions.put(input.channelId(), input.nextPosition()));
    current = new Authority(head, frame.ownerEpoch(), frame.permitId(), positions, frame.stateFormat(), null);
    index.put(head.commitSeq(), head);
  }

  boolean belongsTo(RuntimeAccess access) { return this.access == access; }

  /** 禁止用其他命令的日志、旧原点或临时授权回调激活正式预留。 */
  public synchronized void requireSession(Receipt receipt, RuntimeAccess.Control control, Boundary origin,
                                          RuntimeArchive expected) {
    if (!(access instanceof RuntimeAccess runtime) || !runtime.matches(receipt, control)
        || !start.equals(origin) || archive != expected)
      throw new SecurityException("PARTITION_DENIED");
    current();
  }

  /** 固定本次计算前沿直至交付核权返回。停领或未决时不向外提供旧头。 */
  synchronized void requireDelivery(RuntimeAccess caller, long epoch, PackageDigest bindings) {
    if (stopped) throw new IllegalStateException("JOURNAL_REOPEN_REQUIRED");
    if (access != caller) throw new SecurityException("PARTITION_DENIED");
    caller.checkCurrentDelivery(current, epoch, bindings);
  }

  public synchronized Authority current() {
    if (stopped) throw new IllegalStateException("JOURNAL_REOPEN_REQUIRED");
    access.check(current);
    return current;
  }

  /** 调用前由冻结计划和交付宿主完成分区及持有额度核验。未查清的同序异文也不能自动重试。 */
  public synchronized Authority append(RuntimeCommit frame, byte[] state, Function<Target, byte[]> payloads) {
    var before = current();
    frame.requireAppend(before);
    var bytes = codec.write(frame).getBytes(UTF_8);
    if (!frame.equals(codec.read(new String(bytes, UTF_8), RuntimeCommit.class)))
      throw new IllegalArgumentException("JOURNAL_ENCODING_MISMATCH");

    archive.retain(frame.stateDigest(), state);
    for (var calc : frame.calculations())
      for (var result : calc.results())
        for (var target : result.targets()) archive.retain(target.payloadDigest(), payloads.apply(target));
    verifyContent(frame);
    var ref = codec.reference(frame);
    archive.retain(ref.frameDigest(), bytes);

    // 登记或提交任一响应未知均废弃会话。不得根据网络异常推断未写入。
    stopped = true;
    access.reserve(before, frame);
    log.appendRuntime(bytes, () -> access.check(before));
    access.settle(before, new Lookup(2, ref, Outcome.COMMITTED));
    install(frame, bytes);
    access.check(current);
    stopped = false;
    return current;
  }

  public synchronized Lookup lookup(Boundary ref) {
    current();
    if (!ref.partition().equals(current.head().partition())) throw new SecurityException("PARTITION_DENIED");
    return new Lookup(2, ref, ref.equals(index.get(ref.commitSeq())) ? Outcome.COMMITTED : Outcome.UNKNOWN);
  }

  /** 仅暴露已回读或已安装的精确引用。下游仍须按引用查证，不能拿序号代替权限或原批证明。 */
  public synchronized Boundary reference(long sequence) {
    current();
    var ref = index.get(sequence);
    if (ref == null) throw new IllegalStateException("JOURNAL_COMMIT_MISSING");
    return ref;
  }

  /** 上界只限制本次扫描范围。提交证明描述这一帧，不能代替下一次读取或转交的核权。 */
  public record Read(Boundary through, Lookup proof, RuntimeCommit frame) {}

  /** 每次最多一帧。持同一把分区锁核权、截取上界、查精确引用并核对归档，不在锁内调用下游。 */
  public synchronized Optional<Read> readAfter(Boundary cursor, Boundary through) {
    var head = current().head();
    var end = through == null ? head : through;
    long position = cursor == null ? start.commitSeq() : cursor.commitSeq();
    if (cursor != null && !cursor.equals(index.get(position))
        || !end.equals(head) && !end.equals(index.get(end.commitSeq()))
        || position > end.commitSeq() || end.commitSeq() > head.commitSeq())
      throw new IllegalStateException("JOURNAL_PREFIX_MISMATCH");
    if (position == end.commitSeq()) return Optional.empty();

    var ref = index.get(position + 1);
    if (ref == null || !ref.partition().equals(head.partition()) || ref.commitSeq() != position + 1)
      throw new IllegalStateException("JOURNAL_COMMIT_MISSING");
    var frame = readFrame(ref);
    return Optional.of(new Read(end, new Lookup(2, ref, Outcome.COMMITTED), frame));
  }

  public synchronized RuntimeCommit committed(Boundary ref) {
    if (lookup(ref).outcome() != Outcome.COMMITTED) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    return readFrame(ref);
  }

  private RuntimeCommit readFrame(Boundary ref) {
    var frame = codec.read(new String(archive.read(ref.frameDigest()), UTF_8), RuntimeCommit.class);
    if (!codec.reference(frame).equals(ref)) throw new IllegalStateException("JOURNAL_CONTENT_MISMATCH");
    return frame;
  }

  @Override public synchronized void close() {
    stopped = true;
    log.close();
  }
}
