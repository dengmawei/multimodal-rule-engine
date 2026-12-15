package io.gewu.examples.mode;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.StateAccess;
import io.gewu.platform.sdk.StateDescriptor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

abstract class ModeOperator implements Operator {
  static final Operator CONNECTOR = new ModeOperator() {
    @Override public void onEvent(InputEvent event, OutputCollector output) {
      throw new IllegalStateException("MODE_ENDPOINT_REQUIRES_HOST_CONNECTOR");
    }
  };

  @Override public final void open() {}
  @Override public final void close() {}

  static TimestampValue timestamp(long millis) {
    var instant = Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  static long millis(TimestampValue time) {
    if (time.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("MODE_TIME_PRECISION_INVALID");
    return time.instant().toEpochMilli();
  }

  static long number(ObjectValue value, String field) {
    return ((Int64Value) value.values().get(field)).value();
  }

  static String text(ObjectValue value, String field) {
    return ((TextValue) value.values().get(field)).value();
  }

  static OutputRecord record(String kind, Identity device, long publication, Map<String, PublicValue> fields,
      String quality, RecordChange change) {
    return new OutputRecord(kind, new TextValue(device.value()), timestamp(publication), new ObjectValue(fields),
        new Quality(Set.of(quality), null, List.of()), change);
  }

  abstract static class Managed extends ModeOperator {
    final OperatorContext context;
    private final Map<String, StateDescriptor> states;

    Managed(ResolvedNode node, OperatorContext context) {
      this.context = context;
      this.states = node.stateDescriptors().stream()
          .collect(Collectors.toUnmodifiableMap(StateDescriptor::stateName, Function.identity()));
    }

    final StateAccess.ValueState state(String name) {
      return context.state().value(states.get(name));
    }

    final Identity device() {
      return new Identity(((TextValue) context.current().businessKey()).value());
    }

    final void requireKey(PublicValue supplied) {
      if (!context.current().businessKey().equals(supplied)) throw new IllegalArgumentException("MODE_UNIT_KEY_MISMATCH");
    }

    static PublicValue read(StateAccess.ValueState state) {
      var stored = state.read();
      return stored.present() ? stored.value() : null;
    }
  }
}
