package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.*;
import redis.clients.jedis.UnifiedJedis;

/** 宿主持有连接池及凭据。一个逻辑分区只占一个键，按完整旧字节比较，避免并发恢复覆盖进度。 */
public final class RedisPointStore implements PointRecovery.Store {
  private static final byte[] SWAP = """
      local old = redis.call('GET', KEYS[1])
      if ARGV[1] == 'absent' then
        if old then return 0 end
      elseif old ~= ARGV[2] then
        return 0
      end
      redis.call('SET', KEYS[1], ARGV[3])
      return 1
      """.getBytes(UTF_8);
  private final UnifiedJedis client;

  public RedisPointStore(UnifiedJedis client) {
    this.client = Objects.requireNonNull(client);
  }

  private byte[] key(Partition partition) {
    var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(partition).getBytes(UTF_8));
    return ("gewu:point:projection:" + digest.value()).getBytes(UTF_8);
  }

  @Override public byte[] read(Partition partition) {
    return client.get(key(partition));
  }

  @Override public void replace(Partition partition, byte[] expected, byte[] next) {
    var mode = (expected == null ? "absent" : "match").getBytes(UTF_8);
    var result = client.eval(SWAP, List.of(key(partition)),
        List.of(mode, expected == null ? new byte[0] : expected, next));
    if (!Long.valueOf(1).equals(result)) throw new IllegalStateException("POINT_MIRROR_CHANGED");
  }
}
