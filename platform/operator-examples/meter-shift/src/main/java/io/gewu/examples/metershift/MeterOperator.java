package io.gewu.examples.metershift;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.StateAccess;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

abstract class MeterOperator implements Operator {
  static final Operator CONNECTOR = new MeterOperator() {
    @Override public void onEvent(InputEvent input, OutputCollector output) {
      throw new IllegalStateException("METER_ENDPOINT_REQUIRES_HOST_CONNECTOR");
    }
  };

  @Override public final void open() {}

  @Override public final void close() {}

  abstract static class Managed extends MeterOperator {
    final ResolvedNode node;
    final OperatorContext context;
    private final Map<String, io.gewu.platform.sdk.StateDescriptor> states;

    Managed(ResolvedNode node, OperatorContext context) {
      this.node = node;
      this.context = context;
      states = node.stateDescriptors().stream()
          .collect(Collectors.toUnmodifiableMap(io.gewu.platform.sdk.StateDescriptor::stateName, Function.identity()));
    }

    final StateAccess.ValueState state(String name) {
      return context.state().value(states.get(name));
    }

    static PublicValue read(StateAccess.ValueState state) {
      var value = state.read();
      return value.present() ? value.value() : null;
    }

    final Identity device() {
      return new Identity(((TextValue) context.current().businessKey()).value());
    }

    final void requireKey(PublicValue key) {
      if (!context.current().businessKey().equals(key)) throw new IllegalArgumentException("METER_UNIT_KEY_MISMATCH");
    }
  }
}
