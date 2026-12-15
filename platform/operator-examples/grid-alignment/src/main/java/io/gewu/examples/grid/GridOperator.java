package io.gewu.examples.grid;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.function.BiConsumer;

/** 公共托管状态访问仅发生于当前 Unit 的回调中。 */
abstract class GridOperator implements Operator {
  static final Operator HOST_CONNECTOR = stateless((input, out) -> {
    throw new IllegalStateException("GRID_ENDPOINT_REQUIRES_HOST_CONNECTOR");
  });
  final ResolvedNode node;
  final OperatorContext context;

  GridOperator(ResolvedNode node, OperatorContext context) {
    this.node = node;
    this.context = context;
  }

  @Override public final void open() {}
  @Override public final void close() {}

  static GridMembership membership(ResolvedNode node, OperatorContext context) {
    var membership = GridMembership.read(node.canonicalConfig(), context.resources());
    if (!membership.dependencies().equals(node.fixedDependencies())) {
      throw new IllegalArgumentException("GRID_RELATION_BINDING_CHANGED");
    }
    return membership;
  }

  static StateDescriptor state(Identity node, String name, EventContract.KeySemantics key, ValueType type,
      ValueType namespace, long bytes) {
    return new StateDescriptor(node, name, StateDescriptor.Kind.VALUE, key, type, null, namespace,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(bytes, 1));
  }

  final StateAccess.ValueState state(String name) {
    return context.state().value(node.stateDescriptors().stream().filter(state -> state.stateName().equals(name))
        .findFirst().orElseThrow());
  }

  static PublicValue read(StateAccess.ValueState state) {
    var field = state.read();
    return field.present() ? field.value() : null;
  }

  static Operator stateless(BiConsumer<InputEvent, OutputCollector> callback) {
    return new Operator() {
      @Override public void open() {}
      @Override public void close() {}
      @Override public void onEvent(InputEvent input, OutputCollector output) { callback.accept(input, output); }
    };
  }
}
