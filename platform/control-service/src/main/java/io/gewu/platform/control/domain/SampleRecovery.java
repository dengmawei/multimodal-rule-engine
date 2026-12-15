package io.gewu.platform.control.domain;

import io.gewu.platform.control.domain.RunStart.WorkerCommand;

/** 原运行的接管决定。开始时固定恢复前缀及候选会话，激活时只接纳该命令的就绪证明。 */
public final class SampleRecovery {
  private SampleRecovery() {}

  public static final String FENCED="FENCED";
  public static final String ACTIVE="ACTIVE";
  public static final String SUPERSEDED="SUPERSEDED";

  public record Decision(String operationId,String recoveryId,long expectedGateRevision,String priorCommandId,
      String priorSessionId,String priorAuthority,String targetCommandId,String targetWorkerId,String targetSessionId,
      String targetSdkDigest,String targetCommandDigest,String genesisPrefix,int protectedPosition,String protectedPrefix,
      int acceptedPosition,String state) {
    public boolean pending() { return FENCED.equals(state); }

    public WorkerCommand candidate() {
      return new WorkerCommand(operationId,targetCommandId,targetWorkerId,targetSessionId,targetSdkDigest,targetCommandDigest,
          "ISSUED",protectedPosition,protectedPrefix);
    }

    public Reply reply() {
      return new Reply(recoveryId,expectedGateRevision,priorSessionId,targetSessionId,targetWorkerId,targetCommandId,
          protectedPosition,protectedPrefix,acceptedPosition,state);
    }
  }

  public record Reply(String recoveryId,long expectedGateRevision,String priorSessionId,String targetSessionId,
      String targetWorkerId,String targetCommandId,int protectedPosition,String protectedPrefix,int acceptedPosition,String state) {}
}
