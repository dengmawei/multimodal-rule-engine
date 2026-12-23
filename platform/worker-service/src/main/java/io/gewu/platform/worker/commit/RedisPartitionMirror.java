package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch.Change;
import java.util.*;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisConnectionException;

/** 新批次协议使用独立的分区哈希。连接池、超时、凭据与关闭责任归宿主。 */
public final class RedisPartitionMirror implements PartitionProjection.Mirror {
  private static final String HEADER = "boundary";
  // 先核对实读头，后逐槽修改。所有字段与头在同一键的同一脚本中生效。
  private static final String WRITE = """
      local old = redis.call('HGET', KEYS[1], 'boundary') or ''
      if old ~= ARGV[1] then return 0 end
      if ARGV[2] == 'replace' then redis.call('DEL', KEYS[1]) end
      for i = 4, #ARGV, 3 do
        if ARGV[i] == 'delete' then
          redis.call('HDEL', KEYS[1], ARGV[i+1])
        else
          redis.call('HSET', KEYS[1], ARGV[i+1], ARGV[i+2])
        end
      end
      redis.call('HSET', KEYS[1], 'boundary', ARGV[3])
      return 1
      """;

  private record Header(Permit owner, Identity version, Boundary at) {
    String encode() { return WorkerPreparationCodec.write(this); }
  }

  private final UnifiedJedis client;

  public RedisPartitionMirror(UnifiedJedis client) {
    this.client = Objects.requireNonNull(client);
  }

  static String key(Partition partition) {
    var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(partition).getBytes(UTF_8));
    return "gewu:worker:state:" + digest.value();
  }

  static String field(Change change) {
    return WorkerPreparationCodec.write(List.of(change.store(), change.node(), change.key(), change.slot()));
  }

  private static void add(List<String> args, Change change) {
    args.add(change.replacement() == null ? "delete" : "put");
    args.add(field(change));
    args.add(Objects.requireNonNullElse(change.replacement(), ""));
  }

  private void write(String key, List<String> args) {
    if (!Long.valueOf(1).equals(client.eval(WRITE, List.of(key), args))) {
      throw new IllegalStateException("STATE_MIRROR_CHANGED");
    }
  }

  @Override public void append(Permit owner, PartitionBatch batch) {
    var previous = new Header(owner, batch.stateVersion(), batch.predecessor());
    var next = new Header(owner, batch.stateVersion(), batch.reference().result());
    var args = new ArrayList<>(List.of(previous.encode(), "patch", next.encode()));
    batch.steps().forEach(step -> step.changes().forEach(change -> add(args, change)));

    try {
      write(key(owner.partition()), args);
    } catch (JedisConnectionException failure) {
      throw new PartitionProjection.Unavailable(failure);
    }
  }

  @Override public void reconcile(Permit owner, PartitionSnapshot snapshot, Runnable recheck) {
    var key = key(owner.partition());
    var next = new Header(owner, snapshot.stateVersion(), snapshot.at());
    var expected = new HashMap<String, String>();
    expected.put(HEADER, next.encode());
    snapshot.cells().forEach(change -> expected.put(field(change), change.replacement()));

    try {
      var stored = client.hgetAll(key);
      if (stored.equals(expected)) return;

      // 换代后旧线程即使读到新镜像也不能以它作为合法前驱。损坏的头无法证明归属，须停下排查。
      var previous = stored.get(HEADER);
      if (previous != null) {
        var prior = WorkerPreparationCodec.read(previous.getBytes(UTF_8), Header.class);
        if (!owner.partition().equals(prior.owner().partition())
            || prior.owner().ownerEpoch() > owner.ownerEpoch()
            || (prior.owner().ownerEpoch() == owner.ownerEpoch() && !owner.equals(prior.owner()))) {
          throw new IllegalStateException("STATE_MIRROR_FENCED");
        }
      }
      var args = new ArrayList<>(List.of(Objects.requireNonNullElse(previous, ""), "replace", next.encode()));
      snapshot.cells().forEach(change -> add(args, change));
      recheck.run();
      write(key, args);
      if (!expected.equals(client.hgetAll(key))) throw new IllegalStateException("STATE_MIRROR_CHANGED");
    } catch (JedisConnectionException failure) {
      throw new PartitionProjection.Unavailable(failure);
    }
  }
}
