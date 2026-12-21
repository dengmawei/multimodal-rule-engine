package io.gewu.platform.workbench.graph.temperature;

import static io.gewu.platform.workbench.graph.temperature.TemperaturePlan.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.*;

class PointTrialsTest {
  private final HttpPackageGraphClient permissions = mock(HttpPackageGraphClient.class);
  private final GraphRunPreparation preparation = mock(GraphRunPreparation.class);
  private final GraphWorkbenchService workbench = mock(GraphWorkbenchService.class);
  private final PointTrials trials = new PointTrials(permissions, preparation, workbench, Clock.systemUTC());
  private final Revision revision = new Revision("2");
  private final GraphActor actor = new GraphActor("tenant", "org", "plant-a", "user", "proxy", Long.MAX_VALUE, false);
  private PackageDigest fingerprint;
  private List<String> messages;

  @BeforeEach
  void prepare() throws Exception {
    var draft = fixed();
    var plan = draft.compile();
    fingerprint = plan.planFingerprint();
    messages = resource("/group-temperature/v1/readings.jsonl").lines().toList();
    var ref = draft.snapshotRef();
    var snapshot = new AssetBindingSnapshotJsonCodec().read(resource("/point-contracts/v1/snapshot-1.json"),
        ref, new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
    when(permissions.authorizeDebug("user", "plant-a", true)).thenReturn(actor);
    when(preparation.forDebug(actor, "pumps", revision, fingerprint)).thenReturn(
        new GraphRunPreparation.Prepared("tenant", "org", "plant-a", "pumps", revision, plan, List.of()));
    when(workbench.recheckPointPlan("user", actor, "pumps", revision, plan)).thenReturn(Map.of(ref, snapshot));
  }

  private List<PointTrials.Step> run(String node, List<String> inputs) {
    return trials.run("user", "plant-a", "pumps", revision, fingerprint, node, inputs).steps();
  }

  @Test
  void samePlanStopsAtTheSelectedNodeAndAlwaysStartsEmpty() {
    var inputs = messages.subList(0, 4);
    var full = run(null, inputs);
    assertEquals(List.of(25., 30., 35.), full.stream().skip(1).map(s -> s.output().meanC()).toList());
    assertEquals(full, run("output", inputs));
    var members = run("associate", inputs);
    var means = run("mean", inputs);
    var source = run("input", inputs);
    for (int i = 0; i < inputs.size(); i++) {
      var step = full.get(i);
      assertEquals(i, step.position());
      assertEquals(inputs.get(i), step.raw());
      assertEquals(step.reading(), source.get(i).reading());
      assertTrue(source.get(i).members().isEmpty());
      assertEquals(step.members(), members.get(i).members());
      assertNull(members.get(i).meanC());
      assertNull(members.get(i).output());
      assertEquals(step.meanC(), means.get(i).meanC());
      assertNull(means.get(i).output());
    }
    assertEquals("NOT_SEEN", members.get(0).members().get(1).status());
    assertEquals("1767225600000", members.get(3).members().get(1).sample().sampleTime());
    assertFalse(run(null, List.of(inputs.get(1))).get(0).complete());
  }

  @Test
  void expiryKeepsOriginalSampleButNeverShrinksTheDenominator() {
    var steps = run(null, messages);
    assertEquals(35., steps.get(4).output().meanC());
    assertEquals(36., steps.get(5).output().meanC());
    var expired = steps.get(6);
    assertEquals("EXPIRED", expired.members().get(1).status());
    assertEquals(1, expired.members().get(1).sample().position());
    assertFalse(expired.complete());
    assertNull(expired.output());
    assertEquals(37., steps.get(7).output().meanC());
  }

  @Test
  void rejectionCannotLeakPartialState() {
    assertEquals("TRIAL_NODE_UNKNOWN", assertThrows(GraphException.class, () -> run("foreign", messages)).code());
    assertEquals("TRIAL_MESSAGE_INVALID", assertThrows(GraphException.class,
        () -> run(null, List.of(messages.get(0), "{}"))).code());
    assertEquals("EVENT_TIME_REGRESSION", assertThrows(GraphException.class,
        () -> run("associate", List.of(messages.get(3), messages.get(0)))).code());
    assertNull(run(null, List.of(messages.get(1))).get(0).output());
    var other = run(null, List.of(messages.get(0).replace("D1", "D3"))).get(0);
    assertNull(other.reading());
    assertNull(other.output());
  }

  @Test
  void requiresSamplePermissionAndBoundedInputsBeforeLoadingGraph() {
    assertThrows(GraphException.class, () -> run(null, List.of()));
    assertThrows(GraphException.class, () -> run(null, Collections.nCopies(33, messages.get(0))));
    assertThrows(GraphException.class, () -> run(null, List.of("泵".repeat(1400))));
    when(permissions.authorizeDebug("user", "plant-a", true)).thenThrow(new GraphException("FORBIDDEN", 403));
    assertEquals(403, assertThrows(GraphException.class, () -> run(null, messages)).status());
    verifyNoInteractions(preparation, workbench);
  }
}
