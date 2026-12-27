package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/**
 * 一个来源逻辑分区的独立交付日志。宿主按已提交顺序提供原帧，交付写权与计算写权分开。
 * 计算日志和原文仍由宿主保护，本日志只保存可回查的引用和交付决定，不接管网络发送。
 */
public final class DeliveryJournal implements AutoCloseable {
  public interface Access {
    /** 核对当前交付代次、来源和物理日志归属。不可用或已撤权时抛异常。 */
    void requireWriter(long epoch);
    /** 权威查证，只有排除迟到提交后才可返回 NOT_COMMITTED。 */
    Lookup lookup(Boundary original);
    /** 按完整引用读取不可变的已提交原帧，缺失时禁止接管。 */
    RuntimeCommit committed(Boundary original);
    /** 宿主必须核实原请求未生效且已排除迟到写入。没有该能力时未知项只能保持待查。 */
    default void requireExcluded(RuntimeDelivery original, Identity proof) {
      throw new IllegalStateException("DELIVERY_EXCLUSION_UNSUPPORTED");
    }
  }

  public record Binding(Partition partition, Identity nodeId, Identity portId,
                        Identity targetId, Revision bindingVersion) {
    public Binding { List.of(partition, nodeId, portId, targetId, bindingVersion); }
  }

  /** 批内按计算、结果、目标的原数组顺序从零编号，不按目标重新编号。 */
  public record Position(Boundary committed, int ordinal) {}
  public record Responsibility(Position position, Binding binding, BusinessKey key,
                               Identity outputId, Target target, Identity effectId) {}
  public record Attempt(RuntimeDelivery delivery, Identity exclusionProof) {}
  public record Item(Responsibility responsibility, List<Attempt> attempts) {}
  public record Preview(Boundary candidate, List<Responsibility> additions) {}

  /** firstOpen 之前均结清，releaseThrough 只返回可整体结清的计算批，不能用最大回执位置替代。 */
  public record Progress(Boundary scanned, Boundary unresolved, Boundary releaseThrough,
                         Position firstOpen, int pending, int inFlight, long confirmed) {}

  /** 计算检查点只引用独立交付前缀。相同扫描头下的预留、排除与回执仍须逐笔核实。 */
  public record Anchor(long sequence, PackageDigest digest, Boundary scanned,
                       Boundary unresolved, Boundary releaseThrough) {
    public Anchor {
      List.of(digest, scanned, releaseThrough);
      if (sequence < 1 || !releaseThrough.partition().equals(scanned.partition())
          || releaseThrough.commitSeq() > scanned.commitSeq()
          || releaseThrough.commitSeq() == scanned.commitSeq() && !releaseThrough.equals(scanned)
          || unresolved != null && (!unresolved.partition().equals(scanned.partition())
              || unresolved.commitSeq() - 1 != scanned.commitSeq()))
        throw new IllegalArgumentException("DELIVERY_ANCHOR_INVALID");
    }
  }

  enum Kind { GRANT, SCAN, RESERVE, CONFIRM, EXCLUDE }

  /** 信封只存交付代次与本日志顺序。运行消息独立使用契约规范字节，拒绝未知版本和隐式降级。 */
  record Event(String format, Boundary start, long sequence, long epoch,
               Kind kind, String message, Identity exclusionProof) {
    static final String FORMAT = "worker-delivery-v1";

    Event {
      if (!FORMAT.equals(format) || sequence < 1 || epoch < 1 || start == null || kind == null
          || (kind == Kind.GRANT) != (message == null) || (kind == Kind.EXCLUDE) != (exclusionProof != null))
        throw new IllegalArgumentException("DELIVERY_EVENT_INVALID");
    }
  }

  interface Log extends AutoCloseable {
    void fenceAndReplay(Consumer<Event> reader);
    void append(Event event, Runnable recheck);
    @Override void close();
  }

  /** 只绑定独占的交付日志分区。start 必须是宿主核实无遗留责任的冻结起点，重开不得改写。 */
  public static DeliveryJournal open(Map<String, Object> settings, KafkaBatchLog.Binding binding,
                                     Boundary start, long epoch, Access access) {
    return open(settings, binding, start, epoch, access, null);
  }

