package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.id;
import static io.gewu.platform.worker.commit.PointSubscriptionTest.*;
import static io.gewu.platform.worker.publication.PublicationPlan.Mode.*;
import static io.gewu.platform.worker.publication.PublicationPanel.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.ManagedTimeHost.Emission;
import io.gewu.platform.worker.publication.*;
import io.gewu.platform.worker.publication.PublicationPanel.Selection;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ManagedPublicationTest {
  static final Partition SOURCE = new Partition(SPACE, id("U"), id("V7"), id("calculation"), id("p0"));
  static final BusinessKey PUMP = new BusinessKey(id("asset"), id("P101"));
  static final Identity PANEL = id("pressure");
  static final Identity PERIOD = id("period");
  static final Revision REV = new Revision("3");
  static final Map<String, String> FIELDS = Map.of("dp", "delta");
  static final PointStream.Binding POINT = new PointStream.Binding(DP.target(), DP.point(), REV,
      PublicationPanel.bindingId(PANEL, DP.target()), "dp", 15000, Set.of());
  static final List<Selection> OUTPUTS = List.of(
      new Selection(id("each"), REV, EVERY_RESULT, null, FIELDS, Set.of(), 0, false),
      new Selection(id("change"), REV, ON_CHANGE, UPDATES_AND_FINAL, FIELDS, Set.of("dp"), 0, false),
      new Selection(PERIOD, REV, PERIODIC, UPDATES_AND_FINAL, FIELDS, Set.of(), 5000, true),
      new Selection(DP.target(), REV, EVERY_RESULT, null, FIELDS, Set.of(), 0, false));

  static InputContracts.Binding edge(boolean revisions) {
    var fields = new TreeMap<String, EventContract.Field>();
    fields.put("delta", new EventContract.Field(new ValueType.NullableType(ValueType.Primitive.FLOAT64),
        true, "MPa", null));
    if (revisions) {
      for (var name : List.of("start", "end", "asOf", "revision"))
        fields.put(name, new EventContract.Field(ValueType.Primitive.INT64, true, null, null));
      for (var name : List.of("stage", "resultId"))
        fields.put(name, new EventContract.Field(ValueType.Primitive.STRING, true, null, null));
    }
    var changes = revisions
        ? new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("resultId"), true)
        : new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false);
    var contract = new EventContract(id("pressure"), Set.of("ROW"), fields,
        new EventContract.KeySemantics("asset", List.of("entityKey"), id("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1000000, Map.of()),
        changes, Set.of("GOOD", "UNAVAILABLE"));
    return new InputContracts.Binding(id("edge"), id("calc"), "row", contract);
  }

  static PublicationPanel panel(Partition partition, boolean revisions, List<Selection> outputs, boolean allowed) {
    var resources = new HashMap<Identity, ResourceSnapshot>();
    for (var item : outputs) {
      boolean point = item.target().equals(DP.target());
      var doc = new ConfigurationJsonCodec().canonicalize("""
          {"spaceId":"plant-a","objectId":"P101","bindingRevision":"%s","kind":"%s",
           "fields":{"dp":{"type":"FLOAT64","unit":"MPa"}}}
          """.formatted(item.revision().value(), point ? "POINT" : "HTTP"));
      resources.put(item.target(), new ResourceSnapshot(item.target(), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
          doc.fingerprint(), doc.value(), allowed ? Set.of(point ? "point.write" : "result.publish") : Set.of()));
    }
    return new PublicationPanel(partition, PUMP, PANEL, edge(revisions), outputs, resources, Map.of(DP.target(), POINT));
  }

  static Emission emission(long offset, long second, Double value, long revision) {
    var fields = new HashMap<String, PublicValue>();
    fields.put("delta", value == null ? NullValue.INSTANCE : new Float64Value(value));
    RecordChange change = new RecordChange.Append();
    if (revision > 0) {
      fields.put("stage", new TextValue(second == 10 ? "FINAL" : "UPDATE"));
      fields.put("resultId", new TextValue("interval"));
      fields.put("revision", new Int64Value(revision));
      fields.put("start", new Int64Value(0));
      fields.put("end", new Int64Value(10000));
      fields.put("asOf", new Int64Value(second * 1000));
      change = new RecordChange.Upsert(id("interval"), new Revision(Long.toString(revision)));
    }
    var owner = new ManagedFrame.Owner(SPACE, SOURCE.runScope(), SOURCE.stageId(), id("calc"), PUMP);
    return new Emission(owner, id("trigger-" + offset), "row", new OutputRecord("ROW", new TextValue("P101"),
        new TimestampValue(second, 0), new ObjectValue(fields),
        new Quality(Set.of(value == null ? "UNAVAILABLE" : "GOOD"), null, List.of()), change));
  }

  private List<String> targets(ManagedPublication.Candidate value) {
    return value.calculations().stream().flatMap(c -> c.results().stream()).flatMap(r -> r.targets().stream())
        .map(t -> t.targetId().value()).toList();
  }

  @Test void finalIsExplicitEvenWhenUnchangedAndCannotBeReopened() {
    var runtime = new ManagedPublication(panel(SOURCE, true, OUTPUTS, true));
    var first = runtime.accept(runtime.initial(), emission(1, 1, .75, 1), 0, 1000);
    assertEquals(List.of("change"), targets(first));
    assertTrue(first.points().isEmpty());
    assertNull(first.calculations().get(0).results().get(0).finalizedAtMillis());
    var second = runtime.accept(first.state(), emission(2, 3, .75, 2), 0, 3000);
    assertTrue(targets(second).isEmpty());
    var state = runtime.restore(second.state().bytes());
    assertThrows(IllegalArgumentException.class, () -> runtime.accept(state, emission(3, 1, .75, 1), 0, 3100));
    assertThrows(IllegalArgumentException.class, () -> runtime.accept(state, emission(3, 3, .76, 2), 0, 3100));
    var tick = runtime.tick(state, PERIOD, 5000);
    assertEquals(List.of("period"), targets(tick));
    var body = JsonMapper.builder().build().readTree(tick.payloads().values().iterator().next());
    assertEquals(2, body.at("/window/revision").longValue());
    assertEquals("UPDATE", body.at("/window/stage").stringValue());
    var last = runtime.accept(tick.state(), emission(4, 10, .75, 3), 0, 10000);
    assertEquals(List.of("change", "each", "period"), targets(last));
    assertEquals(1, last.points().size());
    assertEquals(10000, last.calculations().get(0).results().get(0).finalizedAtMillis());
    assertThrows(IllegalArgumentException.class, () -> runtime.accept(last.state(), emission(5, 10, .75, 3), 0, 10001));
    var settled = runtime.tick(last.state(), PERIOD, 10000);
    assertTrue(settled.calculations().isEmpty());
    assertTrue(runtime.accept(settled.state(), emission(5, 10, .75, 3), 0, 10001).calculations().isEmpty());
    assertThrows(IllegalArgumentException.class, () -> runtime.accept(settled.state(), emission(6, 10, .8, 4), 0, 10002));
  }

  @Test void changingOneTargetRetainsOtherCursorsAndInvalidationClearsOldValue() {
    var runtime = new ManagedPublication(panel(SOURCE, false, OUTPUTS, true));
    var first = runtime.accept(runtime.initial(), emission(1, 1, .75, 0), 0, 1000);
    var second = runtime.tick(first.state(), PERIOD, 5000);
    var changed = new ArrayList<>(OUTPUTS);
    changed.set(0, new Selection(id("each"), new Revision("4"), EVERY_RESULT, null, FIELDS, Set.of(), 0, false));
    Collections.reverse(changed);
    var next = new ManagedPublication(panel(new Partition(SPACE, id("U"), id("V8"), SOURCE.stageId(), id("p0")),
        false, changed, true));
    assertThrows(IllegalArgumentException.class, () -> next.restore(second.state().bytes()));
    var state = next.transfer(runtime, runtime.restore(second.state().bytes()));
    assertEquals(second.state().targets().get("period"), state.targets().get("period"));
    assertFalse(state.targets().get("each").valid());
    assertTrue(next.tick(state, PERIOD, 5000).calculations().isEmpty());
    assertThrows(IllegalArgumentException.class, () -> next.tick(state, PERIOD, 15000));
    var same = next.accept(state, emission(2, 6, .75, 0), 0, 6000);
    assertEquals(List.of("each"), targets(same));
    assertEquals(1, same.points().size());
    var invalid = next.accept(same.state(), emission(3, 7, null, 0), 0, 7000);
    assertTrue(targets(invalid).isEmpty());
    var body = JsonMapper.builder().build().readTree(PartitionUpdate.decode(invalid.points().get(0).payload()));
    assertEquals("INVALIDATED", body.path("kind").stringValue());
    assertFalse(body.has("fields"));
    assertTrue(next.accept(invalid.state(), emission(4, 8, null, 0), 0, 8000).points().isEmpty());
    var tick = next.tick(invalid.state(), PERIOD, 10000);
    assertTrue(targets(tick).isEmpty());
    assertEquals(List.of("change", "each"), targets(next.accept(tick.state(), emission(5, 11, .75, 0), 0, 11000)));
  }

  @Test void rejectsUnauthorizedDuplicateAndCyclicBindings() {
    assertThrows(IllegalArgumentException.class, () -> panel(SOURCE, false, OUTPUTS, false));
    assertThrows(IllegalArgumentException.class, () -> panel(SOURCE, false, List.of(OUTPUTS.get(0), OUTPUTS.get(0)), true));
    var bad = new Selection(DP.target(), REV, PERIODIC, FINAL_ONLY, FIELDS, Set.of(), 5000, true);
    assertThrows(IllegalArgumentException.class, () -> panel(SOURCE, false, List.of(bad), true));
    var a = binding(1);
    var b = binding(2);
    var c = binding(3);
    PointStream.requireAcyclic(List.of(depends(a, b), depends(b, c), c));
    assertEquals("POINT_DEPENDENCY_CYCLE", assertThrows(IllegalArgumentException.class, () ->
        PointStream.requireAcyclic(List.of(depends(a, b), depends(b, c), depends(c, a)))).getMessage());
    assertThrows(IllegalArgumentException.class, () -> PointStream.requireAcyclic(List.of(depends(a, a))));
  }

  private PointStream.Binding depends(PointStream.Binding point, PointStream.Binding input) {
    return new PointStream.Binding(point.target(), point.point(), point.revision(), point.node(), point.field(),
        point.validMillis(), Set.of(input.point()));
  }
}
