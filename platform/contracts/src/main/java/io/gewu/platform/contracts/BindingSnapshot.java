package io.gewu.platform.contracts;

/** 两代快照共享精确引用与持有生命周期，消费者按格式选择各自的解析语义。 */
public sealed interface BindingSnapshot permits AssetBindingSnapshot, MultiRoleSnapshot {
  int formatVersion();
  AssetBindingSnapshot.SnapshotRef ref();
}
