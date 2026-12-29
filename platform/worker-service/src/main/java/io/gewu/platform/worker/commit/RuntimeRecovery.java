package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import java.util.*;
import java.util.function.Consumer;

/** 冻结分区的只读恢复。宿主先隔离旧计算事务，恢复结束后才可注册调度。 */
public final class RuntimeRecovery {
  public interface Access {
    /** 每次重查真实授权、固定日志归属、已确认头和全部输入位置，失权抛异常。 */
    Authority current();
    /** 只能查原摘要。否定答复必须已经排除原事务迟到落地。 */
    Lookup lookup(Boundary original);
    /** 按原帧取得受保护的完整工作集，缺失时禁止回退为空。 */
    byte[] state(Boundary committed);
  }

  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private final Authority owner;
  private final Access access;
  private final DeliveryJournal delivery;
  private final RuntimeCheckpoint checkpoint;
  private final Lookup lookup;

  private RuntimeRecovery(Authority owner, Access access, DeliveryJournal delivery,
                          RuntimeCheckpoint checkpoint, Lookup lookup) {
    this.owner = owner;
    this.access = access;
    this.delivery = delivery;
    this.checkpoint = checkpoint;
    this.lookup = lookup;
    recheck();
  }

  public RuntimeCheckpoint checkpoint() { return checkpoint; }
  public Optional<Lookup> original() { return Optional.ofNullable(lookup); }
  Authority owner() { return owner; }

  void recheck() {
    if (!owner.equals(access.current())) throw new IllegalStateException("RECOVERY_CUT_CHANGED");

    // 回查计算权期间交付也可独立换代，旧会话的本地锚点不会随之变化。
    delivery.requireWriter();
    if (!checkpoint.delivery().equals(delivery.anchor()))
      throw new IllegalStateException("RECOVERY_CUT_CHANGED");
  }

  /** 独占计算分区按 RuntimeJsonCodec 规范字节存放 v2 帧，不与旧批日志、交付日志混写。 */
  public static RuntimeRecovery restore(Map<String, Object> settings, KafkaBatchLog.Binding binding,
                                        RuntimeCheckpoint.Proof proof, RuntimeCheckpoint base,
                                        DeliveryJournal delivery, Access access) {
    if (!proof.equals(base.proof())) throw new IllegalStateException("CHECKPOINT_DIGEST_MISMATCH");
    try (var log = new KafkaBatchLog(settings, binding)) {
      return recover(base, delivery, access, reader -> log.readCommitted(bytes -> {
        var frame = CODEC.read(new String(bytes, UTF_8), RuntimeCommit.class);
        if (!Arrays.equals(bytes, CODEC.write(frame).getBytes(UTF_8)))
          throw new IllegalStateException("JOURNAL_NON_CANONICAL");
        reader.accept(frame);
      }));
    }
  }

  static RuntimeRecovery recover(RuntimeCheckpoint base, DeliveryJournal delivery, Access access,
                                 Consumer<Consumer<RuntimeCommit>> replay) {
    var owner = access.current();
    if (owner.permitId() == null || !owner.head().partition().equals(base.at().partition())
        || !owner.stateFormat().equals(base.stateFormat()) || owner.head().commitSeq() < base.at().commitSeq())
      throw new IllegalStateException("RECOVERY_BASE_MISMATCH");

    // 失权会话不得启动原批查证和增量回放。形成切点及发布投影时仍需复核。
    delivery.requireWriter();
    var proof = resolve(owner, access);
    var anchor = delivery.verifiedFrom(base.delivery());
    var cursor = new Cursor(base, anchor, access);
    replay.accept(cursor::accept);

    if (!owner.head().equals(cursor.at) || !owner.nextPositions().equals(cursor.positions)
        || cursor.previous != null && !cursor.previous.equals(cursor.at))
      throw new IllegalStateException("RECOVERY_HEAD_MISMATCH");
    // 相邻帧许可一致仍可能整段用错许可。同代回放头必须匹配当前写权，换代接管则保留原帧许可。
    if (cursor.previous != null && cursor.previous.ownerEpoch() == owner.ownerEpoch()
        && !owner.permitId().equals(cursor.previousPermit))
      throw new IllegalStateException("RECOVERY_PERMIT_CONFLICT");
    if (!cursor.scanVerified) throw new IllegalStateException("DELIVERY_SCAN_MISMATCH");

    var cut = new Authority(owner.head(), owner.ownerEpoch(), owner.permitId(),
        owner.nextPositions(), owner.stateFormat(), null);
    var result = RuntimeCheckpoint.assemble(cut, cursor.state, cursor.actions, delivery);
    if (!anchor.equals(result.delivery())) throw new IllegalStateException("RECOVERY_CUT_CHANGED");
    return new RuntimeRecovery(owner, access, delivery, result, proof);
  }

