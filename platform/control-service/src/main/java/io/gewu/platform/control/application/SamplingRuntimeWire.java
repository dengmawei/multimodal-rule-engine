package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.TransferChecks.Reservation;
import io.gewu.platform.plan.OperatorPlanAdmission.Target;
import io.gewu.platform.plan.SamplingAdmission;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;

/** 固定会话的被动预留与反向核权。仅内部双方使用，原文不得进入浏览器或日志。 */
public final class SamplingRuntimeWire {
  private SamplingRuntimeWire() {}

  public record Reserve(IdentityProof host, WorkerPreparation.Command command, Identity version, CodecRef format,
                        PackageDigest fingerprint, PackageDigest partitionDigest, String partitionPayload,
                        Map<String, SamplingAdmission.Receipt> proofs, AssetBindingSnapshot.SnapshotRef ref,
                        String snapshot, Target target) {}
  public record Key(IdentityProof host, WorkerPreparation.Command command) {}
  public record Origin(Boundary head, Map<String, Long> positions, CodecRef format, PackageDigest checkpoint,
                       PackageDigest inbox, PackageDigest delivery, List<Cell> cells) {
    Image initial() {
      if (!Map.of("input", 0L).equals(positions) || head.commitSeq() != 0)
        throw new IllegalArgumentException("UNVERIFIED_INITIAL_HEAD");
      return new Image(head, positions, format, checkpoint, inbox, delivery, cells,
          List.of(), Set.of(), Set.of(), false, false);
    }
  }
  public record Prepared(Receipt receipt, Reservation reservation, List<Origin> origins, long restoreBytes) {
    static Prepared event(io.gewu.platform.plan.EventChannel.Prepared proof) {
      var budget = proof.reservation();
      var reservation = new Reservation(budget.session(), budget.fingerprint(), budget.packages(), budget.slots(),
          budget.stateBytes(), budget.timers(), budget.recoveryBytes());
      var origins = proof.origins().stream().map(row -> new Origin(row.head(), row.positions(), row.format(),
          row.checkpoint(), row.inbox(), row.delivery(),
          row.cells().stream().map(cell -> new Cell(cell.key(), cell.content())).toList())).toList();
      return new Prepared(proof.receipt(), reservation, origins, proof.restoreBytes());
    }
  }
  public record Owner(Boundary head, long ownerEpoch, Identity permitId, Map<String, Long> nextPositions,
                      CodecRef stateFormat) {
    Authority authority() {
      var positions = new HashMap<Identity, Long>();
      nextPositions.forEach((key, next) -> positions.put(new Identity(key), next));
      return new Authority(head, ownerEpoch, permitId, positions, stateFormat, null);
    }
  }
  public record Call(IdentityProof host, Receipt receipt, Owner owner, RuntimeCommit frame, Lookup proof,
                     Boundary candidate, Long epoch, PackageDigest bindings) {}
  public record Reply(PackageDigest requestDigest, PartitionAuthority.Attempt attempt) {}
}