  /** 有基点时在写入新授权之前核实原前缀，禁止以新授权填补丢失的尾事件。 */
  public static DeliveryJournal open(Map<String, Object> settings, KafkaBatchLog.Binding binding,
                                     Boundary start, long epoch, Access access, Anchor required) {
    var kafka = new KafkaBatchLog(settings, binding);
    return new DeliveryJournal(start, epoch, access, new Log() {
      @Override public void fenceAndReplay(Consumer<Event> reader) {
        kafka.replayRecords(bytes -> reader.accept(KafkaBatchLog.canonical(bytes, Event.class)));
      }
      @Override public void append(Event event, Runnable recheck) { kafka.appendProgress(event, recheck); }
      @Override public void close() { kafka.close(); }
    }, required);
  }

  private final RuntimeJsonCodec codec = new RuntimeJsonCodec();
  private final DeliveryIndex index = new DeliveryIndex();
  private final Boundary start;
  private final Access access;
  private final Log log;
  private Boundary scanned;
  private Boundary unresolved;
  private long sequence;
  private long writer;
  private boolean stopped;
  private PackageDigest digest;
  private final Anchor required;

  DeliveryJournal(Boundary start, long epoch, Access access, Log log) {
    this(start, epoch, access, log, null);
  }

  DeliveryJournal(Boundary start, long epoch, Access access, Log log, Anchor required) {
    this.start = Objects.requireNonNull(start);
    this.scanned = start;
    this.access = Objects.requireNonNull(access);
    this.log = Objects.requireNonNull(log);
    this.required = required;
    digest = start.frameDigest();

    try {
      access.requireWriter(epoch);
      log.fenceAndReplay(event -> {
        install(event, prepare(event));
        if (required != null && sequence == required.sequence() && !required.equals(anchor()))
          throw new IllegalStateException("DELIVERY_ANCHOR_MISMATCH");
      });
      if (required != null && sequence < required.sequence())
        throw new IllegalStateException("DELIVERY_ANCHOR_MISSING");
      append(new Event(Event.FORMAT, start, sequence + 1, epoch, Kind.GRANT, null, null));
    } catch (RuntimeException failure) {
      close();
      throw failure;
    }
  }

  public synchronized Boundary scanned() {
    requireLive();
    return scanned;
  }

  public synchronized Anchor anchor() {
    requireLive();
    return new Anchor(sequence, digest, scanned, unresolved, index.releaseThrough(scanned));
  }

  synchronized Anchor verifiedFrom(Anchor base) {
    var current = anchor();
    if (!base.equals(required) && !base.equals(current))
      throw new IllegalStateException("DELIVERY_ANCHOR_UNVERIFIED");
    return current;
  }

  public synchronized Boundary unresolved() {
    requireLive();
    return unresolved;
  }

  /** 登记和外发之间可能已经换权，外发或查证前须独立复核当前交付代次。 */
  public synchronized void requireWriter() {
    requireLive();
    access.requireWriter(writer);
  }

  /** 提交前只估算新增责任。与重放共用去重和内容冲突裁决，不能据此领取或推进扫描位置。 */
  public synchronized Preview preview(RuntimeCommit frame) {
    requireLive();
    if (unresolved != null || !scanned.equals(frame.predecessor()))
      throw new IllegalStateException("DELIVERY_SCAN_NOT_CAUGHT_UP");

    var candidate = codec.reference(frame);
    return new Preview(candidate, index.additions(frame, candidate));
  }

  public synchronized Progress progress(Binding binding) {
    requireLive();
    return index.progress(scanned, unresolved, binding);
  }

  public synchronized Set<Binding> bindings() {
    requireLive();
    return index.bindings();
  }

  /** 跨绑定取最早未结项的前驱。仅为交付侧逻辑释放水位，不授权删除恢复依赖的原日志。 */
  public synchronized Boundary releaseThrough() {
    requireLive();
    return index.releaseThrough(scanned);
  }

  public synchronized Item item(Identity effect) {
    requireLive();
    return index.item(effect);
  }

  /** 分页返回包含空洞及后续确认的责任，offset 仅在此绑定的有序清单内有效。 */
  public synchronized List<Item> items(Binding binding, int offset, int limit) {
    requireLive();
    return index.items(binding, offset, limit);
  }

  /** 未决只允许回到原代次、序号和摘要查证。即使查证调用中断，也要保留原引用。 */
  public synchronized Decision scan(Boundary original) {
    requireLive();
    if (unresolved == null && scanned.equals(original) && !start.equals(original)) return RESTORE_COMMITTED;
    requireNext(original);

    // 先固定原引用，查证进程退出、答非所问、缺原帧或责任冲突时都不能换批绕过。
    if (unresolved == null)
      record(Kind.SCAN, new Lookup(RuntimeMessage.VERSION, original, Outcome.UNKNOWN), null);

    var proof = access.lookup(original);
    var decision = proof.decide(original);
    if (decision != QUERY_ORIGINAL) record(Kind.SCAN, proof, null);
    return decision;
  }

