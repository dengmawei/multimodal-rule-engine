package io.gewu.platform.plan;

import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import java.util.*;

/** 工作台核对原修订后导出的资产引用与建点意图。意图本身不授予写权。 */
public record SamplingResources(List<SnapshotRef> snapshots, Map<String, Selection> outputs) {
  public SamplingResources {
    snapshots = List.copyOf(snapshots);
    outputs = Map.copyOf(outputs);
    if (snapshots.isEmpty()) throw new IllegalArgumentException("SAMPLING_SNAPSHOT_REQUIRED");
  }

  public record Selection(String directoryRevision, String targetJson, List<String> excluded, List<String> create) {
    public Selection {
      excluded = List.copyOf(excluded);
      create = List.copyOf(create);
      if (new HashSet<>(excluded).size() != excluded.size() || new HashSet<>(create).size() != create.size())
        throw new IllegalArgumentException("POINT_SCOPE_MISMATCH");
    }
  }
}
