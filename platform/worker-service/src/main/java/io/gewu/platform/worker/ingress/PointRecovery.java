package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import java.util.*;

/** 单个机组分区的可重建投影。原检查点由宿主独立保管，Redis 不能自行证明历史。 */
public final class PointRecovery {
  private static final String FORMAT = "point-latest-v1";

  public interface Store {
    byte[] read(Partition partition);
    void replace(Partition partition, byte[] expected, byte[] next);
  }

  public record Snapshot(String format, PackageDigest plan, PointGroup.State state, Map<Integer, Long> offsets) {
    public Snapshot {
      offsets = Collections.unmodifiableMap(new TreeMap<>(offsets));
    }
  }

  public record Image(Checkpoint checkpoint, Snapshot snapshot) {}

  private final PointRouter router;
  private final Partition key;
  private final Store store;

  public PointRecovery(PointRouter router, Partition key, Store store) {
    this.router = router;
    this.key = key;
    this.store = Objects.requireNonNull(store);
    if (!key.spaceId().equals(router.source().spaceId()) || router.group(key.partitionId()) == null)
      throw new IllegalArgumentException("POINT_PARTITION_MISMATCH");
  }

  /** 只在登记运行时生成零号基点。恢复路径不能根据缺键推断空状态。 */
  public Image initial(Boundary start) {
    if (!start.partition().equals(key) || start.commitSeq() != 0 || !start.frameDigest().equals(router.planDigest()))
      throw new IllegalArgumentException("POINT_START_MISMATCH");
    return image(start, new PointGroup.State(0, List.of()), Map.of());
  }

  private Image image(Boundary at, PointGroup.State state, Map<Integer, Long> offsets) {
    var snapshot = new Snapshot(FORMAT, router.planDigest(), state, offsets);
    return new Image(new Checkpoint(at, PackageDigest.ofBytes(bytes(snapshot))), snapshot);
  }

  private static byte[] bytes(Object value) {
    return WorkerPreparationCodec.write(value).getBytes(UTF_8);
  }

  private Paused pause(long from, long to, String reason) {
    return new Paused(new Pause(key, from, to, reason));
  }

  private record Cursor(Projection projection, Image image) {}

  private Cursor load(PartitionHistory history, Image base) {
    if (base == null || base.checkpoint() == null)
      throw pause(0, history.head().commitSeq(), "PARTITION_CHECKPOINT_MISSING");

    var at = base.checkpoint().at();
    var snapshot = base.snapshot();
    if (snapshot == null || !FORMAT.equals(snapshot.format()) || !router.planDigest().equals(snapshot.plan())
        || !key.equals(at.partition()) || snapshot.state() == null || snapshot.state().sequence() != at.commitSeq())
      throw pause(at.commitSeq(), at.commitSeq(), "PARTITION_CHECKPOINT_MISMATCH");

    var proof = history.confirm(at);
    try {
      var projection = base.checkpoint().load(proof, bytes(snapshot));
      router.group(key.partitionId()).restore(snapshot.state());
      return new Cursor(projection, base);
    } catch (RuntimeException invalid) {
      throw pause(at.commitSeq(), at.commitSeq(), "PARTITION_CHECKPOINT_MISMATCH");
    }
  }

  /** 逐帧核对原文、前驱和业务来源。只读取确认后的替换值，不调用算子生成已提交结果。 */
  private Cursor advance(PartitionHistory history, Cursor cursor) {
    long seq = Math.incrementExact(cursor.projection().appliedSeq());
    var candidate = history.committed(seq);
    if (candidate == null) throw pause(seq, seq, "PARTITION_REPLAY_GAP");
    var frame = candidate.frame();
    var proof = history.confirm(frame.reference());
    try {
      var delta = PartitionUpdate.decode(candidate.update().delta());
      var next = cursor.projection().next(proof, frame, delta);
      return apply(cursor.image().snapshot(), next, frame.input().trigger(), delta);
    } catch (RuntimeException invalid) {
      var failure = pause(seq, seq, "POINT_DELTA_MISMATCH");
      failure.initCause(invalid);
      throw failure;
    }
  }

