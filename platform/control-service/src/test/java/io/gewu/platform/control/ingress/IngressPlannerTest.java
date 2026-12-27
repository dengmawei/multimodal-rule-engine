package io.gewu.platform.control.ingress;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.IngressBranch.Lane;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class IngressPlannerTest {
  private static Identity id(String value) { return new Identity(value); }

  private final StreamRef ref = new StreamRef(id("plant"), id("pumps"), id("pressure"),
      new Revision("1"), new Revision("2"));
  private final DataStreamContract parser = new DataStreamContract(1, ref, List.of(
      new PointField("properties.inlet", id("inlet"), ValueType.Primitive.FLOAT64, "MPa"),
      new PointField("properties.outlet", id("outlet"), ValueType.Primitive.FLOAT64, "MPa")));
  private final DeviceKey d1 = new DeviceKey(Source.of(ref), id("D1"));
  private final DeviceKey d2 = new DeviceKey(Source.of(ref), id("D2"));

  private IngressBranch plan(ProgressSource capability, PointKey... points) {
    return IngressPlanner.freeze(parser, Set.of(0, 1), Map.of(id("D1"), Set.of(1)),
        capability, 0, id("pressure"), id("unit"), Policy.STRICT, 15000, List.of(points));
  }

  @Test void freezeOnlyProvenRoutesAndCarryTheCompleteBindingToWorker() {
    var inlet = new PointKey(d1, id("inlet"));
    var branch = plan(ProgressSource.VERIFIED_MARKER,
        new PointKey(d1, id("outlet")), inlet, new PointKey(d2, id("inlet")), inlet);
    assertEquals(List.of(new Lane(0, id("D2")), new Lane(1, id("D1")), new Lane(1, id("D2"))),
        branch.inputs().stream().map(IngressBranch.Input::lane).toList());
    assertEquals(List.of(id("inlet"), id("outlet")), branch.inputs().get(1).points());
    var bytes = WorkerPreparationCodec.write(branch).getBytes(StandardCharsets.UTF_8);
    assertEquals(branch, WorkerPreparationCodec.read(bytes, IngressBranch.class));
  }

  @Test void rejectUnprovenStrictModeAndForeignOrMissingPoints() {
    var other = new DeviceKey(new Source(id("other"), id("pumps")), id("D1"));
    assertThrows(IllegalArgumentException.class, () ->
        plan(ProgressSource.NONE, new PointKey(d1, id("inlet"))));
    assertThrows(IllegalArgumentException.class, () ->
        plan(ProgressSource.VERIFIED_MARKER, new PointKey(other, id("inlet"))));
    assertThrows(IllegalArgumentException.class, () ->
        plan(ProgressSource.VERIFIED_MARKER, new PointKey(d1, id("temperature"))));
    assertThrows(IllegalArgumentException.class, () ->
        plan(ProgressSource.VERIFIED_MARKER, new PointKey(d1, id("inlet"))).requireSource(parser, Set.of(0)));
  }
}
