package io.gewu.platform.sdk;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PlanningContractsTest {
  static Diagnostic error() {
    return new Diagnostic(
        "BAD_CONFIG",
        Diagnostic.Severity.ERROR,
        Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null, "/threshold", null),
        "Threshold required",
        null,
        false,
        null);
  }

  static PortContract input(String name) {
    return new PortContract(
        name,
        PortContract.Direction.INPUT,
        "measurement",
        new PortContract.Cardinality(1, 1),
        new PortContract.EventRequirement(
            Set.of("measurement"),
            Set.of(EventContract.ChangeMode.APPEND),
            EventContract.TimeDomain.EVENT_TIME,
            List.of(),
            Set.of("ORIGINAL_VALID"),
            true),
        PortContract.OutputRule.NONE,
        null);
  }

  @Test
  void validationSuccessIsDerivedFromDiagnostics() {
    assertTrue(new ValidationResult(List.of()).valid());
    assertFalse(new ValidationResult(List.of(error())).valid());
    assertThrows(
        UnsupportedOperationException.class,
        () -> new ValidationResult(List.of(error())).diagnostics().clear());
  }

  @Test
  void portShapeRetainsStableIdsAndRejectsAmbiguousNodes() {
    assertThrows(
        IllegalArgumentException.class, () -> new PortShape(List.of(input("left"), input("left"))));
    var shape = new PortShape(List.of(input("left"), input("right")));
    assertEquals("left", shape.require("left").portId());
    assertThrows(IllegalArgumentException.class, () -> shape.require("missing"));
  }

  @Test
  void inputContractsRetainDifferentSourcesForTheSamePort() {
    var inputs =
        new InputContracts(
            Map.of(
                "left",
                List.of(
                    new InputContracts.Binding(
                        new Identity("edge-a"), new Identity("upstream-a"), "out", contract("a")),
                    new InputContracts.Binding(
                        new Identity("edge-b"),
                        new Identity("upstream-b"),
                        "out",
                        contract("b")))));
    assertEquals(2, inputs.byPort().get("left").size());
    assertThrows(UnsupportedOperationException.class, () -> inputs.byPort().clear());
  }

  @Test
  void duplicateEdgeCannotMasqueradeAsTwoInputRoles() {
    var binding =
        new InputContracts.Binding(
            new Identity("edge-a"), new Identity("node-a"), "out", contract("a"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InputContracts(Map.of("left", List.of(binding), "right", List.of(binding))));
  }

  @Test
  void pointSampleDeclarationRejectsProcessingTimeAndCompleteChangeRequirements() {
    var profile = NodeRequirements.Time.POINT_EVENT_TIME_MS_V1;
    assertDoesNotThrow(() -> new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, profile, false, true));
    assertThrows(IllegalArgumentException.class,
        () -> new NodeRequirements.Time(EventContract.TimeDomain.PROCESSING_TIME, profile, false, false));
    assertThrows(IllegalArgumentException.class,
        () -> new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, profile, true, false));
  }

  @Test
  void terminalCallbackNeedsFiniteBoundsEvenWithNoPreviouslyPublishedWatermark() {
    var profile = NodeRequirements.Time.POINT_EVENT_TIME_MS_V1;
    var end = new PublicValue.TimestampValue(90, 0);
    assertDoesNotThrow(() -> new WatermarkEvent(profile, null, true, end, end));
    assertThrows(IllegalArgumentException.class, () -> new WatermarkEvent(profile, end, true, end, end));
    assertThrows(IllegalArgumentException.class, () -> new WatermarkEvent(profile, end, false, end, end));
  }

  @Test
  void pointTimeCallbacksRejectSubMillisecondWatermarkAndFinalizationTimes() {
    var profile = NodeRequirements.Time.POINT_EVENT_TIME_MS_V1;
    var alignedWatermark = new PublicValue.TimestampValue(60, 0);
    var misalignedWatermark = new PublicValue.TimestampValue(60, 1);
    var horizon = new PublicValue.TimestampValue(90, 0);
    var misalignedHorizon = new PublicValue.TimestampValue(90, 1);
    var publication = new PublicValue.TimestampValue(91, 0);
    var misalignedPublication = new PublicValue.TimestampValue(91, 1);

    assertThrows(IllegalArgumentException.class,
        () -> new WatermarkEvent(profile, misalignedWatermark, false, null, null));
    assertThrows(IllegalArgumentException.class,
        () -> new WatermarkEvent(profile, misalignedWatermark, true, horizon, publication));
    assertThrows(IllegalArgumentException.class,
        () -> new WatermarkEvent(profile, alignedWatermark, true, misalignedHorizon, publication));
    assertThrows(IllegalArgumentException.class,
        () -> new WatermarkEvent(profile, alignedWatermark, true, horizon, misalignedPublication));
    assertDoesNotThrow(() -> new WatermarkEvent(new Identity("other-time-profile"),
        misalignedWatermark, true, misalignedHorizon, misalignedPublication));
  }

  @Test
  void stageTimeSupportsCompleteChangesAndRequiresAlignedProgress() {
    var profile = NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1;
    assertDoesNotThrow(() -> new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, profile, true, false));
    assertThrows(IllegalArgumentException.class, () ->
        new NodeRequirements.Time(EventContract.TimeDomain.PROCESSING_TIME, profile, false, false));
    var aligned = new PublicValue.TimestampValue(60, 1_000_000);
    var misaligned = new PublicValue.TimestampValue(60, 1);
    assertDoesNotThrow(() -> new WatermarkEvent(profile, aligned, false, null, null));
    assertThrows(IllegalArgumentException.class, () -> new WatermarkEvent(profile, misaligned, false, null, null));
    assertThrows(IllegalArgumentException.class, () -> new WatermarkEvent(profile, null, true, misaligned, aligned));
  }

  static EventContract contract(String name) {
    return new EventContract(
        new Identity(name),
        Set.of("measurement"),
        Map.of(),
        new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("key-v1")),
        new EventContract.TimeSemantics(
            EventContract.TimeDomain.EVENT_TIME, "eventTime", 1L, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
        Set.of("ORIGINAL_VALID"));
  }
}