  /** 返回后才可由宿主复核外发授权。登记响应丢失须重开查原记录，未知尝试绝不再次领取。 */
  public synchronized RuntimeDelivery reserve(Identity effect, byte[] payload) {
    requireLive();
    var attempt = index.next(effect);
    attempt.target().requirePayload(payload);

    record(Kind.RESERVE, attempt, null);
    return attempt;
  }

  /** 已由宿主核验来源的直达回执或查证证据。未知、重复回执不产生新的尝试。 */
  public synchronized void reconcile(RuntimeDelivery evidence) {
    requireLive();
    if (index.changes(evidence)) record(Kind.CONFIRM, evidence, null);
  }

  public synchronized void exclude(RuntimeDelivery original, Identity proof) {
    requireLive();
    access.requireExcluded(original, Objects.requireNonNull(proof));

    record(Kind.EXCLUDE, original, proof);
  }

  private void record(Kind kind, RuntimeMessage message, Identity proof) {
    append(new Event(Event.FORMAT, start, sequence + 1, writer, kind, codec.write(message), proof));
  }

  private void requireNext(Boundary original) {
    if (unresolved != null && !unresolved.equals(original))
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    if (!scanned.partition().equals(original.partition()) || original.commitSeq() - 1 != scanned.commitSeq()
        || original.ownerEpoch() < scanned.ownerEpoch())
      throw new IllegalStateException("DELIVERY_SCAN_GAP");
  }

  private Runnable prepareScan(Lookup lookup) {
    var original = lookup.requested();
    requireNext(original);
    if ((unresolved == null) != (lookup.outcome() == Outcome.UNKNOWN))
      throw new IllegalStateException("DELIVERY_LOOKUP_ORDER");

    return switch (lookup.decide(original)) {
      case QUERY_ORIGINAL -> () -> unresolved = original;
      case RECHECK_FOR_RETRY -> () -> unresolved = null;
      case RESTORE_COMMITTED -> {
        var frame = access.committed(original);
        if (!frame.predecessor().equals(scanned) || lookup.decide(codec.reference(frame)) != RESTORE_COMMITTED)
          throw new IllegalStateException("DELIVERY_SOURCE_MISMATCH");

        var register = index.prepare(frame, original);
        yield () -> {
          register.run();
          scanned = original;
          unresolved = null;
        };
      }
    };
  }

  private Runnable prepare(Event event) {
    if (!start.equals(event.start()) || event.sequence() != sequence + 1)
      throw new IllegalStateException("DELIVERY_PREFIX_MISMATCH");
    if (event.kind() == Kind.GRANT) {
      if (event.epoch() <= writer) throw new IllegalStateException("DELIVERY_FENCED");
      return () -> writer = event.epoch();
    }
    if (event.epoch() != writer) throw new IllegalStateException("DELIVERY_FENCED");

    if (event.kind() == Kind.SCAN) return prepareScan(read(event, Lookup.class));
    return index.prepare(event.kind(), read(event, RuntimeDelivery.class), event.exclusionProof());
  }

  private <T extends RuntimeMessage> T read(Event event, Class<T> type) {
    var message = codec.read(event.message(), type);
    if (!codec.write(message).equals(event.message())) throw new IllegalStateException("DELIVERY_NON_CANONICAL");
    return message;
  }

  private void append(Event event) {
    access.requireWriter(event.epoch());
    var change = prepare(event);

    // 写入或本地安装中断时封住整个会话。仅新代次隔离旧事务并重放后才能发布水位或领取。
    stopped = true;
    log.append(event, () -> access.requireWriter(event.epoch()));
    install(event, change);
    stopped = false;
  }

  private void install(Event event, Runnable change) {
    // 摘要只用于绑定前缀，不改变既有 Kafka 编码。每次只保留当前摘要。
    digest = PackageDigest.ofBytes((digest.value() + WorkerPreparationCodec.write(event))
        .getBytes(StandardCharsets.UTF_8));
    change.run();
    sequence = event.sequence();
  }

  private void requireLive() {
    if (stopped) throw new IllegalStateException("DELIVERY_REPLAY_REQUIRED");
  }

  @Override public synchronized void close() {
    stopped = true;
    log.close();
  }
}
