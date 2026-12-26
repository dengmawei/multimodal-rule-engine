package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.plan.SamplingTrial.*;
import static io.gewu.platform.workbench.graph.application.SamplingTrials.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.OutputObjects;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.util.*;

/** 按固定输入、对象、端口和窗口核对。截断只能证明次数下界，不能证明某项从未发生。 */
final class TrialAssertions {
  private TrialAssertions() {}
  private record Key(String node, String object) {}

  static Report evaluate(Version version, Command command, Map<String, NodeSpec> scope, Evidence evidence,
                         List<Expectation> expectations, boolean inputComplete) {
    var fixture = command.fixture();
    if (evidence == null || !command.runScope().equals(evidence.runScope())
        || !version.planFingerprint().equals(evidence.planFingerprint())
        || !fixture.digest().equals(evidence.fixtureDigest())
        || !Objects.equals(command.selectedNodeId(), evidence.selectedNodeId())
        || !List.copyOf(scope.keySet()).equals(evidence.nodes()) || evidence.observations() == null
        || evidence.observations().size() > fixture.captureLimit()) throw mismatch();

    var seen = new HashSet<String>();
    var coverage = new LinkedHashMap<Key, Coverage>();
    var missingInputs = new HashSet<Map.Entry<Integer, String>>();
    for (int i = 0; i < fixture.rows().size(); i++) {
      for (var role : fixture.rows().get(i).values().keySet()) missingInputs.add(Map.entry(i, role));
    }
    for (var row : evidence.observations()) {
      var node = scope.get(row.nodeId());
      if (node == null || row.objectId() == null || row.status() == null) throw mismatch();
      if (row.position() == -1) {
        if (node.role() != Role.SINK || row.atMillis() <= fixture.startMillis() || row.atMillis() > fixture.endMillis())
          throw mismatch();
      } else {
        if (row.position() < 0 || row.position() >= fixture.rows().size()) throw mismatch();
        var input = fixture.rows().get(row.position());
        if (row.atMillis() != input.atMillis()) throw mismatch();
        if (node.role() == Role.SOURCE) {
          if (!input.sourceNodeId().equals(row.nodeId()) || !input.assetId().equals(row.objectId())) throw mismatch();
          if (!"EMITTED".equals(row.status()) || row.port() == null
              || !missingInputs.remove(Map.entry(row.position(), row.port()))) throw mismatch();
        }
      }
      if (node.role() == Role.SINK) {
        var target = node.resourceSnapshots().values().iterator().next();
        if (!"result".equals(row.port()) || !OutputObjects.allowed(target).contains(new Identity(row.objectId()))
            || row.position() >= 0 && target.description().values().containsKey("memberIds")
                && !fixture.rows().get(row.position()).assetId().equals(row.objectId())
            || !Set.of("PUBLISHED", "BUFFERED", "UNCHANGED", "NO_VALUE", "NO_NEW_RESULT", "INVALIDATED",
                "MEMBER_LIMIT", "BYTE_LIMIT", "RATE_LIMIT", "DUPLICATE").contains(row.status())) throw mismatch();
      } else if (!"NO_OUTPUT".equals(row.status()) && (!"EMITTED".equals(row.status())
          || !node.resolved().outputContracts().containsKey(row.port()))) throw mismatch();
      if (Set.of("EMITTED", "PUBLISHED").contains(row.status())) {
        if (row.port() == null || row.fields() == null || !GraphDocuments.read(row.fields()).isObject()) throw mismatch();
      } else if (row.fields() != null) throw mismatch();
      if (row.atMillis() > fixture.startMillis()) {
        seen.add(row.nodeId());
        coverage.compute(new Key(row.nodeId(), row.objectId()), (key, prior) ->
            new Coverage(key.node(), key.object(), prior == null ? row.atMillis() : prior.firstMillis(),
                row.atMillis(), prior == null ? 1 : prior.observations() + 1));
      }
    }

    boolean complete = inputComplete && !evidence.truncated() && evidence.processed() == fixture.rows().size()
        && evidence.total() == evidence.observations().size() && missingInputs.isEmpty()
        && seen.containsAll(scope.keySet());
    var results = new ArrayList<Assertion>();
    for (var expected : expectations)
      results.add(assertion(expected, fixture, evidence.observations(), complete));
    String status = results.isEmpty() ? "NOT_EVALUATED"
        : results.stream().anyMatch(a -> a.status().equals("FAILED")) ? "FAILED"
        : results.stream().allMatch(a -> a.status().equals("PASSED")) ? "PASSED" : "INCONCLUSIVE";
    return new Report(version, evidence, complete, List.copyOf(coverage.values()), List.copyOf(results), status);
  }

  static void validate(Map<String, NodeSpec> scope, List<Expectation> expectations) {
    for (var expected : expectations) {
      var node = scope.get(expected.nodeId());
      require(node != null && expected.objectId() != null && expected.expectedOccurrences() >= 0
          && expected.field() != null && expected.port() != null
          && (expected.expectedValues() == null || expected.expectedValues().size() == expected.expectedOccurrences()
              && expected.expectedValues().stream().allMatch(v -> v != null && Double.isFinite(v))),
          "TRIAL_ASSERTION_INVALID");
      require(knownField(node, expected), "TRIAL_FIELD_UNKNOWN");
    }
  }

  private static boolean knownField(NodeSpec node, Expectation expected) {
    if (node.role() == Role.SINK) {
      var config = node.resolved().canonicalConfig().value();
      var fields = (ListValue) config.values().get("fields");
      return expected.port().equals("result") && fields.values().stream().anyMatch(field ->
          new TextValue(expected.field()).equals(((ObjectValue) field).values().get("name")));
    }
    var port = node.resolved().outputContracts().get(expected.port());
    return port != null && port.fields().containsKey(expected.field());
  }

  private static Assertion assertion(Expectation expected, Fixture fixture, List<Observation> rows, boolean complete) {
    int count = 0;
    boolean observed = false;
    boolean differs = false;
    for (var row : rows) {
      if (!expected.nodeId().equals(row.nodeId()) || !expected.objectId().equals(row.objectId())
          || row.atMillis() <= fixture.startMillis()) continue;
      observed = true;
      if (row.fields() == null || !expected.port().equals(row.port())) continue;
      var field = GraphDocuments.read(row.fields()).get(expected.field());
      if (field == null) {
        complete = false;
        continue;
      }
      if (expected.expectedValues() != null && count < expected.expectedOccurrences()) {
        if (!field.isNumber() || field.doubleValue() != expected.expectedValues().get(count)) differs = true;
      }
      count++;
    }
    boolean sufficient = complete && observed;
    var status = count > expected.expectedOccurrences() ? "FAILED" : !sufficient ? "INCONCLUSIVE"
        : differs || count != expected.expectedOccurrences() ? "FAILED" : "PASSED";
    return new Assertion(expected, count, status);
  }

  static String compare(Report first, Report second) {
    if (!first.complete() || !second.complete()
        || first.status().equals("INCONCLUSIVE") || second.status().equals("INCONCLUSIVE")) return "INCONCLUSIVE";
    return first.evidence().observations().equals(second.evidence().observations()) ? "SAME" : "DIFFERENT";
  }

  private static GraphException mismatch() {
    return new GraphException("TRIAL_EVIDENCE_MISMATCH", 502);
  }
}
