package io.gewu.examples.devicearea;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.OperatorPlanner;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DeviceAreaPackageTest {
  @Test void sourceAndCapturePublishOnlyTheirOwnPorts() throws Exception {
    var source = (io.gewu.platform.sdk.PortDescriber) Class.forName("io.gewu.examples.devicearea.MeasurementSourcePlanner")
        .getConstructor().newInstance();
    var capture = (io.gewu.platform.sdk.PortDescriber) Class.forName("io.gewu.examples.devicearea.AreaCapturePlanner")
        .getConstructor().newInstance();
    var empty = config(Map.of());
    assertEquals(java.util.List.of("out"), source.describePorts(empty).ports().stream().map(p -> p.portId()).toList());
    assertEquals(java.util.List.of("in"), capture.describePorts(empty).ports().stream().map(p -> p.portId()).toList());
  }

  @Test void fixedDimensionRevisionIsRequiredAndCannotSupplyAnExternalAddress() throws Exception {
    var planner = (OperatorPlanner) Class.forName("io.gewu.examples.devicearea.DeviceAreaPlanner")
        .getConstructor().newInstance();
    assertFalse(planner.validateConfig(config(Map.of())).valid());
    assertTrue(planner.validateConfig(config(Map.of("dimensionRevision", text("asset-2026-12")))).valid());
    assertTrue(planner.validateConfig(config(Map.of("dimensionRevision", text("asset-2026-12"),
        "auditAfterLookup", new PublicValue.BooleanValue(true)))).valid());
    assertFalse(planner.validateConfig(config(Map.of("dimensionRevision", text("asset-2026-12"),
        "auditAfterLookup", text("true")))).valid());
    assertFalse(planner.validateConfig(config(Map.of("dimensionRevision", text("../other")))).valid());
    assertFalse(planner.validateConfig(config(Map.of("dimensionRevision", text("asset-2026-12"),
        "endpoint", text("http://example.invalid")))).valid());
  }

  private static ConfigView config(Map<String, PublicValue> fields) {
    return new ConfigView(new PublicValue.ObjectValue(fields));
  }

  private static PublicValue text(String value) {
    return new PublicValue.TextValue(value);
  }
}
