package io.gewu.platform.contracts;

import java.math.BigDecimal;
import java.util.*;

/** 在整个有效区间内冻结计量点与覆盖关系。资产树上的父子关系不能替代计量包含关系。 */
public record MeteringScope(
    AssetResourceRef ref, long startMillis, long endMillis, List<Point> points) {
  public enum Direction { IMPORT, EXPORT, NET }
  public enum MultiplierOwner { SOURCE, RULE }

  /**
   * objects 为同一空间内最小互斥覆盖对象。仅 exhaustive 声明清单穷尽实际范围。
   * 来源已处理时 multiplier 记录原倍率，规则不再应用。includes 仅列直接子表。
   */
  public record Point(
      Identity pointId, Direction direction, String unit,
      MultiplierOwner multiplierOwner, BigDecimal multiplier,
      Set<Identity> objects, boolean exhaustive, Set<Identity> includes) {
    public Point {
      Checks.required(pointId, "pointId");
      Checks.required(direction, "direction");
      Checks.text(unit, "unit");
      Checks.required(multiplierOwner, "multiplierOwner");
      if (Checks.required(multiplier, "multiplier").signum() <= 0)
        throw new PointContractException("/multiplier", "INVALID_MULTIPLIER");

      objects = Set.copyOf(objects);
      includes = Set.copyOf(includes);
      if (objects.isEmpty()) throw new PointContractException("/objects", "EMPTY_COVERAGE");
    }
  }

  public MeteringScope {
    ref.requireKind(AssetResourceRef.Kind.METERING_SCOPE);
    if (startMillis >= endMillis) throw new PointContractException("/endMillis", "INVALID_RANGE");
    points = List.copyOf(points);
    if (points.isEmpty()) throw new PointContractException("/points", "EMPTY_SCOPE");

    var byId = new HashMap<Identity, Point>();
    var parents = new HashMap<Identity, Integer>();
    for (int i = 0; i < points.size(); i++) {
      var point = points.get(i);
      if (byId.put(point.pointId(), point) != null)
        throw new PointContractException("/points/" + i + "/pointId", "DUPLICATE_METER");
      for (var child : point.includes()) parents.merge(child, 1, Integer::sum);
    }

    // 即使范围尚未穷尽，已知下级覆盖对象也须在上级列明。逐层剥离总表，拒绝自包含和间接环路。
    var roots = new ArrayDeque<Point>();
    for (int i = 0; i < points.size(); i++) {
      var point = points.get(i);
      if (!parents.containsKey(point.pointId())) roots.add(point);
      for (var id : point.includes()) {
        var child = byId.get(id);
        String path = "/points/" + i + "/includes";
        if (child == null) throw new PointContractException(path, "UNKNOWN_METER");
        if (!point.objects().containsAll(child.objects()))
          throw new PointContractException(path, "INCONSISTENT_COVERAGE");
      }
    }
    while (!roots.isEmpty()) {
      for (var id : roots.remove().includes()) {
        if (parents.merge(id, -1, Integer::sum) == 0) roots.add(byId.get(id));
      }
    }
    if (parents.values().stream().anyMatch(count -> count > 0))
      throw new PointContractException("/points", "METER_INCLUSION_CYCLE");
  }

  private Map<Identity, Point> index() {
    var byId = new HashMap<Identity, Point>();
    for (var point : points) byId.put(point.pointId(), point);
    return byId;
  }

  /** 分列核对保留原始选取顺序和重复引用，不代表可加。 */
  public List<Point> columns(List<Identity> selected, long from, long to) {
    return columns(selected, from, to, index());
  }

  private List<Point> columns(List<Identity> selected, long from, long to, Map<Identity, Point> byId) {
    if (from >= to || from < startMillis || to > endMillis)
      throw new PointContractException("/range", "SCOPE_OUT_OF_RANGE");
    if (selected.isEmpty()) throw new PointContractException("/selected", "EMPTY_SELECTION");

    var result = new ArrayList<Point>();
    for (int i = 0; i < selected.size(); i++) {
      var point = byId.get(selected.get(i));
      if (point == null) throw new PointContractException("/selected/" + i, "UNKNOWN_METER");
      result.add(point);
    }
    return List.copyOf(result);
  }

  /** 只证明范围可加。目标范围由调用方独立提供，读数完整性仍由汇总方核验。 */
  public void requireAdditive(List<Identity> selected, Set<Identity> target, long from, long to) {
    var byId = index();
    var members = columns(selected, from, to, byId);
    var ids = new HashSet<Identity>();
    for (int i = 0; i < members.size(); i++)
      if (!ids.add(members.get(i).pointId()))
        throw new PointContractException("/selected/" + i, "DUPLICATE_METER");

    var checked = new HashSet<Identity>();
    var covered = new HashSet<Identity>();
    for (int i = 0; i < members.size(); i++) {
      var point = members.get(i);
      String path = "/selected/" + i;

      // 未选择的中间表也不能掩盖上游总表与末级分表的包含关系。
      var descendants = new ArrayDeque<>(point.includes());
      while (!descendants.isEmpty()) {
        var child = descendants.remove();
        if (ids.contains(child)) throw new PointContractException(path, "INCLUDED_METER");
        if (checked.add(child)) descendants.addAll(byId.get(child).includes());
      }

      if (point.direction() != members.get(0).direction())
        throw new PointContractException(path, "DIRECTION_MISMATCH");
      if (!point.unit().equals(members.get(0).unit()))
        throw new PointContractException(path, "UNIT_MISMATCH");
      if (!point.exhaustive() || !Collections.disjoint(covered, point.objects()))
        throw new PointContractException(path, "UNPROVEN_ADDITIVITY");
      covered.addAll(point.objects());
    }
    if (!covered.equals(target)) throw new PointContractException("/target", "COVERAGE_MISMATCH");
  }
}
