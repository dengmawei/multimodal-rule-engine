package plannerfixture;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static io.gewu.platform.sdk.ManagedProfile.*;

/** 无外部依赖的组合样包。只在测试中把编译结果封成 JAR 交给隔离规划器。 */
public final class ManagedPlanner implements OperatorPlanner, OperatorFactory, Operator, TimerAwareV2 {
  public static final ManagedProfile DUAL = new ManagedProfile(Entry.EVENT, Clocks.DUAL,
      Set.of(Storage.VALUE, Storage.WINDOW, Storage.MAP));

  @Override public ValidationResult validateConfig(ConfigView config) { return new ValidationResult(List.of()); }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var mode = ((PublicValue.TextValue) config.field("mode").value()).value();
    var profile = new ManagedProfile(mode.equals("group") ? Entry.SAMPLING_GROUP : Entry.EVENT,
        mode.equals("clock") ? Clocks.RUNTIME_CLOCK : Clocks.DUAL, DUAL.storage());
    var capabilities = new HashSet<>(Set.of("KEYED_STATE_V1", profile.capability()));
    if (mode.equals("group")) capabilities.add("SAMPLING_GROUP_V1");
    if (mode.equals("mixed")) capabilities.add("EVENT_TIME_TIMER_V1");
    if (mode.equals("two")) capabilities.add("MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.WINDOW.MAP");

    var key = new EventContract.KeySemantics("unit", List.of("id"), new Identity("text"));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("unit"), key),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("sample-ms"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
        new Identity("append"), new Identity("small"));

    var binding = context.binding();
    var id = context.nodeId();
    var states = List.of(
        new StateDescriptor(id, "count", StateDescriptor.Kind.VALUE, key, new ValueType.NullableType(INT64),
            null, null, new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
            new StateDescriptor.ResourceLimit(64, 1)),
        new StateDescriptor(id, "sum", StateDescriptor.Kind.VALUE, key, INT64, null, ManagedTime.WINDOW_NAMESPACE,
            new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
            new StateDescriptor.ResourceLimit(mode.equals("large") ? Long.MAX_VALUE : 64, 1)),
        new StateDescriptor(id, "latest", mode.equals("list") ? StateDescriptor.Kind.LIST : StateDescriptor.Kind.MAP,
            key, INT64, mode.equals("list") ? null : STRING, null, new Identity("public-value-json"), new Revision("1"),
            StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(128, 2)));
    return new ResolvedNode(id, binding.operatorType(), binding.packageDigest(), config, binding.configFingerprint(),
        new PortShape(List.of()), Map.of(), states, requirements, Map.of(), capabilities, List.of());
  }

  @Override public ManagedPlanner create(ResolvedNode node, OperatorContext context) { return new ManagedPlanner(); }
  @Override public void open() {}
  @Override public void onEvent(InputEvent input, OutputCollector output) {}
  @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {}
  @Override public void close() {}

  public static final class UnverifiedFactory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) { throw new AssertionError(); }
  }
}
