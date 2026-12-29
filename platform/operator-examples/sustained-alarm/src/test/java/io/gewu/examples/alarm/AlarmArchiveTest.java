package io.gewu.examples.alarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.SamplingChecks;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.alarm.Samples.*;
import static org.junit.jupiter.api.Assertions.*;

class AlarmArchiveTest {
  @TempDir Path root;

  @Test void trustedSourceContainsOnlyTheConnector() throws Exception {
    var source = Archives.snapshot();
    var capabilities = Set.of("PORT_DISCOVERY_V1");
    var context = new ResolveContext(new Identity("source"), new Revision("1"), Map.of(), capabilities);
    var request = PlanningWire.Request.discover(new Identity("discover"), source.digest(),
        source.manifest().operatorType(), new ConfigurationJsonCodec().canonicalize("{}"), context, null);
    var discovery = source.plan(root, request);
    assertEquals("OK", discovery.code(), discovery::toString);
    var result = source.plan(root, request.resolve(new Identity("resolve"), discovery.ports(),
        new InputContracts(Map.of())));
    assertEquals("OK", result.code(), result::toString);
    assertNull(SamplingChecks.nodeMismatch(source.manifest(), result.resolved(), capabilities));
    assertEquals("groups", result.resolved().requirements().partition().keyDomain().value());
    try (var loader = source.load(root)) {
      assertEquals(GroupSnapshot.class.getName(), source.factory(loader).getClass().getName());
      assertThrows(ClassNotFoundException.class, () -> loader.loadClass(SustainedAlarm.class.getName()));
    }
  }

  @Test void exactArchiveAndReopenedCallbacks() throws Exception {
    var archive = Archives.build();
    var upstream = condition().outputContracts().get("out");
    var node = archive.resolve(root, upstream, example(), STRICT);
    assertEquals("alarmStatus", node.stateDescriptors().get(0).stateName());
    assertEquals(Set.of("KEYED_STATE_V1"), archive.manifest().requiredCapabilities());
    assertEquals(Set.of("PORT_DISCOVERY_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE",
        "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE"), archive.manifest().providedCapabilities());
    archive.resolve(root, upstream, example().replace("STRICT", "TIMELY"), TIMELY);

    var config = new ConfigurationJsonCodec().canonicalize(example());
    var missing = new ResolveContext(node.nodeId(), new Revision("1"), Map.of(),
        Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "EVENT_TIME_TIMER_V1"));
    var request = PlanningWire.Request.discover(new Identity("missing"), archive.digest(), node.operatorType(),
        config, missing, null).resolve(new Identity("reject"), node.portShape(), inputs(upstream));
    var rejected = archive.plan(root, request);
    assertEquals("MANAGED_COMBINATION_MISSING", rejected.code());
    assertNull(rejected.resolved());

    var events = replay(archive, node);
    assertEquals(events, replay(archive, node));
    var rows = new ArrayList<String>();
    rows.add("transition,conditionSince,triggeredAt,effectiveTime,evidenceId,evidenceTime,episodeId,eventId");
    for (var event : events) {
      var fields = event.payload().values();
      var values = new ArrayList<String>();
      for (String key : rows.get(0).split(",")) {
        var v = fields.get(key);
        values.add(v instanceof TextValue t ? t.value() : Long.toString(((TimestampValue) v).epochSeconds()));
      }
      rows.add(String.join(",", values));
    }
    Files.write(Path.of("target/events.csv"), rows);
    assertTrue(rows.get(1).startsWith("TRIGGERED,50,110,110,s4,100,"));
    assertTrue(rows.get(2).startsWith("RECOVERED,170,110,200,s8,170,"));
    assertEquals(rows.get(1).split(",")[6], rows.get(2).split(",")[6]);
    assertNotEquals(rows.get(1).split(",")[7], rows.get(2).split(",")[7]);
  }

  private List<OutputRecord> replay(Archives.Material archive, ResolvedNode node) throws Exception {
    var fixture = JsonMapper.builder().build().readTree(Files.readString(SOURCE));
    var lines = Files.readAllLines(Path.of("package/timeline.csv"));
    var outputs = new ArrayList<OutputRecord>();
    ManagedFrame frame = null;
    int step = 0;
    int revision = 0;
    // 每步都释放原加载器。只把上一轮工作集和原输入位置交给新实例。
    for (var sample : fixture.get("actions")) {
      try (var loader = archive.load(root); var h = new Harness(archive.factory(loader), node)) {
        assertSame(loader, h.operator.getClass().getClassLoader());
        if (frame != null) h.frames.put("U01", frame);
        int at = sample.get("at").intValue();
        h.advance("U01", at);
        if (!sample.has("action")) {
          var temp = sample.get("fields").get("temperature");
          h.input("U01", evaluate(h.condition, reading("U01", at,
              temp.isNull() ? null : temp.intValue(), ++revision, at + 120, "D1.D2")));
        }
        frame = h.frames.get("U01");
        outputs.addAll(h.events);
        var state = h.status("U01");
        String since = state.get("conditionSince") instanceof TimestampValue t ? Long.toString(t.epochSeconds()) : "";
        assertEquals(lines.get(++step), at + "," + ((TextValue) state.get("phase")).value() + ","
            + ((BooleanValue) state.get("active")).value() + "," + since + "," + outputs.size());
      }
    }
    assertEquals(lines.size() - 1, step);
    return outputs;
  }
}
