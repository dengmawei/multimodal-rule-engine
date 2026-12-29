package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.control.domain.RunTransfer.Branch;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.control.application.ManagedRunSample.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅核对移交证据与冻结资源。构造四节点拓扑，不替代包准入和真实部署。 */
class MeterCalendarDispatchTest {
  private final ConfigurationJsonCodec json = new ConfigurationJsonCodec();

  @Test void sameResourceMustYieldTwoDifferentCalendarViews() throws Exception {
    var fixtures = Path.of("../contract-json/src/test/resources/metering-calendar/v1");
    var document = Files.readString(fixtures.resolve("calendar-v3.json"));
    var ref = new AssetResourceRef(id("plant"), AssetResourceRef.Kind.PRODUCTION_CALENDAR,
        id("line"), new Revision("3"));
    var calendar = new MeteringResourceJsonCodec().readCalendar(
        document, ref, new AssetResourceRef.ReadScope(ref.spaceId(), Set.of(ref)));
    var segment = CalendarSegment.of(ref, id("original"), new FixedCalendar(calendar.zoneId(), calendar.periods()));
    var raw = "{\"published\":" + document + ",\"segments\":[" + new MeteringResourceJsonCodec().writeSegment(segment) + "]}";
    var resource = new ResourceSnapshot(ref.resourceId(), ResourceSnapshot.Kind.CALENDAR,
        digest(raw), json.canonicalize(raw).value(), Set.of("readCalendar"));
    var scopeJson = Files.readString(fixtures.resolve("scope.json"));
    var scope = new ResourceSnapshot(id("workshop"), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        digest(scopeJson), json.canonicalize(scopeJson).value(), Set.of("read"));
    var resources = Map.of(scope.resourceId(), scope, ref.resourceId(), resource);
    var plan = MeterPlan.meter(digest("graph"), List.of(spec(0, Map.of()), spec(1, Map.of(scope.resourceId(), scope)),
        spec(2, resources), spec(3, resources)));

    var actual = MeterDispatch.calendars(plan);
    assertEquals(2, actual.size());
    assertEquals(Map.of(id("shift"), Set.of(View.SHIFT), id("day"), Set.of(View.NATURAL_DAY)),
        actual.stream().collect(java.util.stream.Collectors.toMap(Branch::node, Branch::views)));
    for (var branch : actual) {
      assertEquals(ref, branch.calendar().ref());
      assertEquals(calendar, branch.calendar());
      assertEquals(resource.contentDigest(), branch.resource());
    }
  }

  private NodeSpec spec(int index, Map<Identity, ResourceSnapshot> resources) {
    var config = json.canonicalize("""
        {"spaceId":"plant","scopeId":"workshop","scopeVersion":"1","unit":"kWh","direction":"IMPORT",
         "calendarId":"line","calendarVersion":"3","field":"reading","policy":"TIMELY","view":"%s"}
        """.formatted(index == 2 ? "SHIFT" : "NATURAL_DAY"));
    var contract = IntervalCoverageContract.contract();
    var shape = new PortContract.EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(),
        contract.timeSemantics().domain(), List.of(), contract.qualityCodes(), false);
    var out = new PortContract("out", PortContract.Direction.OUTPUT, "source",
        new PortContract.Cardinality(0, 2), shape, PortContract.OutputRule.RESOLVED, null);
    var requirements = new NodeRequirements(new NodeRequirements.Partition(id("devices"), contract.keySemantics()),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, id("event-ms"), false, false),
        id("ordered"), NodeRequirements.AsyncMode.NONE, contract.changeSemantics().modes(), id("append"), id("default"));
    var dependencies = new HashMap<Identity, PackageDigest>();
    resources.forEach((key, value) -> dependencies.put(key, value.contentDigest()));
    var node = new ResolvedNode(id(MeterPlan.IDS.get(index)), MeterPlan.TYPES.get(index), zip,
        new ConfigView(config.value()), config.fingerprint(), new PortShape(List.of(out)), Map.of("out", contract),
        List.of(), requirements, dependencies, Set.of(), List.of());
    return new NodeSpec(node, new Revision("1"), id("attempt"), index == 0 ? Role.SOURCE : Role.OPERATOR,
        index == 0 ? new Connector(id("counter-source"), digest("source")) : null, digest("context"), resources);
  }
}
