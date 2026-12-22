package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningContractChecks;
import io.gewu.platform.sdk.PortShape;
import java.util.*;

/** 编辑期只投影端口声明和已解析输出。候选匹配复用规划规则，不代表整图通过。 */
public record PortGuidance(List<String> kinds, int min, int max, String inheritedInputPort,
    List<Requirement> requirements, List<Check> checks) {
  public record Requirement(String path, String type, String unit, boolean nullable) {}
  public record Check(String nodeId, String portId, String code, String fieldPath) {}
  record Input(String nodeId, PortContract port) {}

  // 大图只给声明，避免预览响应随候选对数无界增长。
  static List<Input> candidates(Map<String, PortShape> nodes) {
    var inputs = new ArrayList<Input>();
    long outputs = 0;
    for (var entry : nodes.entrySet()) {
      for (var port : entry.getValue().ports()) {
        if (port.direction() == PortContract.Direction.INPUT)
          inputs.add(new Input(entry.getKey(), port));
        else outputs++;
      }
    }
    return inputs.size() * outputs <= 1024 ? inputs : List.of();
  }

  static PortGuidance project(String node, PortContract port, EventContract output, List<Input> inputs) {
    var rule = port.requirement();
    var requirements = rule.fields().stream()
        .map(f -> new Requirement(f.path(), typeName(f.type()), f.unit(), f.nullable())).toList();
    var checks = new ArrayList<Check>();
    if (output != null) {
      for (var input : inputs) {
        if (input.nodeId().equals(node)) continue;
        var mismatch = PlanningContractChecks.compare(input.port().requirement(), output);
        checks.add(new Check(input.nodeId(), input.port().portId(),
            mismatch == null ? "MATCH" : mismatch.code(), mismatch == null ? null : mismatch.fieldPath()));
      }
    }
    var kinds = output == null ? rule.acceptedKinds() : output.recordKinds();
    return new PortGuidance(kinds.stream().sorted().toList(), port.connections().min(),
        port.connections().max(), port.inheritedInputPort(), requirements, List.copyOf(checks));
  }

  private static String typeName(ValueType type) {
    if (type instanceof ValueType.Primitive primitive) return primitive.name();
    if (type instanceof ValueType.DecimalType decimal)
      return "DECIMAL(" + decimal.precision() + "," + decimal.scale() + ")";
    if (type instanceof ValueType.ArrayType array) return typeName(array.elementType()) + "[]";
    if (type instanceof ValueType.NullableType nullable) return typeName(nullable.type()) + "?";
    return "OBJECT";
  }
}
