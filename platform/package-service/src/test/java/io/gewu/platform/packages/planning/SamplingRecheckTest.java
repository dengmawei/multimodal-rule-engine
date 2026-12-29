package io.gewu.platform.packages.planning;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.admission.security.TestIdentityRealm.*;
import io.gewu.platform.packages.loading.PackageNodePlanner;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import testplugin.PressureSample;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SamplingRecheckTest {
  private static final Scope SPACE = new Scope("tenant", "org");
  private static final PackageDigest PACKAGE = new PackageDigest(
      "sha256:7f8b1722768a934320deec8818c4d89c3a7be100023feec19a3c7121e1924a57");
  private static final PackageDigest REVISION = hash("approved");
  private static final Revision V = new Revision("1");
  private static final Node NODE = new Node(new Identity(SPACE.spaceId()), new Identity("source"), PACKAGE,
      "asset.input", V, "{}", new Context(V, Map.of()));
  private static final Basis BASIS = new Basis(new Identity("catalog"), new Identity("validation"), hash("inventory"));
  private static final InputContracts EMPTY = new InputContracts(Map.of());
  private static final Definition DEFINITION = new Definition("{}", new ConfigurationJsonCodec().canonicalize("{}").fingerprint(),
      new PressureSample().describePorts(null));
  private static final PackageDigest FROZEN = PackagePlanningWire.discoveryDigest(NODE, BASIS, DEFINITION);
  private static final Authentication ACTOR = auth("reader", "workspace", true);
  private static final InstalledNodePlanner.Provenance PROVENANCE = new InstalledNodePlanner.Provenance(
      "read", PACKAGE, 1, "catalog", "validation", BASIS.inventoryDigest().value(), hash("object"));
  private final InstalledNodePlanner installed = mock(InstalledNodePlanner.class);
  private final PackageNodePlanner.Session planner = mock(PackageNodePlanner.Session.class);
  private PackagePlanningService service;
  private ResolvedNode resolved;
  private int seq;

  private static PackageDigest hash(String id) { return PlanningWire.digest(id); }

  private static Authentication auth(String name, String service, boolean write) {
    var end = Instant.parse("2099-01-01T00:00:00Z");
    return new Authentication(new Account(name, false, "a".repeat(64), end, Map.of(SPACE,
        write ? Set.of(Permission.READ, Permission.GRAPH_WRITE) : Set.of(Permission.READ))),
        new Account(service, true, "b".repeat(64), end, Map.of(SPACE, Set.of(Permission.DELEGATE))));
  }

  @BeforeEach void setup(@TempDir Path workspace) throws Exception {
    service = new PackagePlanningService(installed, workspace, Clock.systemUTC(), 10000, 1);
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var context = new ResolveContext(NODE.nodeId(), V, Map.of(), Set.of(),
        new ResolveContext.Binding(PACKAGE, NODE.operatorType(), config.fingerprint()));
    resolved = new PressureSample().resolve(context, new ConfigView(config.value()), EMPTY);
    when(planner.verifiedMaterial()).thenReturn(hash("hardware"));
    when(planner.canonicalConfigJson()).thenReturn("{}");
    when(planner.configFingerprint()).thenReturn(config.fingerprint());
    when(planner.discover(any())).thenReturn(new PlanningWire.Response(hash("internal"),
        PlanningWire.Phase.DISCOVER, "OK", DEFINITION.ports(), null, List.of()));
    when(planner.resolve(any(), any())).thenReturn(new PlanningWire.Response(hash("internal"),
        PlanningWire.Phase.RESOLVE, "OK", null, resolved, List.of()));
    when(installed.prepare(any(), any(), any(), anyLong(), any(), any(), any(), any()))
        .thenReturn(new InstalledNodePlanner.Session(PROVENANCE, planner));
  }

  private Request request(PackageDigest frozen, InputContracts inputs) {
    return new Request(new Identity("request" + ++seq), frozen == null
        ? PlanningWire.Phase.DISCOVER : PlanningWire.Phase.RESOLVE, NODE, frozen, inputs);
  }

  private Response call(Authentication actor, PackageDigest revision, Request request) throws Exception {
    var digest = PlanningWire.digest(PackagePlanningWire.write(request));
    var response = service.plan(actor, SPACE.spaceId(), request, digest, System.nanoTime(), revision);
    assertEquals(digest, response.requestDigest());
    return response;
  }

  @Test void coldThenRebindsBothPhasesOnlyAfterFullMaterialRead() throws Exception {
    var first = call(ACTOR, REVISION, request(null, null));
    assertEquals(FROZEN, first.discoveryDigest());
    assertEquals(resolved, call(ACTOR, REVISION, request(FROZEN, EMPTY)).resolved());
    var again = call(ACTOR, REVISION, request(null, null));
    assertEquals(first.definition(), again.definition());
    assertNotEquals(first.requestDigest(), again.requestDigest());
    assertEquals(resolved, call(ACTOR, REVISION, request(again.discoveryDigest(), EMPTY)).resolved());
    verify(planner, times(2)).discover(any());
    verify(planner).resolve(any(), any());
    verify(installed, times(4)).prepare(any(), any(), any(), anyLong(), any(), any(), any(), any());
    verify(planner, times(4)).close();
  }

  @Test void rejectsStaleDiscoveryChangedMaterialLostTrustAndMissingPermission() throws Exception {
    call(ACTOR, REVISION, request(FROZEN, EMPTY));
    assertEquals("PLANNING_DISCOVERY_CHANGED", call(ACTOR, REVISION, request(hash("wrong"), EMPTY)).code());
    assertThrows(AdmissionException.class, () -> call(auth("reader", "workspace", false), REVISION, request(null, null)));
    when(planner.verifiedMaterial()).thenReturn(hash("changed-capability"));
    call(ACTOR, REVISION, request(FROZEN, EMPTY));
    verify(planner, times(2)).resolve(any(), any());
    when(planner.verifiedMaterial()).thenThrow(new IOException("PLUGIN_NOT_TRUSTED"));
    assertThrows(AdmissionException.class, () -> call(ACTOR, REVISION, request(FROZEN, EMPTY)));
    assertThrows(AdmissionException.class, () -> service.plan(ACTOR, SPACE.spaceId(), request(null, null),
        hash("request"), System.nanoTime() - Duration.ofSeconds(11).toNanos(), REVISION));
  }

  @Test void missingRevisionOtherSubjectsAndOrderedEdgesRequireFreshPlanning() throws Exception {
    var one = new InputContracts.Binding(new Identity("one"), new Identity("src"), "out",
        PressureSample.contract(DEFINITION.ports().require("reading")));
    var two = new InputContracts.Binding(new Identity("two"), one.upstreamNodeId(), "out", one.contract());
    var forward = new InputContracts(Map.of("in", List.of(one, two)));
    var reverse = new InputContracts(Map.of("in", List.of(two, one)));
    call(ACTOR, REVISION, request(FROZEN, forward));
    call(ACTOR, REVISION, request(FROZEN, reverse));
    call(ACTOR, null, request(FROZEN, reverse));
    call(ACTOR, hash("different-graph"), request(FROZEN, reverse));
    call(auth("reader2", "workspace", true), REVISION, request(FROZEN, reverse));
    call(auth("reader", "workspace2", true), REVISION, request(FROZEN, reverse));
    verify(planner, times(6)).discover(any());
    verify(planner, times(6)).resolve(any(), any());
  }

  @Test void closeFailureCannotPublishAReusablePair() throws Exception {
    doThrow(new IOException("unknown")).doNothing().when(planner).close();
    assertThrows(AdmissionException.class, () -> call(ACTOR, REVISION, request(FROZEN, EMPTY)));
    call(ACTOR, REVISION, request(FROZEN, EMPTY));
    verify(planner, times(2)).resolve(any(), any());
  }

  @Test void expiryIsNotExtendedByReadsAndKeysRequireExactSourceAndScope() {
    var time = new AtomicLong();
    var memo = new SamplingRecheck(time::get);
    var key = SamplingRecheck.key(SPACE, "reader", "workspace", REVISION, NODE, BASIS, hash("object"), hash("sdk"));
    var input = request(FROZEN, EMPTY);
    var response = new Response(hash("current"), PlanningWire.Phase.RESOLVE, "OK", BASIS, FROZEN, null, resolved, List.of());
    memo.remember(key, input, DEFINITION, response);
    time.set(Duration.ofSeconds(89).toNanos());
    assertNotNull(memo.find(key, input));
    assertNull(memo.find(SamplingRecheck.key(SPACE, "reader", "workspace", REVISION, NODE, BASIS,
        hash("other-object"), hash("sdk")), input));
    assertNull(SamplingRecheck.key(new Scope("other", "org"), "reader", "workspace", REVISION,
        NODE, BASIS, hash("object"), hash("sdk")));
    assertFalse(SamplingRecheck.eligible(REVISION, new Node(NODE.spaceId(), NODE.nodeId(), hash("other"),
        NODE.operatorType(), V, "{}", NODE.context())));
    time.set(Duration.ofSeconds(90).toNanos());
    memo.discardExpired();
    assertNull(memo.find(key, input));
  }
}
