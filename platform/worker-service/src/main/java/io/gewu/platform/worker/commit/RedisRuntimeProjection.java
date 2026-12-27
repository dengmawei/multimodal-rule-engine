package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.*;
import redis.clients.jedis.UnifiedJedis;

/**
 * 分区副本与写权标记分键同槽，均不设 TTL。删除副本仍保留写权和已核实的进度。
 * Redis 全失时仍须依赖宿主的实时授权，不能从空库推断可接管。
 */
public final class RedisRuntimeProjection {
  private static final String REPLACE = """
      local old = redis.call('GET', KEYS[1])
      if (old or '') ~= ARGV[1] then return 0 end
      if not old and redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
      redis.call('MSET', KEYS[1], ARGV[2], KEYS[2], ARGV[3])
      return 1
      """;

  private record Fence(long epoch, Identity permit, RuntimeCheckpoint.Proof proof, long deliverySequence) {
    void requireSuccessor(Fence next) {
      var at = proof.at();
      var head = next.proof.at();
      if (!at.partition().equals(head.partition()) || epoch > next.epoch
          || epoch == next.epoch && !permit.equals(next.permit)
          || at.commitSeq() > head.commitSeq() || deliverySequence > next.deliverySequence
          || at.commitSeq() == head.commitSeq() && (!at.equals(head)
              || deliverySequence == next.deliverySequence && !proof.equals(next.proof)))
        throw new IllegalStateException("RUNTIME_MIRROR_FENCED");
    }
  }

  private final UnifiedJedis client;

  public RedisRuntimeProjection(UnifiedJedis client) {
    this.client = Objects.requireNonNull(client);
  }

  static String key(RuntimeCommit.Partition partition) {
    var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(partition).getBytes(UTF_8));
    return "gewu:worker:runtime:{" + digest.value() + "}";
  }

  /** 只接收核账成功的冻结结果。响应丢失可按原证明重试，禁止用 Redis 的头推进计算。 */
  public void publish(RuntimeRecovery recovery) {
    recovery.recheck();
    var owner = recovery.owner();
    var snapshot = recovery.checkpoint();
    var next = new Fence(owner.ownerEpoch(), owner.permitId(), snapshot.proof(), snapshot.delivery().sequence());
    var key = key(owner.head().partition());
    var guard = key + ":fence";
    var previous = client.get(guard);

    // Java 比较完整 64 位代次，脚本只做规范字节 CAS，避免 Lua 数值精度损失。
    if (previous != null) KafkaBatchLog.canonical(previous.getBytes(UTF_8), Fence.class).requireSuccessor(next);
    var header = WorkerPreparationCodec.write(next);
    var body = new String(snapshot.bytes(), UTF_8);
    recovery.recheck();
    var written = client.eval(REPLACE, List.of(guard, key),
        List.of(Objects.requireNonNullElse(previous, ""), header, body));
    if (!Long.valueOf(1).equals(written) || !List.of(header, body).equals(client.mget(guard, key)))
      throw new IllegalStateException("RUNTIME_MIRROR_CHANGED");
    recovery.recheck();
  }

  /** 只按独立清单回读。缺失或损坏时由宿主选择保留的基点重新恢复。 */
  public RuntimeCheckpoint read(RuntimeCheckpoint.Proof proof) {
    var value = client.get(key(proof.at().partition()));
    if (value == null) throw new IllegalStateException("RUNTIME_MIRROR_MISSING");
    return RuntimeCheckpoint.verify(proof, value.getBytes(UTF_8));
  }
}
