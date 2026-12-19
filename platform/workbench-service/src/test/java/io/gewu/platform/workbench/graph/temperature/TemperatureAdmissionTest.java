package io.gewu.platform.workbench.graph.temperature;

import static io.gewu.platform.workbench.graph.temperature.TemperatureAdmission.*;
import static io.gewu.platform.workbench.graph.temperature.TemperatureAdmission.Phase.*;
import static io.gewu.platform.workbench.graph.temperature.TemperaturePlan.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.ExecutionPlan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ObjectNode;

class TemperatureAdmissionTest {
  private ExecutionPlan plan;
  private ObjectNode host;
  private String snapshot;

  @BeforeEach
  void loadIndependentEvidence() throws Exception {
    plan = fixed().compile();
    host = (ObjectNode) JSON.readTree(resource("/group-temperature-plan/v1/host.json"));
    snapshot = resource("/point-contracts/v1/snapshot-1.json");
  }

  @ParameterizedTest
  @CsvSource({
      "complete,    PUBLISHABLE,           STARTABLE",
      "missing,     BINDING_MISSING,       BINDING_MISSING",
      "changed,     SNAPSHOT_MISMATCH,     SNAPSHOT_MISMATCH",
      "sdk,         SDK_MISMATCH,          SDK_MISMATCH",
      "capability,  CAPABILITY_MISSING,    CAPABILITY_MISSING",
      "full,        PUBLISHABLE,           WAITING_CAPACITY",
      "revoked,     SCOPE_DENIED,          SCOPE_DENIED",
      "unknown,     PUBLISHABLE,           STARTABLE"
  })
  void checksBothPhasesEvenWhenTrafficCannotBeEstimated(String scenario, String publish, String start)
      throws Exception {
    switch (scenario) {
      case "missing" -> {
        var body = JSON.readTree(snapshot);
        ((ObjectNode) body.get("bindings")).remove("P102");
        snapshot = body.toString();
      }
      case "changed" -> snapshot = resource("/point-contracts/v1/snapshot-2.json");
      case "sdk" -> ((ObjectNode) host.at("/catalog/set-mean")).put("sdkMajor", 2);
      case "capability" -> host.putArray("capabilities");
      case "full" -> host.put("capacityAvailable", false);
      case "revoked" -> host.putArray("readGroups");
      case "unknown" -> host.put("trafficKnown", false);
      case "complete" -> { }
      default -> fail(scenario);
    }
    assertEquals(publish, check(PUBLISH).code());
    assertEquals(start, check(START).code());
    assertEquals(scenario.equals("unknown"), check(PUBLISH).trafficWarning());
    assertEquals(scenario.equals("unknown"), check(START).trafficWarning());

    host.put("trafficKnown", false);
    assertEquals(publish, check(PUBLISH).code());
    assertEquals(start, check(START).code());
  }

  @ParameterizedTest
  @CsvSource({"state,DISABLED", "version,1.0.1", "operatorType,other.type", "validationAttempt,old"})
  void rechecksExactPackageReceiptsAfterPublication(String field, String value) throws Exception {
    assertEquals("PUBLISHABLE", check(PUBLISH).code());
    ((ObjectNode) host.at("/catalog/set-mean")).put(field, value);
    assertEquals("PACKAGE_MISMATCH", check(START).code());
  }

  @Test
  void cannotExpandMembershipOrReuseAnApprovedPlanForAnotherTarget() throws Exception {
    var draft = fixed();
    var larger = draft.nodes().get("associate").config().deepCopy();
    larger.putArray("members").add("P101").add("P102").add("P103");
    var expanded = draft.withConfig("associate", larger.toString());
    assertEquals("MEMBERS_CHANGED", decide(PUBLISH, expanded, expanded.compile(),
        JSON.treeToValue(host, Host.class), snapshot).code());

    plan = draft.withConfig("output", draft.nodes().get("output").config().toString().replace("A", "B")).compile();
    assertEquals("PLAN_MISMATCH", check(START).code());
  }

  @Test
  void neverSubstitutesAnotherDigestOrCatalogGeneration() throws Exception {
    var entry = (ObjectNode) host.at("/catalog/set-mean");
    entry.put("generation", 2);
    assertEquals("PACKAGE_MISMATCH", check(PUBLISH).code());
    entry.put("generation", 1).set("digest", host.at("/catalog/point-input/digest"));
    assertEquals("PACKAGE_MISMATCH", check(START).code());
  }

  @Test
  void currentAuthorizationWinsOverAPreviouslyApprovedPlanAndMalformedData() throws Exception {
    assertEquals("PUBLISHABLE", check(PUBLISH).code());
    host.putArray("readGroups");
    snapshot = "invalid";
    assertEquals("SCOPE_DENIED", check(START).code());
  }

  @ParameterizedTest
  @CsvSource({"usePackages", "readStreams", "writeTargets"})
  void deniedInputsPackagesAndTargetsBlockBeforeCapacity(String permission) throws Exception {
    assertEquals("PUBLISHABLE", check(PUBLISH).code());
    if (permission.equals("writeTargets")) host.putObject(permission);
    else host.putArray(permission);
    host.put("capacityAvailable", false).put("trafficKnown", false);
    assertEquals("SCOPE_DENIED", check(START).code());
  }

  private Decision check(Phase phase) throws Exception {
    return decide(phase, fixed(), plan, JSON.treeToValue(host, Host.class), snapshot);
  }
}
