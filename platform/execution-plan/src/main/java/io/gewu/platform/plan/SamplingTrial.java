package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import java.util.*;

/** 单次试算的固定输入与捕获协议。没有运行许可、游标、交付客户端或可恢复的正式状态。 */
public final class SamplingTrial {
  private SamplingTrial() {}

  public record Row(String sourceNodeId, String assetId, long atMillis, Map<String, Double> values) {
    public Row {
      new Identity(sourceNodeId);
      new Identity(assetId);
      require(values != null && !values.isEmpty() && values.size() <= 32
          && values.values().stream().allMatch(v -> v != null && Double.isFinite(v)), "TRIAL_VALUES_INVALID");
      values = Collections.unmodifiableMap(new TreeMap<>(values));
    }
  }

  /** startMillis 及以前的输入只预热计算。发布和断言都在 (startMillis, endMillis]。 */
  public record Fixture(long startMillis, long endMillis, List<Row> rows, int captureLimit) {
    public Fixture {
      require(rows != null && !rows.isEmpty() && rows.size() <= 128 && captureLimit > 0 && captureLimit <= 512,
          "TRIAL_INPUT_LIMIT");
      rows = List.copyOf(rows);
      long first = rows.get(0).atMillis();
      require(first >= 0 && startMillis >= 0 && endMillis > startMillis && endMillis <= 253402300799999L
          && endMillis - Math.min(first, startMillis) <= 60_000, "TRIAL_WINDOW_INVALID");
      long previous = first;
      for (var row : rows) {
        require(row.atMillis() >= previous && row.atMillis() <= endMillis, "TRIAL_CLOCK_INVALID");
        previous = row.atMillis();
      }
    }

    public String digest() {
      return PackageDigest.ofBytes(WorkerPreparationCodec.write(this)
          .getBytes(java.nio.charset.StandardCharsets.UTF_8)).value();
    }
  }

  public record Command(String spaceId, String runScope, ExecutionPlanCodec.Frozen frozen,
                        String selectedNodeId, Fixture fixture) {}

  /** 一条回调、等待或定时决策。只有 EMITTED 与 PUBLISHED 的 fields 可以计入断言。 */
  public record Observation(int position, long atMillis, String nodeId, String objectId, String port,
                            String status, String fields) {}
  public record Evidence(String runScope, String planFingerprint, String fixtureDigest, String selectedNodeId,
                         List<String> nodes, int processed, int total, boolean truncated, List<Observation> observations) {}

  public static List<NodeSpec> scope(ExecutionPlan plan, String selected) {
    var description = SamplingPlan.compile(plan);
    var nodes = new HashMap<String, NodeSpec>();
    plan.nodes().forEach(n -> nodes.put(n.resolved().nodeId().value(), n));
    require(nodes.size() <= 64, "TRIAL_PLAN_LIMIT");
    var wanted = new HashSet<String>();
    if (selected != null) {
      require(nodes.containsKey(selected), "TRIAL_NODE_UNKNOWN");
      wanted.add(selected);
      var reverse = new ArrayList<>(description.nodes());
      Collections.reverse(reverse);
      for (var node : reverse) if (wanted.contains(node.nodeId())) {
        for (var route : description.routes()) if (node.nodeId().equals(route.toNode())) wanted.add(route.fromNode());
      }
    }
    return description.nodes().stream().filter(n -> selected == null || wanted.contains(n.nodeId()))
        .map(n -> nodes.get(n.nodeId())).toList();
  }

  /** 用户只给出图内角色。设备、点、流和空间均由授权后冻结的来源投影确定。 */
  public static ObjectValue points(String space, NodeSpec source, Row row) {
    require(source != null && source.role() == Role.SOURCE
        && source.resolved().nodeId().value().equals(row.sourceNodeId()), "TRIAL_SOURCE_DENIED");
    var assets = source.resourceSnapshots().values().iterator().next().description();
    var member = assets.values().get(row.assetId());
    require(member instanceof ObjectValue, "TRIAL_ASSET_DENIED");
    var points = (ObjectValue) ((ObjectValue) member).values().get("points");
    for (var role : row.values().keySet()) {
      var value = points.values().get(role);
      require(value instanceof ObjectValue point && new TextValue(space).equals(point.values().get("space"))
          && source.resolved().outputContracts().containsKey(role), "TRIAL_ROLE_DENIED");
    }
    return points;
  }

  public static void require(boolean condition, String code) {
    if (!condition) throw new IllegalArgumentException(code);
  }
}
