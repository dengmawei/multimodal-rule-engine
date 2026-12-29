package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import java.util.function.Supplier;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 发布候选按原修订核验来源和完整成员。告警旁路不替换计数审计，候选不授予运行或外发权限。 */
public final class WindowPublication {
  public record Grant(String tenantId, String orgId, String spaceId, String actorId, String graphId,
                      String graphRevision, String bindingDigest, String snapshotDigest,
                      String graphDigest, long expiresAtMillis) {}

  private final Supplier<String> approvals;
  private final Supplier<String> alarms;
  private final Supplier<String> meters;
  private final Supplier<String> powers;
  private final GraphRunPreparation preparation;

  public WindowPublication(Supplier<String> approvals, GraphRunPreparation preparation) {
    this(approvals, () -> "[]", () -> "[]", preparation);
  }

  public WindowPublication(Supplier<String> approvals, Supplier<String> alarms,
                           Supplier<String> meters, GraphRunPreparation preparation) {
    this(approvals, alarms, meters, () -> "[]", preparation);
  }

  public WindowPublication(Supplier<String> approvals, Supplier<String> alarms,
                           Supplier<String> meters, Supplier<String> powers, GraphRunPreparation preparation) {
    this.powers = powers;
    this.meters = meters;
    this.alarms = alarms;
    this.approvals = approvals;
    this.preparation = preparation;
  }

  SamplingPublication.Prepared prepare(GraphActor actor, String graph, Revision revision,
      PreparedGraphSnapshot original, ScenarioForms.Scope scope, ScenarioWindowSource.Checked checked) {
    var kind = scope.selection().kind();
    var directory = switch (kind) {
      case ALARM -> alarms;
      case METER -> meters;
      case POWER -> powers;
      case WINDOW -> approvals;
      default -> throw new GraphException("GRAPH_PLAN_NOT_VALID", 409);
    };
    var ref = checked.snapshot.ref();
    var digest = PackageDigest.ofBytes(original.graphJson().getBytes(UTF_8));
    var matches = Arrays.stream(decode(directory.get(), Grant[].class)).filter(row ->
        actor.tenantId().equals(row.tenantId()) && actor.orgId().equals(row.orgId())
            && actor.spaceId().equals(row.spaceId()) && actor.actorId().equals(row.actorId())
            && graph.equals(row.graphId()) && revision.value().equals(row.graphRevision())
            && scope.bindingDigest().equals(row.bindingDigest()) && digest.value().equals(row.graphDigest())
            && ref.contentDigest().value().equals(row.snapshotDigest())
            && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    if (matches.size() != 1 || !actor.writable() || actor.validUntilMillis() <= System.currentTimeMillis())
      throw new GraphException(kind + "_PUBLICATION_DENIED", 403);

    var draft = input("publication", revision.value(), original.title(), original.graphJson(), original.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(draft.graph());
    var edges = new HashSet<>(ScenarioForms.edges(kind));
    edges.add(ScenarioForms.sourceEdge(kind));
    var order = switch (kind) {
      case METER -> MeterPlan.IDS;
      case POWER -> PowerPlan.IDS;
      case ALARM -> AlarmPlan.IDS;
      default -> List.of("source", "window", "equal");
    };
    if (!topology.issues().isEmpty() || !Set.copyOf(topology.order()).equals(Set.copyOf(order))
        || !edges.equals(Set.copyOf(topology.edges())) || topology.edges().size() != edges.size()
        || !checked.receipts.keySet().equals(Set.copyOf(topology.order())))
      throw new GraphException(kind + "_CHAIN_REQUIRED", 409);

    var specs = new ArrayList<NodeSpec>();
    var proofs = new TreeMap<String, SamplingAdmission.Receipt>();
    for (var name : order) {
      var receipt = checked.receipts.get(name);
      var pair = new SamplingAdmission.Receipt(receipt.discovery(), receipt.discovered(), receipt.resolution(),
          receipt.resolved());
      proofs.put(name, pair);
      var proof = pair.proof();
      var pin = PackagePlanningWire.request(proof.resolutionJson()).node();
      var node = proof.response().resolved();
      var declared = draft.graph().nodes().stream().filter(n -> name.equals(n.nodeId())).findFirst().orElseThrow();
      if (!declared.configJson().equals(new ConfigurationJsonCodec().canonicalize(pin.configJson()).json()))
        throw new GraphException(kind + "_CONFIG_CHANGED", 409);
      var resources = new HashMap<Identity, ResourceSnapshot>();
      node.fixedDependencies().keySet().forEach(key -> resources.put(key, pin.context().resources().get(key)));
      boolean source = "source".equals(name);
      specs.add(new NodeSpec(node, pin.catalogGeneration(), proof.response().basis().validationAttempt(),
          source ? Role.SOURCE : Role.OPERATOR, source ? checked.connector() : null,
          PlanningFingerprint.of("node-resource-context-v1", pin.context()), resources));
    }

    if (kind == ScenarioForms.Kind.POWER && draft.terminals().size() != 1)
      throw new GraphException("POWER_TARGET_UNAPPROVED", 409);
    var plan = switch (kind) {
      case METER -> MeterPlan.meter(digest, specs);
      case POWER -> PowerPlan.power(digest, specs, draft.terminals().get(0).receipt());
      case ALARM -> AlarmPlan.alarm(digest, specs, draft.alarmDelivery());
      default -> EventPlan.window(digest, specs);
    };
    if (plan.terminals().size() != draft.terminals().size()
        || !Set.copyOf(plan.terminals()).equals(Set.copyOf(draft.terminals())))
      throw new GraphException(kind + "_TARGET_UNAPPROVED", 409);
    checked.verify(plan, checked.snapshot);
    var references = preparation.verifyScenario(actor, graph, revision, original, draft, plan, Set.of());
    var prepared = new GraphRunPreparation.Prepared(actor.tenantId(), actor.orgId(), actor.spaceId(),
        graph, revision, plan, references);
    return new SamplingPublication.Prepared(prepared, new SamplingResources(List.of(ref), Map.of()),
        new SamplingAdmission(proofs));
  }
}
