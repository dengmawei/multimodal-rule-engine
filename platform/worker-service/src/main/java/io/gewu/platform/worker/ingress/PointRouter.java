package io.gewu.platform.worker.ingress;

import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/** 同一条流上的固定均温计划。会话由消费线程驱动，执行池由宿主持有，不能在池内等待自身。 */
public final class PointRouter {
  public record Selection(String body, SnapshotRef reference, long validityMillis) {}

  /** 空列表且非重读表示该设备未被本计划选中，仍保留真实来源位置。 */
  public record Step(RecordPosition source, List<PointGroup.Result> groups, boolean duplicate) {
    public Step { groups = List.copyOf(groups); }
  }

  record Message(List<Reading> readings) {
    Reading first() { return readings.get(0); }
    RecordPosition source() { return first().source(); }
  }

  private final DataStreamContract stream;
  private final PackageDigest planDigest;
  private final Executor executor;
  private final Map<Identity, PointGroup> groups = new HashMap<>();
  private final Map<Identity, List<Identity>> byDevice = new HashMap<>();
  private final Map<Integer, Message> cursors = new HashMap<>();
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  public PointRouter(List<Selection> selections, ReadScope current) {
    this(selections, current, Runnable::run);
  }

  public PointRouter(List<Selection> selections, ReadScope current, Executor executor) {
    this.executor = Objects.requireNonNull(executor);
    selections = List.copyOf(selections);
    var snapshots = new AssetBindingSnapshotJsonCodec();
    var verified = selections.stream()
        .map(s -> snapshots.read(s.body(), s.reference(), current)).toList();
    if (verified.isEmpty()) throw new IllegalArgumentException("EMPTY_SELECTION");
    stream = verified.get(0).stream();

    for (int i = 0; i < verified.size(); i++) {
      var binding = verified.get(i);
      var id = binding.ref().groupId();
      if (!stream.equals(binding.stream())) throw new IllegalArgumentException("STREAM_MISMATCH");
      if (groups.containsKey(id)) throw new IllegalArgumentException("DUPLICATE_GROUP");

      groups.put(id, new PointGroup(binding, selections.get(i).validityMillis()));
      for (var member : binding.bindings().values())
        byDevice.computeIfAbsent(member.deviceId(), ignored -> new ArrayList<>()).add(id);
    }
    // 快照摘要已绑定完整流、解析与成员。物理拉取批量、线程数不参与计划身份。
    planDigest = PlanningFingerprint.of("point-group-mean-v1",
        selections.stream().map(s -> List.of(s.reference(), s.validityMillis())).toList());
  }

  public PackageDigest planDigest() { return planDigest; }

  StreamRef source() { return stream.ref(); }

  void requireAccess(ReadScope current) {
    if (current == null || !current.spaceId().equals(source().spaceId())
        || !current.groupIds().containsAll(groups.keySet())) throw new SecurityException("SCOPE_DENIED");
  }

  Message parse(int partition, long offset, String payload) {
    return new Message(codec.parse(stream, partition, offset, payload));
  }

  public Step accept(ReadScope current, int partition, long offset, String payload) {
    requireAccess(current);
    return route(current, List.of(parse(partition, offset, payload))).get(0);
  }

  /** 来源按分区顺序推进。旧前缀依赖同一 Kafka 实例的位置不可变，游标处再逐字段核对内容。 */
  synchronized List<Step> route(ReadScope current, List<Message> ordered) {
    requireAccess(current);
    if (ordered.isEmpty()) return List.of();

    var next = new HashMap<>(cursors);
    var duplicates = new BitSet();
    var inputs = new LinkedHashMap<Identity, List<Message>>();
    for (int i = 0; i < ordered.size(); i++) {
      var message = ordered.get(i);
      var source = message.source();
      var previous = next.get(source.partition());
      if (previous != null && source.position() <= previous.source().position()) {
        if (source.position() == previous.source().position() && !previous.equals(message))
          throw new IllegalStateException("SOURCE_CONFLICT");
        duplicates.set(i);
        continue;
      }

      next.put(source.partition(), message);
      for (var group : targets(message))
        inputs.computeIfAbsent(group, ignored -> new ArrayList<>()).add(message);
    }

    // 同组任务串行处理全部命中位置。各组没有共享可写状态，完成先后不影响返回顺序。
    var candidates = new HashMap<Identity, PointGroup>();
    var tasks = new HashMap<Identity, CompletableFuture<List<PointGroup.Result>>>();
    inputs.forEach((id, rows) -> {
      var candidate = groups.get(id).copy();
      candidates.put(id, candidate);
      tasks.put(id, CompletableFuture.supplyAsync(() -> rows.stream()
          .map(row -> candidate.evaluate(row.readings())).toList(), executor));
    });
    try {
      CompletableFuture.allOf(tasks.values().toArray(CompletableFuture[]::new)).join();
    } catch (CompletionException failure) {
      if (failure.getCause() instanceof RuntimeException cause) throw cause;
      throw failure;
    }

    // 全部成功才替换会话状态。按计划的机组次序还原一条报文的多组结果。
    var results = new HashMap<Identity, Iterator<PointGroup.Result>>();
    tasks.forEach((id, task) -> results.put(id, task.join().iterator()));
    var steps = new ArrayList<Step>();
    for (int i = 0; i < ordered.size(); i++) {
      var row = ordered.get(i);
      List<PointGroup.Result> values = duplicates.get(i) ? List.of()
          : targets(row).stream().map(id -> results.get(id).next()).toList();
      steps.add(new Step(row.source(), values, duplicates.get(i)));
    }

    groups.putAll(candidates);
    cursors.putAll(next);
    return List.copyOf(steps);
  }

  PointGroup group(Identity id) { return groups.get(id); }

  List<Identity> targets(Message row) {
    return byDevice.getOrDefault(row.first().deviceId(), List.of());
  }
}