  private static Lookup resolve(Authority owner, Access access) {
    var original = owner.unresolved();
    if (original == null) return null;
    if (!owner.head().partition().equals(original.partition()) || original.ownerEpoch() >= owner.ownerEpoch())
      throw new IllegalStateException("RECOVERY_ORIGINAL_INVALID");

    var proof = access.lookup(original);
    switch (proof.decide(original)) {
      case QUERY_ORIGINAL -> throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
      case RESTORE_COMMITTED -> {
        if (!owner.head().equals(original)) throw new IllegalStateException("RECOVERY_ORIGINAL_MISMATCH");
      }
      case RECHECK_FOR_RETRY -> {
        if (original.commitSeq() - 1 != owner.head().commitSeq()
            || original.ownerEpoch() < owner.head().ownerEpoch())
          throw new IllegalStateException("RECOVERY_ORIGINAL_MISMATCH");
      }
    }
    return proof;
  }

  /** 每帧的动作是全量待办。纯计时批更新状态和原动作身份，未出现的输入通道保持原位。 */
  private static final class Cursor {
    final RuntimeCheckpoint base;
    final DeliveryJournal.Anchor delivery;
    final Access access;
    final Map<Identity, Long> positions;
    Boundary at;
    Boundary previous;
    Identity previousPermit;
    List<Action> actions;
    byte[] state;
    boolean scanVerified;

    Cursor(RuntimeCheckpoint base, DeliveryJournal.Anchor delivery, Access access) {
      this.base = base;
      this.delivery = delivery;
      this.access = access;
      positions = new HashMap<>(base.nextPositions());
      at = base.at();
      actions = base.pendingActions();
      state = base.stateBytes();
      scanVerified = delivery.scanned().equals(base.delivery().scanned()) || delivery.scanned().equals(at);
    }

    void accept(RuntimeCommit frame) {
      var result = CODEC.reference(frame);
      if (!at.partition().equals(result.partition())
          || previous != null && !previous.equals(frame.predecessor()))
        throw new IllegalStateException("PARTITION_REPLAY_GAP");
      if (previous != null && previous.ownerEpoch() == result.ownerEpoch()
          && !previousPermit.equals(frame.permitId()))
        throw new IllegalStateException("RECOVERY_PERMIT_CONFLICT");
      previous = result;
      previousPermit = frame.permitId();
      if (delivery.scanned().equals(result)) scanVerified = true;

      // 允许保留完整前缀，或从已核实基点的下一条开始。旧前缀不需要再次装载工作集。
      if (result.commitSeq() < base.at().commitSeq()) return;
      if (result.commitSeq() == base.at().commitSeq()) {
        if (!result.equals(base.at()) || !frame.stateFormat().equals(base.stateFormat())
            || !frame.pendingActions().equals(actions) || !frame.stateDigest().equals(PackageDigest.ofBytes(state)))
          throw new IllegalStateException("RECOVERY_BASE_MISMATCH");
        return;
      }

      if (!at.equals(frame.predecessor())) throw new IllegalStateException("PARTITION_REPLAY_GAP");
      // 已提交帧的写权由独占日志和最终头证明。这里只沿用原许可核对前驱、编码和通道接续。
      frame.requireAppend(new Authority(at, frame.ownerEpoch(), frame.permitId(),
          positions, base.stateFormat(), null));
      requireActionSuccessors(frame.pendingActions());
      var bytes = access.state(result);
      if (bytes == null || !frame.stateDigest().equals(PackageDigest.ofBytes(bytes)))
        throw new IllegalStateException("RECOVERY_STATE_MISMATCH");

      frame.inputs().forEach(input -> positions.put(input.channelId(), input.nextPosition()));
      state = bytes.clone();
      actions = frame.pendingActions();
      at = result;
    }

    private static List<?> slot(Action action) {
      return List.of(action.nodeId(), action.key(), action.slot(), action.domain());
    }

    /** 相邻两次仍在的槽只有重设时才换代，不能在同一代次偷换截止。取消后的计数由工作集保留。 */
    private void requireActionSuccessors(List<Action> next) {
      var active = new HashMap<List<?>, Action>();
      for (var action : actions) active.put(slot(action), action);
      for (var action : next) {
        var prior = active.get(slot(action));
        if (prior != null && !prior.equals(action) && action.generation() <= prior.generation())
          throw new IllegalStateException("RECOVERY_ACTION_CONFLICT");
      }
    }
  }
}
