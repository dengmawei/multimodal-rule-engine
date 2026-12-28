package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.WorkbenchMessages.Context;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.plan.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SamplingArchiveTest {
  private static Identity id(String text) { return new Identity(text); }
  private static final Revision REV = new Revision("1");
  private static final StreamRef STREAM = new StreamRef(id("plant"), id("sensor"), id("pipe"), REV, REV);
  private static final Identity MEMBER = id("P101");
  private static final Identity DEVICE = id("D101");

  private static MultiRoleSnapshot pressure() {
    var points = new ArrayList<PointField>();
    var roles = new HashMap<Identity, AssetBindingSnapshot.TemplatePoint>();
    var bindings = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
    for (var name : List.of("inlet", "outlet")) {
      String path = "properties." + name;
      points.add(new PointField(path, id(name), ValueType.Primitive.FLOAT64, "MPa"));
      roles.put(id(name), new AssetBindingSnapshot.TemplatePoint(id("template." + name), id(name),
          ValueType.Primitive.FLOAT64, "MPa"));
      bindings.put(id(name), new MultiRoleSnapshot.RoleBinding(STREAM,
          new AssetBindingSnapshot.Binding(id("sensor." + name), DEVICE, path, id("asset." + name), REV)));
    }
    var content = new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, STREAM, points)), roles,
        Map.of(), Map.of(MEMBER, new MultiRoleSnapshot.Member(id("pump"), Map.of())), Map.of(MEMBER, bindings));
    return new AssetBindingSnapshotJsonCodec().freezeRoles(id("plant"), id("group"), REV, content);
  }

  @Test void exactReadingSurvivesPollingButNotSampleOrSessionRevocation() {
    var time = new AtomicLong();
    var permit = new AtomicBoolean(true);
    var current = new AtomicBoolean(true);
    var viewer = new SampleObservation.Viewer("tenant", "org", "plant", "user", "control", Long.MAX_VALUE);
    var captures = new DiagnosticCapture((token, space) -> new SampleResultPolicy.Reader(
        "tenant", "org", space, "user", "control", permit.get() ? Long.MAX_VALUE : 1),
        SampleResultPolicy.parse("entityKey,eventTime,payload.inlet,payload.outlet,payload.dp"), time::get);
    var runs = new PointRunObservations((token, space) -> viewer, null, null, captures);
    var owner = new PointRunObservations.Scope("tenant", "org", "plant", "control");
    var graph = new GraphRef("plant", "graph", "1");
    var source = new SamplingPlan.Node("read", "source", ExecutionPlan.Role.SOURCE, null,
        List.of(), null, null, List.of(), List.of(), 0, 0, List.of(), List.of());
    var digest = PackageDigest.ofBytes(new byte[]{2});
    var storage = new SamplingChannel.Storage("plant", "run", digest.value(), "cluster", "raw", 0, 0,
        "journal", "journal-id", 15000, null, 2, 1048576);
    var archive = new SamplingArchive(pressure(), new SamplingPlan.Description(List.of(source), List.of()), storage, 2);
    var points = Set.of(id("inlet"), id("outlet"));
    var report = new SamplingEvent.Report(new RecordPosition(STREAM, 0, 1), DEVICE, 100, points, digest);
    var reading = new RuntimeWindow.Reading(2, MEMBER, report, RuntimeWindow.TimeSource.SAMPLE, 110, 200, 2, 0, 0, 15000);
    var rule = new SamplingEvent.Rule(new SourceCatalog.DeviceKey(report.offset().source(), DEVICE),
        MEMBER, SamplingEvent.Policy.PER_REPORT, points);
    var result = new RuntimeCommit.Result(id("calc"), id("row"), id("result"), REV, 100, 200L, List.of());
    var calc = RuntimeIdentities.sampling(new SamplingEvent(1, rule, List.of(report)), id("pump"), List.of(result));
    String event = calc.triggerId().value();
    var context = new Context(graph, "run", "P101", "sensor", "out0", event, 50, 300, 301);
    var input = new SamplingChannel.Input(new RuntimeJsonCodec().write(reading), "P101", event,
        Map.of("inlet", .5, "outlet", 1.3));
    var detail = new SamplingChannel.Detail(input, "dp", .8, "result", List.of(input));
    var original = archive.pin(context, calc, detail, List.of(), () -> assertTrue(current.get()));
    var compute = new StageProgress.Compute("plant", "run", "v1", "sink", "p0", "1", 2,
        null, null, null, null, null);
    var progress = new StageProgress(original, null, compute, null, null, List.of(), null);

    try (var pending = runs.stages().track(owner, graph, "run", "v1", Set.of(), null)) {
      pending.pending(() -> List.of(progress));
      assertEquals(1, runs.stages().progress("token", "plant", "run", 0, 16).items().size());
    }
    var host = runs.stages().track(owner, graph, "run", "v1", archive.roles(), archive, archive);
    host.guard(current::get);
    host.record(progress);
    var page = runs.stages().progress("token", "plant", "run", 0, 16);
    assertEquals(1, page.items().size());
    var pinned = runs.stages().window("token", "plant", "run", event, 100, original.branch(), 301L);
    assertEquals(original, StageProgress.Window.of(pinned));
    assertEquals(.8, pinned.result().value().doubleValue());
    assertEquals(110, pinned.samples().get(0).receivedAtMillis());
    assertThrows(RunStartException.class, () ->
        runs.stages().window("token", "plant", "run", event, 100, original.branch(), 302L));

    var target = new DiagnosticCapture.Target("run", "graph", "run", "v1", "1", "P101", "out0", event);
    var start = new DiagnosticCapture.Request(target, null, false);
    var first = runs.capture("token", "plant", start);
    assertEquals(input.roles(), first.sample().row().values());
    var poll = new DiagnosticCapture.Request(target, first.windowId(), false);
    assertNull(runs.capture("token", "plant", poll).sample());
    time.set(15_000_000_000L);
    assertEquals("EXPIRED", runs.capture("token", "plant", poll).reason());

    var second = runs.capture("token", "plant", start);
    permit.set(false);
    var again = new DiagnosticCapture.Request(target, second.windowId(), false);
    assertEquals("REVOKED", runs.capture("token", "plant", again).reason());
    assertEquals(403, assertThrows(RunStartException.class, () ->
        runs.stages().window("token", "plant", "run", event, 100, original.branch(), 301L)).status());
    assertEquals(page, runs.stages().progress("token", "plant", "run", 0, 16));
    permit.set(true);
    assertEquals("EXPIRED", runs.capture("token", "plant", again).reason());
    var third = runs.capture("token", "plant", start);
    assertEquals("ACTIVE", third.reason());
    current.set(false);
    assertEquals(404, assertThrows(RunStartException.class, () ->
        runs.stages().progress("token", "plant", "run", 0, 16)).status());
    assertEquals("EXPIRED", runs.capture("token", "plant",
        new DiagnosticCapture.Request(target, third.windowId(), false)).reason());
  }
}
