package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 固定 Worker 会话的逐笔告警回调。只给出原件位置，控制端必须独立查证，不接收回执声明。 */
public record AlarmDeliveryCall(String operation, Identity invocation, IdentityProof host, Receipt receipt,
                                Identity request, PackageDigest bindings, PackageDigest graph, long epoch, Owner owner,
                                long sequence, Boundary frame, Identity effect, Identity attempt, Mark mark) {
  public static final String HOLD = "alarm-hold";
  public static final String CONFIRM = "alarm-confirm";
  public static final String ORIGINAL = "alarm-original";

  public enum Status { EMPTY, NOT_FOUND, NOT_SENT, UNKNOWN, CONFIRMED }

  public record Mark(long sequence, PackageDigest digest) {
    public Mark {
      if (sequence < 1 || digest == null) throw new IllegalArgumentException("ALARM_MARK_INVALID");
    }
  }

  /** 责任序号与物理日志位置分开。即使后来已确认，也必须保留发送前原锚和原尝试的摘要。 */
  public record Held(long sequence, Mark reserve, PackageDigest digest) {
    public Held {
      if (sequence < 1 || reserve == null || digest == null) throw new IllegalArgumentException("ALARM_HELD_INVALID");
    }

    public static Held of(long sequence, Mark reserve, PackageDigest bindings, long epoch,
                          Boundary scanned, Boundary release, Identity envelope, RuntimeDelivery original) {
      var fields = List.of("alarm-held-v1", sequence, reserve, bindings, epoch, scanned, release, envelope, original);
      return new Held(sequence, reserve, PackageDigest.ofBytes(WorkerPreparationCodec.write(fields).getBytes(UTF_8)));
    }
  }

  public record Owner(Boundary head, long epoch, Identity permit, long next, CodecRef format) {
    public Owner {
      List.of(head, permit, format);
      if (epoch < 1 || next < 0) throw new IllegalArgumentException("ALARM_OWNER_INVALID");
    }
    public Authority authority() {
      return new Authority(head, epoch, permit, Map.of(new Identity("input"), next), format, null);
    }
    public static Owner of(Authority current) {
      var next = current.nextPositions().get(new Identity("input"));
      if (current.unresolved() != null || current.nextPositions().size() != 1 || next == null)
        throw new SecurityException("ALARM_OWNER_INVALID");
      return new Owner(current.head(), current.ownerEpoch(), current.permitId(), next, current.stateFormat());
    }
  }

  public AlarmDeliveryCall {
    List.of(operation, invocation, host, receipt, request, bindings, graph, owner, frame);
    if (!supports(operation) || ORIGINAL.equals(operation) != (mark == null)
        || !host.workerId().equals(receipt.workerId()) || !host.sessionId().equals(receipt.sessionId())
        || !Receipt.OPERATORS_PREPARED.equals(receipt.state()) || epoch < 1 || sequence < 0
        || !frame.partition().equals(owner.head().partition()))
      throw new IllegalArgumentException("ALARM_CALLBACK_INVALID");
    // 零序只询问原命令的最新持有点，不能用缺失的尝试号代表空持有。
    if (sequence == 0) {
      if (!ORIGINAL.equals(operation) || frame.commitSeq() != 0 || effect != null || attempt != null)
        throw new IllegalArgumentException("ALARM_CALLBACK_INVALID");
    } else if (frame.commitSeq() < 1 || effect == null || !RuntimeIdentities.attemptId(effect, 1).equals(attempt))
      throw new IllegalArgumentException("ALARM_CALLBACK_INVALID");
  }

  public static boolean supports(String operation) {
    return HOLD.equals(operation) || CONFIRM.equals(operation) || ORIGINAL.equals(operation);
  }

  public PackageDigest digest() {
    return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(UTF_8));
  }

  /** 操作名同时进入路由、规范请求和回包，旧查询不能改路径重放为持有或确认。 */
  public void requireSession(AlarmChannel.Start start) {
    var writer = start.deliveryWriter();
    if (!host.equals(start.host()) || !receipt.equals(start.receipt()) || !bindings.equals(start.digest())
        || !request.value().equals(start.delivery().requestId()) || epoch != writer.deliveryEpoch()
        || !writer.origin().partition().equals(owner.head().partition()) || writer.epoch() != owner.epoch()
        || !writer.permit().equals(owner.permit()) || !writer.format().equals(owner.format())
        || sequence == 0 && !writer.origin().equals(frame))
      throw new SecurityException("ALARM_CALLBACK_DENIED");
  }

  /** created 只对应本次持有事务首次追加并提交成功。持有后仍须核当前独立见证和实时写权。 */
  public record Reply(String operation, Identity invocation, PackageDigest requestDigest,
                      Boundary compute, int candidates, long notSent, long unknown, long confirmed,
                      Status status, Mark mark, Held latest, boolean created) {
    public Reply {
      List.of(operation, invocation, requestDigest, compute, status);
      if (!supports(operation) || candidates < 0 || notSent < 0 || unknown < 0 || unknown > 1 || confirmed < 0
          || (status == Status.UNKNOWN || status == Status.CONFIRMED) != (mark != null)
          || status == Status.NOT_SENT && notSent == 0 || status == Status.UNKNOWN && unknown != 1
          || status == Status.CONFIRMED && confirmed == 0
          || (confirmed == 0 && unknown == 0) != (latest == null)
          || latest != null && latest.sequence() != Math.addExact(confirmed, unknown)
          || created && (!HOLD.equals(operation) || status != Status.UNKNOWN || candidates != 0)
          || CONFIRM.equals(operation) && status != Status.CONFIRMED
          || HOLD.equals(operation) && mark == null)
        throw new IllegalArgumentException("ALARM_REPLY_INVALID");
    }

    public void require(AlarmDeliveryCall call) {
      long held = Math.addExact(confirmed, unknown);
      long committed = Math.addExact(held, notSent);
      long seq = call.sequence();
      if (!operation.equals(call.operation()) || !invocation.equals(call.invocation())
          || !requestDigest.equals(call.digest()) || !compute.equals(call.owner().head())
          || (seq == 0 ? status != (unknown == 1 ? Status.UNKNOWN : held == 0 ? Status.EMPTY : Status.CONFIRMED)
              : status != (seq <= confirmed ? Status.CONFIRMED : seq <= held ? Status.UNKNOWN
                  : seq <= committed ? Status.NOT_SENT : Status.NOT_FOUND))
          || status == Status.UNKNOWN && !mark.equals(latest.reserve())
          || seq > 0 && seq <= committed && (call.frame().commitSeq() > compute.commitSeq()
              || call.frame().commitSeq() == compute.commitSeq() && !call.frame().equals(compute))
          || (created || CONFIRM.equals(operation) || HOLD.equals(operation) && status == Status.UNKNOWN)
              && !Objects.equals(mark, call.mark()))
        throw new IllegalStateException("ALARM_REPLY_MISMATCH");
    }
  }
}
