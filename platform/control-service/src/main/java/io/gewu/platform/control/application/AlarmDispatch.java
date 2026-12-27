package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import java.util.*;

import static io.gewu.platform.control.domain.RunTransfer.require;

/** 只接收独立受信来源登记的前缀证明。运行请求不能提交进度，不能用控制时钟代替成员证明。 */
public final class AlarmDispatch {
  private AlarmDispatch() {}

  public record Approval(String spaceId, String operationId, String fingerprint, String snapshotDigest,
                         String sourceTopicId, long nextOffset, Map<String, String> deviceIssuers,
                         List<AlarmChannel.Mark> marks, long expiresAtMillis) {
    public Approval {
      deviceIssuers = Map.copyOf(deviceIssuers);
      marks = List.copyOf(marks);
      new PackageDigest(snapshotDigest);
      require(!marks.isEmpty(), "TRUSTED_PROGRESS_REQUIRED");
      for (var mark : marks)
        require(mark.issuer().equals(deviceIssuers.get(mark.device())), "MARKER_ISSUER_MISMATCH");
    }
  }

  static Approval approved(Approval[] grants, Scope scope, SamplingChannel.Storage storage) {
    var rows = Arrays.stream(grants).filter(row -> scope.space().value().equals(row.spaceId())
        && scope.run().value().equals(row.operationId()) && storage.planFingerprint().equals(row.fingerprint())
        && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    require(rows.size() == 1 && AlarmPlan.RULE.equals(scope.rules()), "TRUSTED_PROGRESS_REQUIRED");
    return rows.get(0);
  }

  static AlarmChannel.Start issue(SamplingLifecycle.Ready ready, WorkerPreparation.Receipt receipt,
      State state, SamplingChannel.Storage route, Approval approval, long until) {
    var command = ready.command();
    var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
    require(AlarmPlan.uses(command.plan()) && route.runId().equals(command.runScope())
        && command.spaceId().equals(route.spaceId())
        && command.plan().planFingerprint().value().equals(route.planFingerprint())
        && approval.snapshotDigest().equals(snapshot.ref().contentDigest().value()), "ALARM_SOURCE_MISMATCH");

    var start = new AlarmChannel.Start(ready.worker().identity(), receipt, EventDispatch.storage(command, route),
        EventDispatch.writers(ready, state), Math.min(until, approval.expiresAtMillis()),
        approval.sourceTopicId(), approval.nextOffset(), approval.marks());
    start.requireSource(snapshot);
    return start;
  }
}
