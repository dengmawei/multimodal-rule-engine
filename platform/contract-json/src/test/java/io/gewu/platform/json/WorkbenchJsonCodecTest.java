package io.gewu.platform.json;

import static io.gewu.platform.json.WorkbenchMessages.*;
import static io.gewu.platform.json.WorkbenchObservation.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class WorkbenchJsonCodecTest {
  private static final Path ROOT = Path.of("src/test/resources/workbench");
  private final WorkbenchJsonCodec codec = new WorkbenchJsonCodec();
  private final JsonNode index = fixture("index.json");

  private static JsonNode fixture(String path) {
    try {
      return JsonSupport.parse(Files.readString(ROOT.resolve(path)));
    } catch (IOException error) {
      throw new AssertionError(path, error);
    }
  }

  private JsonNode raw(String name) {
    return fixture(index.path("messages").required(name).stringValue());
  }

  private <T> T data(String name, Class<T> type) {
    return type.cast(codec.read(raw(name).toString()).data());
  }

  @Test void versionedIndexResolvesPagesOperationsAndAllMessages() throws IOException {
    assertEquals("2.0.0", index.required("fixtureVersion").stringValue());
    assertEquals("unit-temperature-late-reading", index.required("caseId").stringValue());
    assertEquals("v2", index.required("caseVersion").stringValue());
    assertEquals(2, index.required("formatVersion").intValue());
    var paths = new HashSet<String>();
    var codes = EnumSet.noneOf(Code.class);
    for (var entry : index.required("messages").properties()) {
      var source = raw(entry.getKey());
      var message = assertDoesNotThrow(() -> codec.read(source.toString()), entry.getKey());
      assertEquals(message, codec.read(codec.write(message)));
      assertTrue(paths.add(entry.getValue().stringValue()));
      if (message.data() instanceof Problem problem) codes.add(problem.code());
    }
    assertEquals(EnumSet.allOf(Code.class), codes);
    for (var owner : List.of("C80", "C87", "C98", "C100", "C101", "FE17"))
      index.required("owners").required(owner).forEach(name -> raw(name.stringValue()));
    index.required("commands").forEach(flow -> flow.forEach(name -> raw(name.stringValue())));
    index.required("legacy").forEach(file -> paths.add(file.stringValue()));
    paths.add(index.required("reviewCases").stringValue());
    paths.add(index.required("invalidCases").stringValue());
    paths.add("index.json");
    try (var files = Files.walk(ROOT)) {
      assertEquals(paths, new HashSet<>(files.filter(p -> p.toString().endsWith(".json"))
          .map(p -> ROOT.relativize(p).toString().replace('\\', '/')).toList()));
    }
  }

  @Test void pagesStayOnOneOriginalEventAndRevision() {
    var pages = index.required("pages");
    var home = data(pages.required("home").stringValue(), Home.class);
    var draft = data(pages.required("window").stringValue(), Draft.class);
    var observation = data(pages.required("diagnostic").stringValue(), WorkbenchObservation.class);
    assertEquals(home.context(), observation.context());
    assertEquals(home.context().graph(), draft.graph());
    assertEquals(home.context().objectId(), draft.objectId());
    assertEquals(home.context().nodeId(), draft.output().nodeId());
    assertEquals("t5", home.context().eventId());
    assertEquals("U01", draft.objectId());
    assertEquals("8", draft.graph().graphRevision());
    assertEquals(19, draft.editSequence());
    assertEquals(100, draft.minimumCoveragePercent());
    assertEquals(2, draft.minimumMembers());
    assertEquals(10000, draft.windowMillis());
    assertEquals(15000, draft.validityMillis());
    assertEquals(Origin.RULE_SPECIFIED, draft.asset().origin());
    assertEquals(Origin.ASSET_INHERITED, data("calendar", Draft.class).calendar().origin());
    assertEquals(List.of("D1.temperature", "D2.temperature"),
        draft.inputs().stream().map(Input::businessPointId).toList());
    assertTrue(draft.inputs().stream().allMatch(i -> i.unit().equals("℃") && i.type().equals("FLOAT64")));
  }

  private ObjectNode calendarMessage(String name, String version, Origin origin) {
    var message = (ObjectNode) raw(name);
    var draft = (ObjectNode) message.at(name.equals("calendar") ? "/data" : "/data/draft");
    var calendar = (ObjectNode) raw("calendar").at("/data/calendar");
    calendar.put("publishedVersion", version);
    calendar.put("origin", origin.name());
    draft.set("calendar", calendar);
    return message;
  }

  @Test void rejectsNonCanonicalCalendarVersionsInEveryDraftEnvelope() {
    var checks = new ArrayList<Executable>();
    for (var name : List.of("calendar", "save", "preview")) {
      for (var origin : Origin.values()) {
        for (var invalid : List.of("v5", "05", "00", "5.0", "5e0", "-5", "+5", " 5", "9".repeat(129))) {
          var message = calendarMessage(name, invalid, origin);
          checks.add(() -> assertThrows(WireException.class, () -> codec.read(message.toString()),
              name + " " + origin + " " + invalid));
        }
      }
    }
    assertAll(checks);
  }

  @Test void calendarVersionsRoundTripWithoutRestrictingOtherAssetIdentifiers() {
    for (var name : List.of("calendar", "save", "preview")) {
      String path = name.equals("calendar") ? "/data" : "/data/draft";
      var injected = calendarMessage(name, "3", Origin.ASSET_INHERITED);
      ((ObjectNode) injected.at(path + "/calendar")).put("sourceId", "U01");
      assertThrows(WireException.class, () -> codec.read(injected.toString()));

      for (var origin : Origin.values()) {
        for (var version : List.of("0", "3", "4", "5", "9".repeat(128))) {
          var message = calendarMessage(name, version, origin);
          var asset = (ObjectNode) message.at(path + "/asset");
          asset.put("publishedVersion", origin == Origin.ASSET_INHERITED ? "v5" : "05");
          var roundTrip = JsonSupport.parse(codec.write(codec.read(message.toString())));
          assertEquals(message, roundTrip);
        }
      }
      var withoutCalendar = raw(name.equals("calendar") ? "window" : name);
      assertTrue(withoutCalendar.at(path + "/calendar").isNull());
      assertEquals(withoutCalendar, JsonSupport.parse(codec.write(codec.read(withoutCalendar.toString()))));
    }
  }

  @Test void keepsOriginalFieldsOnRenameAndBlocksLossySaves() {
    var legacy = index.required("legacy");
    var draft = codec.readLegacy(fixture(legacy.required("draft").stringValue()).toString());
    assertNull(draft.readOnlyReason());
    assertEquals("旧草稿", draft.title());
    var save = JsonSupport.parse(draft.rename("legacy-1", "新标题"));
    assertEquals(fixture(legacy.required("save").stringValue()), save);
    assertEquals(draft.graphJson(), save.required("graphJson").stringValue());
    assertTrue(draft.graphJson().contains("0.1234567890123456789"));
    assertEquals(draft.editorStateJson(), save.required("editorStateJson").stringValue());
    assertTrue(draft.editorStateJson().contains("0.1234567890123456789"));
    var receipt = fixture(legacy.required("receipt").stringValue());
    assertEquals(save.required("saveId"), receipt.required("saveId"));
    assertEquals(save.required("expectedRevision"), receipt.required("expectedRevision"));
    assertEquals("COMMITTED", receipt.required("phase").stringValue());
    assertEquals("8", receipt.required("resultRevision").stringValue());

    var future = codec.readLegacy(fixture(legacy.required("readOnly").stringValue()).toString());
    assertEquals(draft.title(), future.title());
    assertNotNull(future.readOnlyReason());
    assertThrows(WireException.class, () -> future.rename("other", "新标题"));
    var nested = (ObjectNode) fixture(legacy.required("draft").stringValue());
    var graph = JsonSupport.parse(draft.graphJson());
    ((ObjectNode) graph.required("nodes").get(0)).put("requiredExtension", true);
    nested.put("graphJson", graph.toString());
    assertNotNull(codec.readLegacy(nested.toString()).readOnlyReason());
    assertThrows(WireException.class, () -> codec.read(save.toString()));
    assertThrows(IllegalArgumentException.class, () -> codec.readLegacy(raw("window").toString()));
  }

  @Test void compareOriginalBeforeCheckingCurrentRevisionAndNeverTreatLookupAsWrite() {
    var current = data("window", Draft.class);
    var save = data("save", Save.class);
    assertEquals(Disposition.GRAPH_REVISION_CONFLICT, compare(save, null, current.graph()));
    assertEquals(Disposition.REQUEST_CONFLICT, compare(data("save-conflict", Save.class), save, current.graph()));
    assertEquals(Code.GRAPH_REVISION_CONFLICT, data("errors/graph_revision_conflict", Problem.class).code());
    assertEquals(Code.REQUEST_CONFLICT, data("errors/request_conflict", Problem.class).code());
    for (var name : List.of("save", "trial", "publish", "start")) {
      var command = data(name, Command.class);
      assertEquals(Disposition.NEW_REQUEST, compare(command, null, command.request().base()));
      assertEquals(Disposition.LOOKUP_ORIGINAL, compare(command, command, current.graph()));
      var lookup = data(name + "-lookup", RequestRef.class);
      assertEquals(command.request(), lookup);
      assertFalse(Command.class.isInstance(lookup));
      var unknown = data(name + "-unknown", Receipt.class);
      assertEquals(Next.LOOKUP, unknown.next());
      assertEquals(lookup, unknown.request());
      if (!name.equals("trial")) {
        var resolved = data(name + "-ok", Receipt.class);
        assertEquals(lookup, resolved.request());
        assertEquals(Phase.SUCCEEDED, resolved.phase());
      }
    }
  }

  @Test void previewTrialPublishAndStartBindDistinctEvidence() {
    var preview = data("preview", Preview.class);
    assertEquals(data("window", Draft.class), preview.draft());
    assertEquals(preview.draft().graph().graphRevision(), data("save-ok", Receipt.class).resultRevision());
    var plan = data("plan", Plan.class);
    assertEquals(preview.previewId(), plan.previewId());
    assertEquals(preview.draft().editSequence(), plan.editSequence());
    assertEquals(preview.draft().graph(), plan.plan().graph());
    var trial = data("trial", Trial.class);
    assertEquals(plan.plan(), trial.plan());
    assertEquals(index.required("sampleVersion").stringValue(), trial.sampleVersion());
    assertEquals(index.required("expectedRef").stringValue(), trial.expectationId());
    var report = data("report", Report.class);
    assertEquals(trial, report.trial());
    assertTrue(report.passed());
    var evidence = index.required("trialEvidence");
    assertEquals(trial.clockScriptId(), evidence.required("clockScriptId").stringValue());
    assertEquals(report.actualOutputId(), evidence.required("actualOutputId").stringValue());
    var inputs = data(evidence.required("sourceEvents").stringValue(), WorkbenchObservation.class).samples();
    int position = 0;
    for (var step : evidence.required("steps")) {
      for (var id : step.path("takeOver")) {
        var event = inputs.get(position++);
        assertEquals(step.required("atMillis").longValue(), event.takenOverAtMillis());
        assertEquals(id.stringValue(), event.eventId());
      }
    }
    assertEquals(4, position);
    assertEquals(position, inputs.size());
    evidence.required("outputs").forEach(name -> data(name.stringValue(), WorkbenchObservation.class));
    var publish = data("publish", Publish.class);
    assertEquals(report.reportId(), publish.reportId());
    assertEquals(plan.plan(), publish.plan());
    var start = data("start", Start.class);
    assertEquals(data("publish-ok", Receipt.class).publishedId(), start.publishedId());
    assertNotEquals(start.request().requestId(), publish.request().requestId());
    assertEquals(start.request().base(), publish.request().base());
    assertEquals(data("start-ok", Receipt.class).runId(), data("home", Home.class).context().runId());
  }

  @Test void reviewRequiresServerDecisionEvenWhenAllChecksPassed() {
    var cases = fixture(index.required("reviewCases").stringValue());
    for (var change : Change.values()) {
      var message = cases.required(change.name());
      var review = (Review) codec.read(message.toString()).data();
      assertEquals(List.of(change), review.changes());
      assertEquals(switch (change) {
        case LAYOUT, DESCRIPTION -> Decision.KEEP;
        case TARGET -> Decision.REUSE;
        default -> Decision.RETRIAL;
      }, review.decision());
      var altered = (ObjectNode) message.deepCopy().required("data");
      altered.remove("decision");
      invalidReview(altered);
      if (review.decision() == Decision.RETRIAL) {
        altered.put("decision", "REUSE");
        invalidReview(altered);
      }
    }
    for (var name : List.of("TARGET_DENIED", "TARGET_RETRIAL"))
      assertEquals(Decision.RETRIAL, ((Review) codec.read(cases.required(name).toString()).data()).decision());
    for (var field : List.of("mappingValid", "writeAllowed", "pathChecked", "capable")) {
      var altered = (ObjectNode) cases.required("TARGET").deepCopy().required("data");
      ((ObjectNode) altered.required("target")).put(field, false);
      invalidReview(altered);
    }
  }

  private void invalidReview(JsonNode data) {
    var body = JsonSupport.write(Map.of("formatVersion", 2, "kind", "review", "data", data));
    assertThrows(WireException.class, () -> codec.read(body));
  }

  @Test void lateReadingChangesOnlyOpenHistoryAndDoesNotProveCompleteness() {
    var timeline = index.required("timeline");
    assertEquals(3, timeline.size());
    for (int i = 0; i < 3; i++) {
      var frame = timeline.get(i);
      int time = List.of(10000, 12000, 13000).get(i);
      assertEquals(time, frame.required("atMillis").intValue());
      var timely = data(frame.required("timely").stringValue(), WorkbenchObservation.class);
      var complete = data(frame.required("complete").stringValue(), WorkbenchObservation.class);
      assertEquals(Branch.TIMELY, timely.branch());
      assertEquals(Branch.COMPLETE, complete.branch());
      assertEquals(10000L, timely.cutoffMillis());
      assertEquals(10000L, timely.finalizedAtMillis());
      assertEquals(Completeness.AS_RECEIVED, timely.result().completeness());
      assertEquals(26.0, timely.result().value());
      assertEquals(time, complete.context().observedAtMillis());
      assertNull(complete.cutoffMillis());

      checkContributions(timely, false);
      checkContributions(complete, i > 0);
      if (i == 0) {
        assertEquals(3, timely.samples().size());
        assertEquals(timely.samples(), complete.samples());
      } else {
        var late = complete.samples().get(3);
        assertEquals("t5", late.eventId());
        assertEquals(5000, late.sampledAtMillis());
        assertEquals(12000, late.takenOverAtMillis());
        assertEquals(20, late.value());
        assertTrue(late.included());
        assertEquals(late.eventId(), timely.samples().get(3).eventId());
        assertFalse(timely.samples().get(3).included());
      }
      if (i < 2) {
        assertNull(complete.trustedThroughMillis());
        assertNull(complete.finalizedAtMillis());
        assertEquals(State.WAITING, complete.result().state());
        assertNull(complete.result().value());
        assertEquals(Commit.NOT_OBSERVED, complete.computation());
      } else {
        assertEquals(10000L, complete.trustedThroughMillis());
        assertEquals(13000L, complete.finalizedAtMillis());
        assertEquals(Completeness.VERIFIED, complete.result().completeness());
        assertEquals(28.0, complete.result().value());
      }
    }
  }

  // 独立核对事件、分母、前值保持和每泵等权。等待快照可以解释贡献，但没有机组定稿值。
  private static void checkContributions(WorkbenchObservation view, boolean hasCorrection) {
    assertEquals("U01", view.context().objectId());
    assertEquals(0, view.context().startMillis());
    assertEquals(10000, view.context().endMillis());
    assertEquals(2, view.expectedMembers());
    assertEquals(2, view.members().size());
    assertEquals(List.of("D1", "D2"), view.members().stream().map(Contribution::deviceId).toList());
    assertEquals(List.of("P101", "P102"), view.members().stream().map(Contribution::objectId).toList());
    assertEquals("t9", view.members().get(0).currentEventId());
    assertEquals("s2", view.members().get(1).currentEventId());
    assertEquals(hasCorrection ? 16 : 12, view.members().get(0).mean());
    assertEquals(40, view.members().get(1).mean());
    var readings = Map.of("s1", 10, "t5", 20, "t9", 30, "s2", 40);
    var events = new HashMap<String, Sample>();
    for (var sample : view.samples()) {
      assertEquals(readings.get(sample.eventId()).doubleValue(), sample.value());
      assertEquals(15000, sample.validUntilMillis() - sample.sampledAtMillis());
      events.put(sample.eventId(), sample);
    }
    double total = 0;
    for (var member : view.members()) {
      assertEquals(10000, member.coveredMillis());
      double area = 0;
      for (var segment : member.segments()) {
        var sample = events.get(segment.eventId());
        assertEquals(sample.sampledAtMillis(), segment.startMillis());
        area += sample.value() * (segment.endMillis() - segment.startMillis());
      }
      assertEquals(area / 10000, member.mean());
      total += member.mean();
    }
    if (view.result().state() == State.FINAL) assertEquals(total / 2, view.result().value());
  }

  @Test void lookupOnlyOriginalAttemptAndSeparateComputationFromDelivery() {
    var observation = data("diagnostic", WorkbenchObservation.class);
    assertEquals(data("complete-13", WorkbenchObservation.class).result(), observation.result());
    assertEquals(State.FINAL, observation.result().state());
    assertEquals(Commit.COMMITTED, observation.computation());
    assertEquals(13000, observation.context().observedAtMillis());
    var a = observation.targets().get(0);
    var b = observation.targets().get(1);
    assertEquals("A", a.original().targetId());
    assertEquals(Delivery.CONFIRMED, a.receipt());
    assertEquals("B", b.original().targetId());
    assertEquals(Delivery.UNKNOWN, b.receipt());
    assertEquals(Permission.LOOKUP_ATTEMPT, b.allowedAction());
    assertNotEquals(a.original().effectId(), b.original().effectId());
    var query = data("attempt-lookup", AttemptRef.class);
    assertEquals(b.original(), query);
    assertEquals(query.attemptId(), data("errors/target_unknown", Problem.class).lookupRef());
    var after = data("attempt-confirmed", Target.class);
    assertEquals(query, after.original());
    assertEquals("B-1", query.attemptId());
    assertEquals(14000L, after.confirmedAtMillis());
    assertEquals(Delivery.CONFIRMED, after.receipt());
    assertEquals(1, b.sendCount());
    assertEquals(b.sendCount(), after.sendCount());
  }

  @Test void zeroPartialExpiredAndMissingRemainDistinct() {
    assertEquals(0.0, data("zero", WorkbenchObservation.class).result().value());
    var partial = data("partial", WorkbenchObservation.class);
    assertEquals(Completeness.PARTIAL, partial.result().completeness());
    assertEquals(1, partial.members().size());
    assertEquals(2, partial.expectedMembers());
    for (var name : List.of("missing", "expired")) {
      var view = data(name, WorkbenchObservation.class);
      assertEquals(State.valueOf(name.toUpperCase(Locale.ROOT)), view.result().state());
      assertNull(view.result().value());
      assertEquals(Commit.NOT_OBSERVED, view.computation());
      assertTrue(view.targets().isEmpty());
    }
  }

  @Test void rejectsMissingCoercedOrContradictoryFieldsAndRestrictedDetails() {
    var cases = fixture(index.required("invalidCases").stringValue());
    assertTrue(cases.size() >= 30);
    for (var vector : cases) {
      var source = raw(vector.required("base").stringValue());
      String pointer = vector.required("pointer").stringValue();
      int slash = pointer.lastIndexOf('/');
      var parent = (ObjectNode) source.at(pointer.substring(0, slash));
      String field = pointer.substring(slash + 1);
      assertTrue(parent.has(field));
      var value = vector.required("value");
      if (value.isString() && "<remove>".equals(value.stringValue())) parent.remove(field);
      else parent.set(field, value);
      assertThrows(WireException.class, () -> codec.read(source.toString()), vector.toString());
    }
    String denied = raw("errors/access_denied").toString();
    assertThrows(WireException.class, () -> codec.read(denied.replace("\"data\":{", "\"data\":{\"secret\":1,")));
    assertThrows(WireException.class, () -> codec.read(denied + "{}"));
    assertThrows(WireException.class, () -> codec.read(denied.replaceFirst("\\{", "{\"kind\":\"error\",")));
  }
}
