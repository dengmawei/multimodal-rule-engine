package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 事件时间入口的固定会话协议。预留不授写权，截止证明只供已确认接管同一前缀的分支使用。 */
public final class EventChannel {
  private EventChannel() {}

  public record Key(IdentityProof host, Command command) {}

  public record Reserve(IdentityProof host, Command command, Identity version, CodecRef format,
                        PackageDigest fingerprint, PackageDigest partitionDigest, String partitionPayload,
                        Map<String, SamplingAdmission.Receipt> proofs, AssetBindingSnapshot.SnapshotRef ref,
                        String snapshot, OperatorPlanAdmission.Target target, SamplingAdmission.Capacity capacity) {
    public Reserve {
      List.of(host, command, version, format, fingerprint, partitionDigest, partitionPayload, ref, snapshot,
          target, capacity);
      proofs = Map.copyOf(proofs);
    }

    public AssetBindingSnapshot assets() {
      var scope = new AssetBindingSnapshot.ReadScope(new Identity(command.spaceId()), Set.of(ref.groupId()));
      if (!(new AssetBindingSnapshotJsonCodec().readAny(snapshot, ref, scope) instanceof AssetBindingSnapshot single))
        throw new IllegalArgumentException("WINDOW_SNAPSHOT_MISMATCH");
      return single;
    }

    public OperatorPlanAdmission.Compiled compile(Set<String> capabilities) {
      if (!target.capabilities().equals(capabilities))
        throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");
      var result = new EventAdmission(proofs).compile(command.plan(), assets(), target, capacity);
      if (!result.fingerprint().equals(fingerprint) || !result.partitions().digest().equals(partitionDigest)
          || !result.partitions().payload().equals(partitionPayload))
        throw new IllegalArgumentException("GRAPH_ADMISSION_MISMATCH");
      return result;
    }
  }

  public record Reservation(IdentityProof session, PackageDigest fingerprint, Map<String, PackageDigest> packages,
                            int slots, long stateBytes, long timers, long recoveryBytes) {}
  public record Cell(BusinessKey key, PackageDigest content) {}
  public record Origin(Boundary head, Map<String, Long> positions, CodecRef format, PackageDigest checkpoint,
                       PackageDigest inbox, PackageDigest delivery, List<Cell> cells) {}
  public record Prepared(Receipt receipt, Reservation reservation, List<Origin> origins, long restoreBytes) {}

  public record Mark(String member, long nextOffset, long throughMillis, long plannedMillis, String proofId) {
    public Mark {
      new Identity(member);
      new Identity(proofId);
      if (nextOffset < 0 || throughMillis < 0 || plannedMillis < throughMillis)
        throw new IllegalArgumentException("INVALID_CUTOFF_PROOF");
    }
  }

  public record Start(IdentityProof host, Receipt receipt, SamplingChannel.Storage storage,
                      List<SamplingChannel.Writer> writers, long until, String sourceTopicId,
                      long nextOffset, List<Mark> marks) {
    public Start {
      writers = List.copyOf(writers);
      marks = List.copyOf(marks);
      if (!host.workerId().equals(receipt.workerId()) || !host.sessionId().equals(receipt.sessionId())
          || !storage.runId().equals(receipt.runId()) || sourceTopicId.isBlank()
          || storage.subscriber() != null || writers.size() != 3 || marks.isEmpty()
          || nextOffset <= storage.startOffset() || nextOffset - storage.startOffset() > storage.maxRecords())
        throw new IllegalArgumentException("INVALID_EVENT_CHANNEL");

      var proofs = new HashSet<String>();
      var members = new HashSet<String>();
      long previous = storage.startOffset();
      for (var mark : marks) {
        if (!proofs.add(mark.proofId()) || !members.add(mark.member()) || mark.plannedMillis() >= until
            || mark.nextOffset() < previous || mark.nextOffset() > nextOffset)
          throw new IllegalArgumentException("INVALID_CUTOFF_PROOF");
        previous = mark.nextOffset();
      }
    }

    public PackageDigest digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(UTF_8));
    }
  }

  /** 末端保留原始事件作为审计收据，不代表任何外部交付。 */
  public record Result(PackageDigest request, long nextOffset, List<SamplingChannel.Stage> stages,
                       List<SamplingChannel.Lane> lanes, List<String> values, long late, long started, long observed) {}
}
