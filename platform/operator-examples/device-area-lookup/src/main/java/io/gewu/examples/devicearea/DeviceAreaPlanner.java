package io.gewu.examples.devicearea;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 规则只选择资产目录修订。宿主按空间授权查询资源，插件配置不能指定网络位置。 */
public final class DeviceAreaPlanner implements OperatorPlanner, PortDescriber {
  static final Identity RESOURCE = new Identity("device-area");
  static final String REVISION = "dimensionRevision";
  static final String OUTPUT = "device-area-result";
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
  private static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);
  private static final EventContract.KeySemantics DEVICE =
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));

  @Override
  public ValidationResult validateConfig(ConfigView config) {
    var values = config.value().values();
    if (Set.of(REVISION, "auditAfterLookup").containsAll(values.keySet())
        && (!values.containsKey("auditAfterLookup") || values.get("auditAfterLookup") instanceof PublicValue.BooleanValue)
        && config.value().values().get(REVISION) instanceof PublicValue.TextValue text
        && TOKEN.matcher(text.value()).matches()) {
      return new ValidationResult(List.of());
    }
    return new ValidationResult(List.of(new Diagnostic("DEVICE_AREA_REVISION_REQUIRED", Diagnostic.Severity.ERROR,
        Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "/" + REVISION, null),
        "配置仅接受固定资产目录修订，使用 1 至 64 个字母、数字、下划线或短横线，首字符为字母或数字。",
        null, false, null)));
  }

  @Override
  public PortShape describePorts(ConfigView config) {
    return new PortShape(List.of(port("in", "measurement", PortContract.Direction.INPUT, Set.of("GOOD")),
        port("out", OUTPUT, PortContract.Direction.OUTPUT, Set.of("GOOD", "UNKNOWN"))));
  }

  private static PortContract port(String id, String kind, PortContract.Direction direction, Set<String> quality) {
    var required = new PortContract.EventRequirement(Set.of(kind), APPEND, EventContract.TimeDomain.EVENT_TIME,
        List.of(), quality, false, false);
    var rule = direction == PortContract.Direction.INPUT ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED;
    return new PortContract(id, direction, kind, new PortContract.Cardinality(1, 1), required, rule, null);
  }

  @Override
  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    if (!validateConfig(config).valid()) throw new IllegalArgumentException("DEVICE_AREA_REVISION_REQUIRED");
    var resource = context.resources().get(RESOURCE);
    if (resource == null || resource.kind() != ResourceSnapshot.Kind.EXTERNAL_RESOURCE
        || !resource.permittedActions().equals(Set.of("read"))
        || !Map.of(REVISION, config.value().values().get(REVISION)).equals(resource.description().values())) {
      throw new IllegalArgumentException("DEVICE_AREA_AUTHORIZED_REVISION_REQUIRED");
    }

    var fields = Map.of("area", field(false), "status", field(true), REVISION, field(true), "inputEventId", field(true));
    var event = new EventContract(new Identity(OUTPUT), Set.of(OUTPUT), fields, DEVICE,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(APPEND, List.of(), true), Set.of("GOOD", "UNKNOWN"));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), DEVICE),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("event-time"),
            false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.STRICT, APPEND, new Identity("append"), new Identity("default"));

    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), describePorts(config), Map.of("out", event), List.of(), requirements,
        Map.of(RESOURCE, resource.contentDigest()), Set.of("STRICT_ASYNC_V1", "PACKAGE_ASYNC_EXECUTOR_V1"), List.of());
  }

  private static EventContract.Field field(boolean required) {
    return new EventContract.Field(ValueType.Primitive.STRING, required, null, null);
  }
}
