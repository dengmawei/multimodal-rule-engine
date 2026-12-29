package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.RuntimeCommit;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.PowerChannel;
import io.gewu.platform.plan.SamplingChannel;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 只读事务前缀，不初始化生产者，不结算未决意向，不创建或修补归档。 */
public final class PowerLog {
  private PowerLog() {}

  /** 固定会话的交付索引必须与完整已提交原日志逐字一致。查证不获取写权，也不增加 GRANT 事件。 */
  public static void verifyDelivery(Map<String, Object> kafka, KafkaBatchLog.Binding binding,
                                    Boundary origin, DeliveryJournal.Anchor anchor) {
    class Prefix {
      long sequence;
      PackageDigest digest = origin.frameDigest();
      void accept(byte[] bytes) {
        var entry = KafkaBatchLog.canonical(bytes, DeliveryJournal.Event.class);
        if (!origin.equals(entry.start()) || entry.sequence() != ++sequence || sequence > anchor.sequence())
          throw new IllegalStateException("DELIVERY_PREFIX_MISMATCH");
        digest = PackageDigest.ofBytes((digest.value() + new String(bytes, UTF_8)).getBytes(UTF_8));
      }
    }
    var prefix = new Prefix();
    try (var log = new KafkaBatchLog(kafka, binding)) {
      log.readCommitted(prefix::accept);
    }
    if (prefix.sequence != anchor.sequence() || !prefix.digest.equals(anchor.digest()))
      throw new IllegalStateException("DELIVERY_PREFIX_MISMATCH");
  }

  public static List<RuntimeCommit> read(Map<String, Object> kafka, KafkaBatchLog.Binding binding,
      PowerChannel.Start start, SamplingChannel.Writer writer, RuntimeAccess.Control control,
      RuntimeArchive archive) {
    var grant = writer.authority();
    var codec = new RuntimeJsonCodec();
    var frames = new ArrayList<RuntimeCommit>();
    control.check(start.receipt(), grant);
    var latest = control.latest(start.receipt(), grant).orElseThrow(PowerLog::unknown);
    if (latest.outcome() != Outcome.COMMITTED) throw unknown();

    try (var log = new KafkaBatchLog(kafka, binding)) {
      log.readCommitted(bytes -> {
        if (frames.size() >= start.route().maxRecords() + start.marks().size()) throw unknown();
        var frame = codec.read(new String(bytes, UTF_8), RuntimeCommit.class);
        var head = codec.reference(frame);
        var previous = frames.isEmpty() ? writer.origin() : codec.reference(frames.get(frames.size() - 1));
        var before = new Authority(previous, grant.ownerEpoch(), grant.permitId(),
            Map.of(grant.nextPositions().keySet().iterator().next(), previous.commitSeq()), grant.stateFormat(), null);
        frame.requireAppend(before);
        var original = control.original(start.receipt(), grant, head).orElseThrow(PowerLog::unknown);
        if (!Arrays.equals(bytes, codec.write(frame).getBytes(UTF_8))
            || !Arrays.equals(bytes, archive.read(head.frameDigest()))
            || original.outcome() != Outcome.COMMITTED || !previous.equals(original.before())
            || !head.equals(original.candidate()) || frame.inputs().size() != 1
            || !frame.inputs().get(0).channelId().value().equals("input")
            || frame.inputs().get(0).nextPosition() != head.commitSeq()
            || !original.beforePositions().equals(Map.of("input", previous.commitSeq()))
            || !original.afterPositions().equals(Map.of("input", head.commitSeq())))
          throw unknown();
        frames.add(frame);
      });
    }
    if (frames.isEmpty() || !latest.candidate().equals(codec.reference(frames.get(frames.size() - 1)))
        || !control.latest(start.receipt(), grant).equals(Optional.of(latest)))
      throw unknown();
    return List.copyOf(frames);
  }

  private static IllegalStateException unknown() { return new IllegalStateException("QUERY_ORIGINAL_COMMIT"); }
}
