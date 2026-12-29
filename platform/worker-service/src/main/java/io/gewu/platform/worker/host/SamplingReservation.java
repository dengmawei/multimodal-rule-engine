package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 固定会话的被动准备协议。只证明 START 的原始空态，不接受外部指定的恢复位置或权限。 */
public final class SamplingReservation {
  private SamplingReservation() {}

  public record Key(IdentityProof host, Command command) {}
  public record Planning(String discovery, String discovered, String resolution, String resolved) {}

  public record Reserve(IdentityProof host, Command command, Identity version, CodecRef format,
                        PackageDigest fingerprint, PackageDigest partitionDigest, String partitionPayload,
                        Map<String, Planning> proofs, SnapshotRef ref, String snapshot, OperatorPlanAdmission.Target target) {
    public Reserve {
      List.of(host, command, version, format, fingerprint, partitionDigest, partitionPayload, ref, snapshot, target);
      proofs = Map.copyOf(proofs);
    }

    /** 在 Worker 重验两个规划回执、冻结资产、完整分键和预算，不能只比较控制端传来的摘要。 */
    Compiled compile(Set<String> capabilities) {
      if (!target.capabilities().equals(capabilities) || !target.progress().isEmpty())
        throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");
      var space = new Identity(command.spaceId());
      var scope = new ReadScope(space, Set.of(ref.groupId()));
      if (!(new AssetBindingSnapshotJsonCodec().readAny(snapshot, ref, scope) instanceof MultiRoleSnapshot assets))
        throw new IllegalArgumentException("SAMPLING_SNAPSHOT_MISMATCH");

      var plan = command.plan();
      var layout = LogicalPartitionPlan.read(partitionDigest, partitionPayload);
      layout.request().requireGraph(plan);
      var evidence = new HashMap<Identity, Proof>();
      proofs.forEach((node, p) -> evidence.put(new Identity(node),
          Proof.capture(p.discovery(), p.discovered(), p.resolution(), p.resolved())));
      var members = assets.content().members().keySet();
      for (var node : plan.nodes()) {
        if (node.role() != ExecutionPlan.Role.SOURCE) continue;
        var resource = node.resourceSnapshots().get(ref.groupId());
        if (resource == null || !ref.contentDigest().equals(resource.contentDigest())
            || !resource.description().values().keySet().equals(members.stream().map(Identity::value)
                .collect(java.util.stream.Collectors.toSet())))
          throw new IllegalArgumentException("SAMPLING_SNAPSHOT_MISMATCH");
      }
      for (var stage : layout.request().stages()) {
        var expected = switch (stage.partition().keyDomain().value()) {
          case "asset" -> members;
          case "group" -> Set.of(ref.groupId());
          default -> throw new IllegalArgumentException("SAMPLING_PARTITION_DOMAIN_UNSUPPORTED");
        };
        if (!expected.equals(stage.members().stream().map(PartitionPlanner.Member::key)
            .collect(java.util.stream.Collectors.toSet())))
          throw new IllegalArgumentException("GRAPH_ASSIGNMENT_MISMATCH");
      }

      var resources = new Assets(new AssetResourceRef.ReadScope(space, Set.of()), Map.of(),
          Map.of(ref.contentDigest(), assets));
      var result = OperatorPlanAdmission.compile(plan, evidence, target, resources, layout.request(),
          PartitionPlanner.Strategy.STABLE);
      if (!result.fingerprint().equals(fingerprint) || !result.partitions().digest().equals(partitionDigest))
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

  /** 文件保留与分区实例同寿命。每个空键都绑定具体分区快照，空分区也有独立证据。 */
  private record Seed(Partition partition, CodecRef format, Map<String, Long> positions,
                      SamplingFrame.Snapshot snapshot, List<BusinessKey> keys,
                      List<Boundary> inbox, List<RuntimeDelivery> delivery) {}

  private static PackageDigest digest(Object value) {
    return PackageDigest.ofBytes(WorkerPreparationCodec.write(value).getBytes(UTF_8));
  }

  record FileProof(Path path, PackageDigest digest, int size) {
    static FileProof save(SamplingGraph graph, SamplingGraph.Passive passive, CodecRef format) throws IOException {
      var kernel = passive.kernel();
      var id = kernel.id;
      var partition = new Partition(id.spaceId(), id.runScope(), id.version(), id.stageId(), id.partitionId());
      var keys = kernel.keys().stream().sorted(Comparator.comparing(Identity::value))
          .map(value -> new BusinessKey(kernel.topology.domain(), value)).toList();
      var state = kernel.restore(List.of());
      if (!state.cells.isEmpty() || !state.ticks.isEmpty()) throw new IllegalStateException("GRAPH_INITIAL_STATE");
      var snapshot = new SamplingFrame.Snapshot(passive.base(), List.of(), List.of(), null);
      var seed = new Seed(partition, format, Map.of("input", 0L), snapshot, keys, List.of(), List.of());
      var bytes = WorkerPreparationCodec.write(seed).getBytes(UTF_8);
      if (bytes.length > WorkerPreparationCodec.MAX_BYTES) throw new IllegalStateException("GRAPH_STATE_LIMIT");
      var path = graph.originFile();
      Files.write(path, bytes, StandardOpenOption.WRITE, StandardOpenOption.SYNC, LinkOption.NOFOLLOW_LINKS);
      return new FileProof(path, PackageDigest.ofBytes(bytes), bytes.length);
    }

    Origin read() throws IOException {
      byte[] bytes;
      try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
        bytes = in.readNBytes(size + 1);
      }
      if (bytes.length != size || !digest.equals(PackageDigest.ofBytes(bytes)))
        throw new IllegalStateException("RECOVERY_BASE_MISMATCH");
      var seed = WorkerPreparationCodec.read(bytes, Seed.class);
      var encoded = SamplingFrameCodec.write(seed.snapshot());
      var state = SamplingFrameCodec.read(encoded);
      if (!state.cells().isEmpty() || !state.upstream().isEmpty() || state.receipt() != null
          || !seed.inbox().isEmpty() || !seed.delivery().isEmpty())
        throw new IllegalStateException("GRAPH_INITIAL_STATE");

      var head = new Boundary(seed.partition(), 0, 0, digest);
      var checkpoint = PackageDigest.ofBytes(encoded);
      var cells = seed.keys().stream().map(key -> new Cell(key,
          SamplingReservation.digest(List.of(checkpoint, key, state.cells())))).toList();
      return new Origin(head, seed.positions(), seed.format(), checkpoint,
          SamplingReservation.digest(List.of("inbox", head, seed.inbox())),
          SamplingReservation.digest(List.of("delivery", head, seed.delivery())), cells);
    }
  }
}
