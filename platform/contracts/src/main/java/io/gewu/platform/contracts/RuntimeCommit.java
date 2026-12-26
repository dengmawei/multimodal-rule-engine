package io.gewu.platform.contracts;

import io.gewu.platform.contracts.RuntimeWindow.Domain;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 分区候选帧。输入、状态与待处理动作、交接和各目标责任在同一边界生效。
 * 内容摘要覆盖候选全文，外部尝试与回执单独演进，不能回填改变历史帧。
 */
public record RuntimeCommit(
    int formatVersion, Boundary predecessor, long ownerEpoch, Identity permitId, long commitSeq,
    List<Input> inputs, CodecRef stateFormat, PackageDigest stateDigest,
    List<Action> pendingActions, List<Calculation> calculations, List<Handoff> handoffs)
    implements RuntimeMessage {

  public record Partition(
      Identity spaceId, Identity runScope, Identity version, Identity stageId, Identity partitionId) {
    public Partition { List.of(spaceId, runScope, version, stageId, partitionId); }
  }

  /** 序号和代次均为零仅表示控制侧固定的起点。非零引用必须核对全字段。 */
  public record Boundary(Partition partition, long ownerEpoch, long commitSeq, PackageDigest frameDigest) {
    public Boundary {
      List.of(partition, frameDigest);
      if (ownerEpoch < 0 || commitSeq < 0 || (ownerEpoch == 0) != (commitSeq == 0))
        throw new IllegalArgumentException("INVALID_BOUNDARY");
    }
  }

  /** 仅由宿主在写事务内提供。许可已撤销时不提供写权，未决时冻结整个分区。 */
  public record Authority(
      Boundary head, long ownerEpoch, Identity permitId, Map<Identity, Long> nextPositions,
      CodecRef stateFormat, Boundary unresolved) {
    public Authority {
      List.of(head, stateFormat);
      nextPositions = Map.copyOf(nextPositions);
      if (ownerEpoch < 1 || ownerEpoch < head.ownerEpoch || nextPositions.values().stream().anyMatch(p -> p < 0))
        throw new IllegalArgumentException("INVALID_AUTHORITY");
    }
  }

  /** channelId 在计划内唯一定位输入分片，位置为左闭右开。纯定时提交不伪造输入。 */
  public record Input(Identity channelId, long position, long nextPosition, PackageDigest inputDigest) {
    public Input {
      List.of(channelId, inputDigest);
      if (position < 0 || nextPosition <= position) throw new IllegalArgumentException("INVALID_INPUT");
    }
  }

  public record BusinessKey(Identity domain, Identity value) {
    public BusinessKey { List.of(domain, value); }
  }

  /** slot 包含用途和必要的窗口身份。注册代次独立于写权代次。 */
  public record Action(
      Identity nodeId, BusinessKey key, Identity slot, Domain domain, long dueMillis, long generation) {
    public Action {
      List.of(nodeId, key, slot, domain);
      if (generation < 1) throw new IllegalArgumentException("INVALID_ACTION_GENERATION");
    }

    public boolean due(long currentGeneration, Long eventProgressMillis, long clockMillis) {
      if (currentGeneration != generation) return false;
      return domain == Domain.EVENT_TIME
          ? eventProgressMillis != null && eventProgressMillis >= dueMillis : clockMillis >= dueMillis;
    }
  }

  /** 未齐组有组身份且无触发。定时触发无采样组。触发后也允许零输出。 */
  public record Calculation(
      BusinessKey key, Identity sampleGroupId, Identity triggerId, List<Result> results) {
    public Calculation {
      Checks.required(key, "key");
      results = List.copyOf(results);
      if (triggerId == null && (sampleGroupId == null || !results.isEmpty()))
        throw new IllegalArgumentException("INVALID_STATE_ONLY_CALCULATION");
    }
  }

  /** resultKey 由节点在业务键内固定，例如窗口或告警实例。新修订独立登记。 */
  public record Result(
      Identity nodeId, Identity portId, Identity resultKey, Revision revision,
      long effectiveAtMillis, Long finalizedAtMillis, List<Target> targets) {
    public Result {
      List.of(nodeId, portId, resultKey, revision);
      targets = List.copyOf(targets);
      var bindings = new HashSet<List<?>>();
      for (var target : targets) {
        if (!bindings.add(List.of(target.targetId, target.bindingVersion)))
          throw new IllegalArgumentException("DUPLICATE_TARGET_EFFECT");
      }
    }

    public RecordChange.Upsert change() { return new RecordChange.Upsert(resultKey, revision); }
  }

  /** payloadRef 定位受保护的原始字节。相同效果的摘要冲突不能创建第二份责任。 */
  public record Target(
      Identity targetId, Revision bindingVersion, Identity payloadRef, PackageDigest payloadDigest) {
    public Target { List.of(targetId, bindingVersion, payloadRef, payloadDigest); }

    public void requirePayload(byte[] bytes) {
      if (!payloadDigest.equals(PackageDigest.ofBytes(bytes)))
        throw new IllegalArgumentException("DELIVERY_CONTENT_CONFLICT");
    }
  }

  /** 通过批内计算下标绑定原键和触发，换键时另存目标键语义。交接序号为 handoffs 的下标。 */
  public record Handoff(
      int calculationIndex, Identity destinationStage, Identity destinationPartition,
      BusinessKey destinationKey, PackageDigest payloadDigest) {
    public Handoff {
      List.of(destinationStage, destinationPartition, destinationKey, payloadDigest);
      if (calculationIndex < 0) throw new IllegalArgumentException("INVALID_HANDOFF_INDEX");
    }
  }

  /** 下游按完整上游位置和序号去重，复核原业务键、触发、目的与摘要。 */
  public record Transfer(
      int formatVersion, Boundary upstream, int ordinal, BusinessKey originalKey, Identity triggerId, Handoff route)
      implements RuntimeMessage {
    public Transfer {
      RuntimeMessage.requireVersion(formatVersion);
      List.of(upstream, originalKey, triggerId, route);
      if (upstream.commitSeq == 0 || ordinal < 0) throw new IllegalArgumentException("INVALID_TRANSFER");
    }

    public void requireReplay(Transfer replay) {
      if (!equals(replay)) throw new IllegalArgumentException("HANDOFF_CONFLICT");
    }
  }

  public RuntimeCommit {
    RuntimeMessage.requireVersion(formatVersion);
    List.of(predecessor, permitId, stateFormat, stateDigest);
    if (ownerEpoch < 1 || ownerEpoch < predecessor.ownerEpoch
        || commitSeq < 1 || commitSeq - 1 != predecessor.commitSeq)
      throw new IllegalArgumentException("INVALID_COMMIT_SEQUENCE");

    inputs = List.copyOf(inputs);
    pendingActions = List.copyOf(pendingActions);
    calculations = List.copyOf(calculations);
    handoffs = List.copyOf(handoffs);
    Set<Identity> channels = new HashSet<>();
    for (var input : inputs) {
      if (!channels.add(input.channelId)) throw new IllegalArgumentException("DUPLICATE_CHANNEL");
    }
    var slots = new HashSet<List<?>>();
    for (var action : pendingActions) {
      if (!slots.add(List.of(action.nodeId, action.key, action.slot, action.domain)))
        throw new IllegalArgumentException("DUPLICATE_ACTION_SLOT");
    }

    var triggers = new HashSet<List<?>>();
    var outputs = new HashSet<List<?>>();
    for (var calculation : calculations) {
      if (calculation.sampleGroupId != null && inputs.isEmpty())
        throw new IllegalArgumentException("SAMPLE_INPUT_REQUIRED");
      if (calculation.triggerId != null && !triggers.add(List.of(calculation.key, calculation.triggerId)))
        throw new IllegalArgumentException("DUPLICATE_TRIGGER");
      for (var result : calculation.results) {
        if (!outputs.add(List.of(calculation.key, result.nodeId, result.portId, result.change())))
          throw new IllegalArgumentException("DUPLICATE_RESULT_REVISION");
      }
    }
    for (var route : handoffs) {
      if (route.calculationIndex >= calculations.size() || calculations.get(route.calculationIndex).triggerId == null)
        throw new IllegalArgumentException("HANDOFF_TRIGGER_REQUIRED");
    }
  }

  /** 已提交证明只允许恢复。新增帧必须另取当前授权、连续输入位置与完整前驱。 */
  public void requireAppend(Authority authority) {
    if (authority.unresolved != null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    if (ownerEpoch != authority.ownerEpoch || !permitId.equals(authority.permitId))
      throw new IllegalStateException("FENCED_WRITER");

    if (!predecessor.equals(authority.head)) throw new IllegalStateException("PREDECESSOR_MISMATCH");
    if (!stateFormat.equals(authority.stateFormat)) throw new IllegalStateException("STATE_FORMAT_MISMATCH");
    for (var input : inputs) {
      if (!Long.valueOf(input.position).equals(authority.nextPositions.get(input.channelId)))
        throw new IllegalStateException("INPUT_GAP_OR_REPLAY");
    }
  }

  public enum Outcome { UNKNOWN, NOT_COMMITTED, COMMITTED }
  public enum Decision { QUERY_ORIGINAL, RECHECK_FOR_RETRY, RESTORE_COMMITTED }

  /** 只有权威端排除迟到落地才可给 NOT_COMMITTED。查证答复永不授予写权。 */
  public record Lookup(int formatVersion, Boundary requested, Outcome outcome) implements RuntimeMessage {
    public Lookup {
      RuntimeMessage.requireVersion(formatVersion);
      List.of(requested, outcome);
      if (requested.commitSeq == 0) throw new IllegalArgumentException("ORIGINAL_COMMIT_REQUIRED");
    }

    public Decision decide(Boundary original) {
      if (!requested.equals(original)) throw new IllegalArgumentException("COMMIT_REFERENCE_MISMATCH");
      return switch (outcome) {
        case UNKNOWN -> Decision.QUERY_ORIGINAL;
        case NOT_COMMITTED -> Decision.RECHECK_FOR_RETRY;
        case COMMITTED -> Decision.RESTORE_COMMITTED;
      };
    }
  }
}
