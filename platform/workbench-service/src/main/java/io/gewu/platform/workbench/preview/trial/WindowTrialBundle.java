package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionPlanner.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.PreparedGraphSnapshot;
import java.util.*;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 仅脚本和预算由隔离宿主预置，图、机组和包回执必须来自同主体、同修订的本次复核。 */
final class WindowTrialBundle {
  record Inputs(String graphDigest, String targetRevision, long partitionBytes, int partitionTimers,
                long memberBytes, int memberTimers, List<TrialReplay.Script> scripts) {}

  static TrialCatalog.Bundle prepare(String revision, PreparedGraphSnapshot draft,
                                     ScenarioWindowSource.Checked checked, Inputs input) {
    var graph = PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8));
    require(graph.value().equals(input.graphDigest()) && !input.scripts().isEmpty(), "TRIAL_LAYOUT_MISMATCH");
    var nodes = GraphDocuments.input("trial", revision, draft.title(), draft.graphJson(), draft.editorStateJson());
    var topology = new GraphStructureAnalyzer().analyze(nodes.graph());
    require(topology.issues().isEmpty() && topology.order().equals(List.of("source", "window", "equal"))
        && checked.receipts.keySet().equals(Set.copyOf(topology.order())), "TRIAL_CHAIN_REQUIRED");

    if (!(checked.snapshot instanceof AssetBindingSnapshot snapshot))
      throw new IllegalArgumentException("TRIAL_CHAIN_REQUIRED");
    var ref = snapshot.ref();
    var caps = TrialPlan.CAPS.stream().sorted().map(Identity::new).toList();
    var budget = new Budget(input.partitionBytes(), input.partitionTimers(), caps);
    var stages = new ArrayList<Stage>();
    var exchanges = new ArrayList<Exchange>();
    var proofs = new TreeMap<String, TrialCatalog.ProofPair>();
    var discoveries = new ArrayList<PackageDigest>();
    for (var name : topology.order()) {
      var raw = checked.receipts.get(name);
      var response = PackagePlanningWire.response(raw.resolved());
      var node = response.resolved();
      require(node.nodeId().value().equals(name), "TRIAL_CHAIN_REQUIRED");
      proofs.put(name, new TrialCatalog.ProofPair(raw.discovery(), raw.discovered(), raw.resolution(), raw.resolved()));
      discoveries.add(response.discoveryDigest());

      // 每泵独立窗口，末级按冻结关系换键。禁止根据脚本中实际出现的泵缩小应到集合。
      var keys = name.equals("equal") ? List.of(ref.groupId()) : snapshot.members();
      var members = keys.stream().map(k -> new Member(k, input.memberBytes(), input.memberTimers(), null)).toList();
      var demands = node.requirements();
      stages.add(new Stage(node.nodeId(), demands.partition(), demands.orderingProfile(), caps,
          List.of(budget), null, members));
      for (var edge : topology.edges()) {
        if (!name.equals(edge.to().nodeId())) continue;
        var from = new Identity(edge.from().nodeId());
        var id = new Identity(edge.edgeId());
        exchanges.add(name.equals("equal") ? Exchange.toGroup(id, from, node.nodeId(), snapshot)
            : new Exchange(id, from, node.nodeId(), null, List.of()));
      }
    }

    var source = checked.connector();
    var basis = PlanningFingerprint.of("trial-resolutions", discoveries);
    var fingerprint = PlanningFingerprint.of("trial-plan", List.of(graph, basis, source.profile(), source.descriptorDigest()));
    var layout = LogicalPartitionPlan.freeze(new Request(fingerprint, Preference.BALANCED, 1, 1, stages, exchanges),
        Strategy.STABLE);
    return new TrialCatalog.Bundle(source, layout.digest().value(), layout.payload(), proofs,
        ref.contentDigest().value(), ref.groupId().value(), ref.revision().value(), ref.contentDigest().value(),
        new AssetBindingSnapshotJsonCodec().write(snapshot), input.targetRevision(), List.copyOf(input.scripts()));
  }
}
