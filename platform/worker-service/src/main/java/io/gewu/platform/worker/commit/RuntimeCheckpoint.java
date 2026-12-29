package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.ManagedFrame;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/**
 * 完整分区基点。状态正文由冻结的包编码，含缓冲、去重、时间进度、计时载荷及登记代次。
 * 交接和交付原文仍由受保护的计算日志持有。交付前缀独立演进，重建时不触发外发。
 */
public record RuntimeCheckpoint(
    String format, Boundary at, Map<String, Long> positions, CodecRef stateFormat,
    String state, List<Action> pendingActions, DeliveryJournal.Anchor delivery) {
  private static final String FORMAT = "worker-runtime-checkpoint-v1";

  /** 受信宿主独立发布此清单，不能从待核验的 Redis 副本中推导。 */
  public record Proof(Boundary at, PackageDigest digest) {
    public Proof { List.of(at, digest); }
  }

  public RuntimeCheckpoint {
    List.of(at, stateFormat, delivery);
    positions = Collections.unmodifiableMap(new TreeMap<>(positions));
    pendingActions = List.copyOf(pendingActions);
    if (!FORMAT.equals(format) || positions.values().stream().anyMatch(p -> p < 0)
        || !Base64.getEncoder().encodeToString(Base64.getDecoder().decode(state)).equals(state)
        || !at.partition().equals(delivery.scanned().partition())
        || delivery.scanned().commitSeq() > at.commitSeq()
        || delivery.scanned().commitSeq() == at.commitSeq() && !delivery.scanned().equals(at))
      throw new IllegalArgumentException("RUNTIME_CHECKPOINT_INVALID");
    var slots = new HashSet<List<?>>();
    for (var action : pendingActions) {
      if (!slots.add(List.of(action.nodeId(), action.key(), action.slot(), action.domain())))
        throw new IllegalArgumentException("DUPLICATE_ACTION_SLOT");
    }
  }

  /** 仅在宿主已冻结并核实的切点创建。缺失非零基点时不得以空工作集替代。 */
  public static RuntimeCheckpoint capture(Authority cut, RuntimeCommit committed, byte[] state,
                                          DeliveryJournal journal) {
    if (cut.head().commitSeq() == 0 && committed == null)
      return assemble(cut, state, List.of(), journal);
    // 基点不保存许可，且可能没有后续回放帧。趁原帧仍在核对同代许可，换代仍可继承旧提交。
    if (committed == null || !cut.head().equals(new RuntimeJsonCodec().reference(committed))
        || cut.ownerEpoch() == committed.ownerEpoch() && !committed.permitId().equals(cut.permitId())
        || !cut.stateFormat().equals(committed.stateFormat())
        || !committed.stateDigest().equals(PackageDigest.ofBytes(state))
        || committed.inputs().stream().anyMatch(input ->
            !Long.valueOf(input.nextPosition()).equals(cut.nextPositions().get(input.channelId()))))
      throw new IllegalStateException("CHECKPOINT_SOURCE_MISMATCH");
    return assemble(cut, state, committed.pendingActions(), journal);
  }

  static RuntimeCheckpoint assemble(Authority cut, byte[] state, List<Action> actions, DeliveryJournal journal) {
    if (cut.unresolved() != null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    var positions = new TreeMap<String, Long>();
    cut.nextPositions().forEach((channel, next) -> positions.put(channel.value(), next));
    return new RuntimeCheckpoint(FORMAT, cut.head(), positions, cut.stateFormat(),
        Base64.getEncoder().encodeToString(state), actions, journal.anchor());
  }

  public byte[] stateBytes() { return Base64.getDecoder().decode(state); }

  /** 宿主按原包解码工作集后，注册调度前核实全部键归属和两个时间域的原动作。 */
  public void requireManaged(Collection<ManagedFrame> frames) {
    var owners = new HashSet<ManagedFrame.Owner>();
    var remaining = new HashSet<>(pendingActions);
    var partition = at.partition();
    for (var frame : frames) {
      var owner = frame.owner();
      if (!partition.spaceId().equals(owner.spaceId()) || !partition.runScope().equals(owner.runScope())
          || !partition.stageId().equals(owner.stageId()) || !owners.add(owner))
        throw new IllegalStateException("CHECKPOINT_OWNER_MISMATCH");
      for (var timer : frame.timers().values()) {
        if (!remaining.remove(timer.action())) throw new IllegalStateException("CHECKPOINT_TIMER_MISMATCH");
      }
    }
    if (!remaining.isEmpty()) throw new IllegalStateException("CHECKPOINT_TIMER_MISMATCH");
  }

  public Map<Identity, Long> nextPositions() {
    var result = new HashMap<Identity, Long>();
    positions.forEach((channel, next) -> result.put(new Identity(channel), next));
    return Map.copyOf(result);
  }

  byte[] bytes() {
    var bytes = WorkerPreparationCodec.write(this).getBytes(UTF_8);
    if (bytes.length > WorkerPreparationCodec.MAX_BYTES || state.length() > 1_048_576)
      throw new IllegalArgumentException("RUNTIME_CHECKPOINT_LIMIT");
    return bytes;
  }

  public Proof proof() { return new Proof(at, PackageDigest.ofBytes(bytes())); }

  static RuntimeCheckpoint verify(Proof proof, byte[] bytes) {
    if (!proof.digest().equals(PackageDigest.ofBytes(bytes)))
      throw new IllegalStateException("CHECKPOINT_DIGEST_MISMATCH");
    var restored = KafkaBatchLog.canonical(bytes, RuntimeCheckpoint.class);
    if (!proof.at().equals(restored.at())) throw new IllegalStateException("CHECKPOINT_BOUNDARY_MISMATCH");
    return restored;
  }

  private static Path file(Path archive, Proof proof) {
    return archive.resolve(proof.digest().value().substring(7) + ".json");
  }

  /** 按内容分代，落盘并回读成功后才交回可发布清单。旧基点及其依赖没有自动删除路径。 */
  public Proof retain(Path archive) throws IOException {
    var proof = proof();
    var path = file(archive, proof);
    if (!Files.exists(path)) {
      var pending = Files.createTempFile(archive, "checkpoint-", ".tmp");
      try {
        try (var channel = FileChannel.open(pending, StandardOpenOption.WRITE)) {
          var data = ByteBuffer.wrap(bytes());
          while (data.hasRemaining()) channel.write(data);
          channel.force(true);
        }
        Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE);
      } finally {
        Files.deleteIfExists(pending);
      }
    }
    load(archive, proof);
    return proof;
  }

  public static RuntimeCheckpoint load(Path archive, Proof proof) throws IOException {
    try (var input = Files.newInputStream(file(archive, proof))) {
      return verify(proof, input.readNBytes(WorkerPreparationCodec.MAX_BYTES + 1));
    }
  }
}
