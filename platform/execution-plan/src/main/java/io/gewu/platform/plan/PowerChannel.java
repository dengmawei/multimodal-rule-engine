package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;

/** 正式功率图的被动预留。控制和固定 Worker 各自读取原计划及两阶段回执，不能接收进度值或写权。 */
public final class PowerChannel {
  private PowerChannel() {}

  public static Compiled compile(ExecutionPlan plan, BindingSnapshot snapshot,
                                 Map<String, SamplingAdmission.Receipt> receipts,
                                 Target target, SamplingAdmission.Capacity capacity) {
    if (!target.progress().isEmpty() || !target.reliableCutoff().isEmpty())
      throw new IllegalArgumentException("UNEXPECTED_CLOCK_POLICY");
    if (capacity.partitions() != 1 || !receipts.keySet().equals(Set.copyOf(PowerPlan.IDS)))
      throw new IllegalArgumentException("POWER_ADMISSION_MISMATCH");

    var source = PowerSource.restore(plan, snapshot);
    var proofs = new HashMap<Identity, Proof>();
    receipts.forEach((key, receipt) -> proofs.put(new Identity(key), receipt.proof()));
    var strict = new Target(target.capabilities(), target.formats(), target.resourceClasses(),
        Map.of(PowerPlan.INTEGRAL, RuntimeWindow.ProgressSource.VERIFIED_MARKER), Set.of(), target.atomicRecovery());
    return PowerPlan.compile(plan, source, proofs, strict, capacity);
  }

  public record Reserve(IdentityProof host, Command command, Identity version, CodecRef format,
                        PackageDigest fingerprint, PackageDigest partitionDigest, String partitionPayload,
                        Map<String, SamplingAdmission.Receipt> proofs, AssetBindingSnapshot.SnapshotRef ref,
                        String snapshot, Target target, SamplingAdmission.Capacity capacity) {
    public Reserve {
      List.of(host, command, version, format, fingerprint, partitionDigest, partitionPayload, ref, snapshot,
          target, capacity);
      proofs = Map.copyOf(proofs);
      if (!host.workerId().equals(command.workerId()) || !host.sessionId().equals(command.sessionId())
          || !host.sdkDigest().equals(format.packageDigest().value())
          || !version.value().equals("V" + command.graphRevision())
          || command.selectedStageId() != null || command.recoveryPoint() != null)
        throw new IllegalArgumentException("POWER_RESERVATION_MISMATCH");
    }

    public MultiRoleSnapshot assets() {
      var scope = new AssetBindingSnapshot.ReadScope(new Identity(command.spaceId()), Set.of(ref.groupId()));
      if (!(new AssetBindingSnapshotJsonCodec().readAny(snapshot, ref, scope) instanceof MultiRoleSnapshot roles))
        throw new IllegalArgumentException("POWER_SOURCE_MISMATCH");
      return roles;
    }

    public Compiled compile(Set<String> capabilities) {
      if (!target.capabilities().equals(capabilities))
        throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");

      var result = PowerChannel.compile(command.plan(), assets(), proofs, target, capacity);
      if (!result.fingerprint().equals(fingerprint) || !result.partitions().digest().equals(partitionDigest)
          || !result.partitions().payload().equals(partitionPayload))
        throw new IllegalArgumentException("GRAPH_ADMISSION_MISMATCH");
      return result;
    }
  }
}
