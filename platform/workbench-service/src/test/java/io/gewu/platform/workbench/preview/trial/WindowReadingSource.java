package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 仅供隔离测试的来源契约。真实数据由试算脚本供给，任何启动正式连接器的尝试都必须失败。 */
public final class WindowReadingSource implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final String TYPE = "test.window-reading";
  private static final EventContract OUTPUT = new EventContract(new Identity("windowReading-v1"),
      Set.of("windowReading"), Map.of(
          "sampleId", new EventContract.Field(STRING, true, null, null),
          "value", new EventContract.Field(new ValueType.NullableType(new ValueType.DecimalType(30, 6)),
              true, "℃", "temperature"),
          "validUntil", new EventContract.Field(INT64, true, null, "exclusiveMillis")),
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key")),
      new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
      new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
      Set.of("GOOD", "BAD"));

  public ValidationResult validateConfig(ConfigView config) {
    if (!config.value().values().isEmpty()) throw new IllegalArgumentException("EMPTY_CONFIG_REQUIRED");
    return new ValidationResult(List.of());
  }

  public PortShape describePorts(ConfigView config) {
    var requirement = new PortContract.EventRequirement(OUTPUT.recordKinds(), OUTPUT.changeSemantics().modes(),
        OUTPUT.timeSemantics().domain(), List.of(), OUTPUT.qualityCodes(), false);
    return new PortShape(List.of(new PortContract("out", PortContract.Direction.OUTPUT, "source",
        new PortContract.Cardinality(1, 1), requirement, PortContract.OutputRule.RESOLVED, null)));
  }

  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var binding = context.binding();
    if (!TYPE.equals(binding.operatorType()) || !inputs.byPort().isEmpty())
      throw new IllegalArgumentException("SOURCE_BINDING_MISMATCH");
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), OUTPUT.keySemantics()),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1,
            false, false), new Identity("ordered"), NodeRequirements.AsyncMode.NONE, OUTPUT.changeSemantics().modes(),
        new Identity("upsert"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), TYPE, binding.packageDigest(), config, binding.configFingerprint(),
        describePorts(config), Map.of("out", OUTPUT), List.of(), requirements, Map.of(),
        Set.of("PORT_DISCOVERY_V1"), List.of());
  }

  public Operator create(ResolvedNode node, OperatorContext context) {
    throw new AssertionError("隔离试算不得实例化正式来源");
  }
}
