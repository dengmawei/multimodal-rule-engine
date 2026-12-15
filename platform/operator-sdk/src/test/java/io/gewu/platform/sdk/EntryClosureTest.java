package io.gewu.platform.sdk;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;

class EntryClosureTest {
  static Identity id(String value) {
    return new Identity(value);
  }

  static StateDescriptor state(String node, String name) {
    return new StateDescriptor(
        id(node),
        name,
        StateDescriptor.Kind.VALUE,
        new EventContract.KeySemantics("device", List.of("entityKey"), id("key-v1")),
        ValueType.Primitive.INT64,
        null,
        null,
        id("public-values-v1"),
        new Revision("1"),
        StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(128, 1));
  }

  @Test
  void entrySignaturesRetainRealPlannerAndFactoryContracts() throws Exception {
    assertEquals(
        ValidationResult.class,
        OperatorPlanner.class.getMethod("validateConfig", ConfigView.class).getReturnType());
    assertEquals(
        ResolvedNode.class,
        OperatorPlanner.class
            .getMethod("resolve", ResolveContext.class, ConfigView.class, InputContracts.class)
            .getReturnType());
    assertEquals(
        Operator.class,
        OperatorFactory.class
            .getMethod("create", ResolvedNode.class, OperatorContext.class)
            .getReturnType());
    assertThrows(NoSuchMethodException.class, () -> OperatorFactory.class.getMethod("close"));
    assertThrows(NoSuchMethodException.class, () -> OperatorPlanner.class.getMethod("close"));
    assertEquals(
        void.class,
        Operator.class
            .getMethod("onEvent", InputEvent.class, OutputCollector.class)
            .getReturnType());
  }

  @Test
  void stateDeclarationsSeparateBusinessExpiryFromRecoveryRetention() {
    assertEquals(StateDescriptor.Expiry.NONE, state("n", "count").cleanupPolicy().expiry());
    assertThrows(
        IllegalArgumentException.class,
        () -> new StateDescriptor.CleanupPolicy(StateDescriptor.Expiry.EVENT_TIME, Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StateDescriptor.CleanupPolicy(StateDescriptor.Expiry.NONE, Duration.ofSeconds(1)));
    assertThrows(IllegalArgumentException.class, () -> new StateDescriptor.ResourceLimit(0, 1));
  }

  @Test
  void frozenResourcesRequireExactIdentityAndDoNotExposeConnections() {
    var original = new HashMap<Identity, ResourceSnapshot>();
    var resource =
        new ResourceSnapshot(
            id("units"),
            ResourceSnapshot.Kind.UNIT_DICTIONARY,
            PackageDigest.ofBytes(new byte[] {1}),
            new PublicValue.ObjectValue(Map.of()),
            Set.of("READ"));
    original.put(resource.resourceId(), resource);
    var context =
        new ResolveContext(id("node"), new Revision("2"), original, Set.of("STATE_VALUE_V1"));
    original.clear();
    assertEquals(resource, context.resources().get(id("units")));
    assertThrows(UnsupportedOperationException.class, () -> context.resources().clear());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ResolveContext(
                id("node"), new Revision("2"), Map.of(id("wrong"), resource), Set.of()));
  }

  @Test
  void nodeCannotAttachAnotherNodesStateOrInventAnOutputPort() {
    assertThrows(
        IllegalArgumentException.class, () -> node(List.of(state("other", "count")), Map.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> node(List.of(state("n", "count"), state("n", "count")), Map.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> node(List.of(), Map.of("missing", PlanningContractsTest.contract("c"))));
    assertEquals("n", node(List.of(state("n", "count")), Map.of()).nodeId().value());
  }

  @Test
  void stateRequiresKeyedExecutionAndDeclaredKeyEncoding() {
    var n = node(List.of(state("n", "count")), Map.of());
    assertEquals(id("device"), n.requirements().partition().keyDomain());
    assertThrows(
        IllegalArgumentException.class,
        () -> new NodeRequirements.Partition(null, n.requirements().partition().keySemantics()));
    assertThrows(
        IllegalArgumentException.class, () -> new NodeRequirements.Partition(id("device"), null));
  }

  static ResolvedNode node(List<StateDescriptor> states, Map<String, EventContract> outputs) {
    var key = new EventContract.KeySemantics("device", List.of("entityKey"), id("key-v1"));
    return new ResolvedNode(
        id("n"),
        "test.count",
        PackageDigest.ofBytes(new byte[] {1}),
        new ConfigView(new PublicValue.ObjectValue(Map.of())),
        PackageDigest.ofBytes(new byte[] {2}),
        new PortShape(List.of(PlanningContractsTest.input("in"))),
        outputs,
        states,
        new NodeRequirements(
            new NodeRequirements.Partition(id("device"), key),
            new NodeRequirements.Time(
                EventContract.TimeDomain.EVENT_TIME, id("event-time-v1"), true, false),
            id("arrival-order-v1"),
            NodeRequirements.AsyncMode.NONE,
            Set.of(EventContract.ChangeMode.APPEND),
            id("append-publication-v1"),
            id("small")),
        Map.of(),
        Set.of(),
        List.of());
  }
}
