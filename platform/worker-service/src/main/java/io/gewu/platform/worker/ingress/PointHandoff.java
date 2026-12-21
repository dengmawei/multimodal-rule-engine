package io.gewu.platform.worker.ingress;

import io.gewu.platform.plan.PointGroup;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.RecordPosition;
import io.gewu.platform.plan.PointGroup.Sample;
import java.util.*;

/** 固定均温计划的单槽交接。每次转换只构造候选，宿主原子替换整份进度后才释放前驱。 */
public final class PointHandoff {
  private PointHandoff() {}

  public enum Stage { INPUT, ASSOCIATE, MEAN, OUTPUT }

  /** 原始来源、运行和计划共同标识一次扇出。每组由冻结绑定唯一确定采样子项。 */
  public record BatchId(Identity run, PackageDigest plan, RecordPosition source) {}

  record Update(Identity group, Sample sample) {}

  record Pending(BatchId id, List<Update> updates, Map<String, Double> averages) {
    Pending {
      updates = List.copyOf(updates);
      averages = Map.copyOf(averages);
    }
  }

  record Progress(Identity run, PackageDigest plan, Map<Integer, Long> starts,
                  Map<Integer, Long> next, Map<Integer, Long> ends,
                  Map<String, PointGroup.State> groups, Map<String, Long> means,
                  Stage stage, Pending pending) {
    Progress {
      starts = Map.copyOf(starts);
      next = Map.copyOf(next);
      ends = Map.copyOf(ends);
      groups = Map.copyOf(groups);
      means = Map.copyOf(means);
      if ((stage == Stage.INPUT) != (pending == null))
        throw new IllegalStateException("INVALID_STAGE_INPUT");
    }

    static Progress initial(Identity run, PackageDigest plan, Map<Integer, Long> starts) {
      return new Progress(Objects.requireNonNull(run), plan, starts, starts,
          Map.of(), Map.of(), Map.of(), Stage.INPUT, null);
    }

    /** 冻结末端与批次分别保存。只在所有队首耗尽后跨过事务标记等不可见位置。 */
    Progress receive(PointRouter router, KafkaPointReader.Prefix prefix, boolean finished) {
      require(Stage.INPUT);
      if (prefix.ends().isEmpty()) return this;
      if (!ends.isEmpty() && !ends.equals(prefix.ends()))
        throw new IllegalStateException("ROUND_CHANGED");

      var positions = new HashMap<>(next);
      Pending batch = null;
      if (!prefix.ready().isEmpty()) {
        if (prefix.ready().size() != 1) throw new IllegalStateException("BATCH_OVERFLOW");
        var row = prefix.ready().get(0);
        var source = row.source();
        int partition = source.partition();
        if (!source.stream().equals(router.source()) || source.position() < next.get(partition)
            || source.position() >= prefix.ends().get(partition))
          throw new IllegalStateException("INVALID_SOURCE_INTERVAL");

        var updates = router.targets(row).stream().map(group ->
            new Update(group, Sample.of(router.group(group).resolve(row.readings())))).toList();
        batch = new Pending(new BatchId(run, plan, source), updates, Map.of());
        positions.put(partition, Math.incrementExact(source.position()));
      }
      if (finished) positions.putAll(prefix.ends());
      if (batch == null && !finished && !ends.isEmpty()) return this;
      return new Progress(run, plan, starts, positions, finished ? Map.of() : prefix.ends(),
          groups, means, batch == null ? Stage.INPUT : Stage.ASSOCIATE, batch);
    }

    /** 多组共享一条触发。任一组拒绝时不安装任何候选，原批次仍归关联阶段。 */
    Progress associate(PointRouter router) {
      require(Stage.ASSOCIATE);
      var candidates = new HashMap<>(groups);
      boolean complete = false;
      for (var update : pending.updates()) {
        var group = restore(router, update);
        var set = group.associate(group.restore(update.sample()));
        if (set.missing().isEmpty()) complete = true;
        candidates.put(update.group().value(), group.state());
      }
      // 纯等待或未订阅的报文无需占用均温计算令牌，直接交给宿主对账。
      return new Progress(run, plan, starts, next, ends, candidates, means,
          complete ? Stage.MEAN : Stage.OUTPUT, pending);
    }

    private PointGroup restore(PointRouter router, Update update) {
      var saved = groups.getOrDefault(update.group().value(), new PointGroup.State(0, List.of()));
      return router.group(update.group()).restore(saved);
    }

    private PointGroup.Association collection(PointRouter router, Update update) {
      var group = restore(router, update);
      return group.current(group.restore(update.sample()));
    }

    /** 仅完整集合沿原机组键转发。每组独立计数，等待和未选中报文只留下对账信息。 */
    Progress calculate(PointRouter router) {
      require(Stage.MEAN);
      var positions = new HashMap<>(means);
      var values = new HashMap<String, Double>();
      for (var update : pending.updates()) {
        var result = collection(router, update).finish();
        if (result.mean().isEmpty()) continue;
        var key = update.group().value();
        values.put(key, result.mean().getAsDouble());
        positions.merge(key, 1L, Math::addExact);
      }
      return new Progress(run, plan, starts, next, ends, groups, positions, Stage.OUTPUT,
          new Pending(pending.id(), pending.updates(), values));
    }

    PointRouter.Step output(PointRouter router) {
      require(Stage.OUTPUT);
      var results = new ArrayList<PointGroup.Result>();
      for (var update : pending.updates()) {
        var set = collection(router, update);
        var value = pending.averages().get(update.group().value());
        if (set.missing().isEmpty() != (value != null))
          throw new IllegalStateException("MISSING_STAGE_RESULT");
        results.add(new PointGroup.Result(set.sequence(), set.reading(), set.missing(), set.members(),
            value == null ? OptionalDouble.empty() : OptionalDouble.of(value)));
      }
      return new PointRouter.Step(pending.id().source(), results, false);
    }

    Progress acknowledge(BatchId id) {
      require(Stage.OUTPUT);
      if (!pending.id().equals(id)) throw new IllegalStateException("STALE_HANDOFF");
      return new Progress(run, plan, starts, next, ends, groups, means, Stage.INPUT, null);
    }

    private void require(Stage expected) {
      if (stage != expected) throw new IllegalStateException("STAGE_NOT_READY");
    }
  }
}
