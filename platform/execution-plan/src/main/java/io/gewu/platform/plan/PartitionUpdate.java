package io.gewu.platform.plan;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.*;
import java.util.Base64;
import java.util.List;

/** 冻结输入和恢复原文。二进制字段采用规范 Base64，避免调用者在验摘要后修改数组。 */
public record PartitionUpdate(Input input, String source, String delta, List<Output> outputs) {
  public PartitionUpdate {
    outputs = List.copyOf(outputs);
    if (!input.inputDigest().equals(digest(source))) {
      throw new IllegalArgumentException("PARTITION_INPUT_MISMATCH");
    }
    decode(delta);
  }

  public record Output(ResultDelivery delivery, String payload) {
    public Output {
      if (!delivery.payloadDigest().equals(digest(payload))) {
        throw new IllegalArgumentException("PARTITION_PAYLOAD_MISMATCH");
      }
    }
  }

  public static String encode(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  public static byte[] decode(String value) {
    byte[] bytes = Base64.getDecoder().decode(value);
    if (!encode(bytes).equals(value)) throw new IllegalArgumentException("PARTITION_ENCODING_INVALID");
    return bytes;
  }

  private static PackageDigest digest(String encoded) {
    return PackageDigest.ofBytes(decode(encoded));
  }

  public Candidate prepare(Permit writer, Boundary before) {
    var frame = new PartitionCommit(PartitionCommit.FORMAT, writer, before,
        Math.incrementExact(before.commitSeq()), input, digest(delta),
        outputs.stream().map(Output::delivery).toList());
    return new Candidate(frame, this);
  }

  /** 重读日志或接收外部候选时重新校验全部材料。位置、增量与输出不可拆分接管。 */
  public record Candidate(PartitionCommit frame, PartitionUpdate update) {
    public Candidate {
      if (!frame.input().equals(update.input()) || !frame.deltaDigest().equals(digest(update.delta()))
          || !frame.outbox().equals(update.outputs().stream().map(Output::delivery).toList())) {
        throw new IllegalArgumentException("PARTITION_MATERIAL_MISMATCH");
      }
    }
  }
}
