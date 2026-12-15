package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;

/** 停止后的显式续跑。检查点声明随新运行保存，方便超时或重启后查询原责任。 */
public final class SampleResume {
  private SampleResume() {}

  public enum State { CLAIMED, CONSUMED, RELEASED }

  public record Request(String requestId,String checkpointId,String runSpecFingerprint) {
    public Request {
      new Identity(requestId);
      new Identity(checkpointId);
      new PackageDigest(runSpecFingerprint);
    }
  }

  public record Claim(String operationId,String sourceOperationId,String checkpointId,String materialDigest,
      int confirmedPosition,String confirmedPrefix,String genesisPrefix,String sdkDigest,State state) {}

  public record PackageOrigin(String checkpointId,String recoveryReferenceId,String sourceOperationId) {}
}
