package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.plan.DebugRun;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** 断言只比较已获授权的捕获投影。过滤、截断或运行未结束时，观察到的次数只是下界。 */
public final class DebugReports {
  private DebugReports() {}

  public record Assertion(String recordKind, String entity, String field, int expectedOccurrences,
      long observedOccurrences, String status) {}
  public record Report(DebugSessions.View session, String execution, String assertionStatus, String businessCompleteness,
      String captureCompleteness, long totalEffects, boolean truncated, List<DebugRun.Effect> effects,
      List<Assertion> assertions, List<String> limitations, DebugRun.Evidence evidence) {}

  static Report pending(DebugSessions.View session, DebugFixture fixture) {
    var assertions = fixture.expected().stream().map(spec -> assertion(spec, 0, "NOT_EVALUATED")).toList();
    return new Report(session, "NOT_STARTED", "NOT_EVALUATED", "UNKNOWN", "NOT_STARTED", 0,
        false, List.of(), assertions, List.of(), null);
  }

  static Report unusedExpired(DebugSessions.View session, DebugFixture fixture) {
    return new Report(session,"CANCELLED","NOT_EVALUATED","UNKNOWN","NOT_STARTED",0,false,List.of(),
        pending(session,fixture).assertions(),List.of("UNUSED_SESSION_EXPIRED"),null);
  }

  static Report evaluate(DebugSessions.View session, DebugFixture fixture, DebugRun.Observation observation) {
    var events = observation.effects().stream().map(effect -> GraphDocuments.read(effect.eventPayload()).required("value")).toList();
    boolean complete = "COMPLETED".equals(observation.execution()) && "COMPLETE".equals(observation.captureCompleteness())
        && !observation.truncated() && observation.totalEffects() == events.size();
    var assertions = fixture.expected().stream().map(spec -> evaluate(spec, events, complete)).toList();
    String summary = assertions.isEmpty() ? "NOT_EVALUATED"
        : assertions.stream().anyMatch(a -> a.status().equals("FAILED")) ? "FAILED"
        : assertions.stream().allMatch(a -> a.status().equals("PASSED")) ? "PASSED" : "INCONCLUSIVE";

    return new Report(session, observation.execution(), summary, observation.businessCompleteness(),
        observation.captureCompleteness(), observation.totalEffects(), observation.truncated(),
        observation.effects(), assertions, observation.limitations(), observation.evidence());
  }

  private static Assertion evaluate(DebugFixture.Expected spec, List<JsonNode> events, boolean complete) {
    long matches = 0;
    boolean ambiguous = !complete;
    var expected = GraphDocuments.read(spec.taggedValue());
    for (var event : events) {
      var kind = event.get("recordKind");
      var entity = event.at("/entityKey/data/value");
      if (kind != null && !spec.recordKind().equals(kind.asText()) || entity.isString() && !spec.entity().equals(entity.asText())) continue;
      var value = event.at("/payload/data/values").get(spec.field());
      if (value != null && !expected.equals(value)) continue;
      if (kind == null || !entity.isString() || value == null) ambiguous = true;
      else matches++;
    }
    String outcome = matches > spec.occurrences() ? "FAILED" : ambiguous ? "INCONCLUSIVE"
        : matches == spec.occurrences() ? "PASSED" : "FAILED";
    return assertion(spec, matches, outcome);
  }

  private static Assertion assertion(DebugFixture.Expected spec, long matches, String status) {
    return new Assertion(spec.recordKind(), spec.entity(), spec.field(), spec.occurrences(), matches, status);
  }
}
