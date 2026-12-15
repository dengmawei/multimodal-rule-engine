package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.SampleCheckpoint;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.SampleResume;
import io.gewu.platform.plan.ExecutionPlanCodec;

/** 跨服务准备端口。持久回执的身份、包绑定和完成状态由适配器核对。 */
public interface RunPreparationAuthority {
  Actor authorize(String bearer, String spaceId);
  SampleObservation.Viewer authorizeObservation(String bearer,String spaceId);
  SampleResultPolicy.Reader authorizeSampleResults(String bearer,String spaceId);
  ExecutionPlanCodec.Frozen plan(String bearer, Actor actor, Command command);
  default ExecutionPlanCodec.Frozen debugPlan(String bearer, Actor actor, Command command, String sessionId) {
    throw new io.gewu.platform.control.domain.RunStartException("DEBUG_FROZEN_PLAN_AUTHORITY_REQUIRED", 503);
  }
  boolean acquired(Row row, Reference reference);
  void acquire(String bearer, Row row, Reference reference);
  boolean acquiredRecovered(Row row,Reference reference,SampleResume.PackageOrigin origin);
  void acquireRecovered(String bearer,Row row,Reference reference,SampleResume.PackageOrigin origin);
  void close(Row row, Reference reference);
  SampleCheckpoint.PackageProof queryRecovery(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference);
  SampleCheckpoint.PackageProof protectRecovery(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference);
  SampleCheckpoint.PackageProof releaseRecovery(Row row,SampleCheckpoint.Progress checkpoint,SampleCheckpoint.Reference reference);
}