  private Cursor apply(Snapshot snapshot, Projection next, ResultDelivery.Trigger trigger, byte[] delta) {
    var sample = WorkerPreparationCodec.read(delta, PointGroup.Sample.class);
    var group = router.group(key.partitionId()).restore(snapshot.state());
    var reading = group.restore(sample);
    if (!Arrays.equals(delta, bytes(sample)) || !key.partitionId().equals(trigger.groupId())
        || !router.source().sourceInstanceId().equals(trigger.sourceInstance())
        || !reading.reading().field().pointCode().equals(trigger.itemId())
        || trigger.sourcePartition() != sample.partition() || trigger.offset() != sample.position()
        || sample.position() <= snapshot.offsets().getOrDefault(sample.partition(), -1L))
      throw new IllegalArgumentException("POINT_TRIGGER_MISMATCH");

    group.replace(reading);
    var offsets = new TreeMap<>(snapshot.offsets());
    offsets.put(sample.partition(), sample.position());
    return new Cursor(next, image(next.applied(), group.state(), offsets));
  }

  /** 只用镜像序号定位待验证前缀。连同摘要一起篡改的镜像也必须逐字节匹配独立推导结果。 */
  private Cursor verifyMirror(PartitionHistory history, Cursor base, byte[] stored) {
    if (stored == null) return base;
    long seq;
    try {
      seq = WorkerPreparationCodec.read(stored, Image.class).checkpoint().at().commitSeq();
    } catch (RuntimeException malformed) {
      return base;
    }
    if (seq > history.head().commitSeq()) return base;

    var cursor = base;
    while (cursor.projection().appliedSeq() < seq) cursor = advance(history, cursor);
    return Arrays.equals(stored, bytes(cursor.image())) ? cursor : base;
  }

  /** 每次条件写原子替换状态和完整边界。失败或响应丢失即停止，重开后从实读镜像查证。 */
  public Ready restore(PartitionHistory history, Image original) {
    if (!key.equals(history.head().partition())) throw new IllegalArgumentException("POINT_PARTITION_MISMATCH");
    var base = load(history, original);
    var stored = store.read(key);
    var cursor = verifyMirror(history, base, stored);
    var expected = bytes(cursor.image());
    if (!Arrays.equals(stored, expected)) {
      // 读镜像期间可能已换主。覆盖无法核实的镜像前，再查许可和头，随后按旧原文条件写。
      history.confirm(cursor.projection().applied());
      store.replace(key, stored, expected);
    }

    var replayed = new ArrayList<Long>();
    while (!cursor.projection().caughtUp()) {
      var next = advance(history, cursor);
      var body = bytes(next.image());
      store.replace(key, expected, body);
      expected = body;
      cursor = next;
      replayed.add(cursor.projection().appliedSeq());
    }

    if (!Arrays.equals(expected, store.read(key))) throw new IllegalStateException("POINT_MIRROR_CHANGED");
    var authority = history.resume(cursor.projection().applied());
    return new Ready(cursor.image(), replayed, authority);
  }

  /** 恢复后只开放本分区的下一次提交。待查证时仍由原会话持有候选。 */
  public final class Ready {
    private final Image image;
    private final List<Long> replayed;
    private final PartitionSubmission submission;

    private Ready(Image image, List<Long> replayed, Authority authority) {
      this.image = image;
      this.replayed = List.copyOf(replayed);
      submission = new PartitionSubmission(authority.current(), authority.head());
    }

    public Image image() { return image; }
    public List<Long> replayed() { return replayed; }
    public PartitionSubmission submission() { return submission; }

    public Candidate prepare(ReadScope scope, int partition, long offset, String source,
        List<ResultDelivery.Target> targets) {
      router.requireAccess(scope);
      if (offset <= image.snapshot().offsets().getOrDefault(partition, -1L))
        throw new IllegalStateException("POINT_SOURCE_REPLAY");

      var row = router.parse(partition, offset, source);
      var group = router.group(key.partitionId()).restore(image.snapshot().state());
      var step = new PointRouter.Step(row.source(), List.of(group.evaluate(row.readings())), false);
      var batch = new PointHandoff.BatchId(key.runScope(), router.planDigest(), row.source());
      var update = PointCommit.freeze(key, image.checkpoint().at().nextPosition(),
          source.getBytes(UTF_8), batch, step, targets);
      return submission.begin(update);
    }
  }
}
