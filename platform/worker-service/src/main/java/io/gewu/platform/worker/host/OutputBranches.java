package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Result;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.publication.*;
import io.gewu.platform.worker.publication.PublicationPolicy.*;
import java.util.*;

/** 同一业务结果按稳定节点顺序展开。实例由加载宿主持有和关闭，回调不接触提交器及外部连接。 */
public final class OutputBranches {
  public record Branch(ResolvedNode node, ResourceSnapshot binding, ReceiptOutput sink) {}
  private record Bound(ReceiptOutput sink, PublicationPolicy policy) {}

  /** 与本轮其他状态、输入位置一起装入一个 Step。发布受限的节点保留原因，兄弟节点继续。 */
  public record Candidate(Map<Identity, Decision> decisions) {
    public Candidate {
      decisions = Collections.unmodifiableMap(new LinkedHashMap<>(decisions));
    }

    public List<Change> changes() {
      return decisions.values().stream().flatMap(d -> d.changes().stream()).toList();
    }

    public List<PointUpdate> points() {
      return decisions.values().stream().flatMap(d -> d.points().stream()).toList();
    }

    public List<PartitionUpdate.Output> deliveries() {
      return decisions.values().stream().flatMap(d -> d.deliveries().stream()).toList();
    }
  }

  private final Map<Identity, Bound> branches = new TreeMap<>(Comparator.comparing(Identity::value));

  public OutputBranches(Partition partition, InputContracts.Binding source, List<Branch> outputs) {
    this(partition, source, outputs, null);
  }

  public OutputBranches(Partition partition, InputContracts.Binding source, List<Branch> outputs, Identity subject) {
    this(partition, source, outputs, subject, null);
  }

  public OutputBranches(Partition partition, InputContracts.Binding source, List<Branch> outputs, Identity subject,
                        io.gewu.platform.plan.SamplingActivation.Origin origin) {
    var targets = new HashSet<Identity>();
    if (outputs.isEmpty()) throw new IllegalArgumentException("OUTPUT_BRANCH_REQUIRED");
    for (var output : outputs) {
      var plan = new PublicationPlan(partition, output.node(), source, output.binding(), subject, origin);
      var bound = new Bound(Objects.requireNonNull(output.sink()), new PublicationPolicy(plan));
      if (!targets.add(output.binding().resourceId()) || branches.put(output.node().nodeId(), bound) != null)
        throw new IllegalArgumentException("OUTPUT_DUPLICATE_BRANCH");
    }
  }

  public PublicationPolicy policy(Identity node) {
    var bound = branches.get(node);
    if (bound == null) throw new IllegalArgumentException("OUTPUT_UNKNOWN_BRANCH");
    return bound.policy();
  }

  /** 状态由调用方按分区与业务键传入。只有首次启动使用 initial，恢复缺口不得当作新键。 */
  public Candidate accept(Map<Identity, State> states, Result result, EventRecord event, long clock) {
    return accept(states, result, event, clock, null, null);
  }

  Candidate accept(Map<Identity, State> states, Result result, EventRecord event, long clock,
                   RuntimeCommit.Partition partition, Identity domain) {
    if (!states.keySet().equals(branches.keySet())) throw new IllegalArgumentException("OUTPUT_MISSING_STATE");

    var decisions = new LinkedHashMap<Identity, Decision>();
    for (var entry : branches.entrySet()) {
      var node = entry.getKey();
      var branch = entry.getValue();
      decisions.put(node, branch.policy().accept(states.get(node), result, event, clock,
          () -> invoke(branch.sink(), event), partition, domain));
    }
    return new Candidate(decisions);
  }

  private ReceiptOutput.Intent invoke(ReceiptOutput sink, EventRecord event) {
    var intents = new ArrayList<ReceiptOutput.Intent>(1);
    try (var scope = new PluginInvocationScope(sink.getClass().getClassLoader())) {
      sink.onResult(new InputEvent("result", event), intent -> {
        if (!intents.isEmpty()) throw new IllegalArgumentException("OUTPUT_SINGLE_INTENT_REQUIRED");
        intents.add(Objects.requireNonNull(intent));
      });
    }
    if (intents.size() != 1) throw new IllegalArgumentException("OUTPUT_SINGLE_INTENT_REQUIRED");
    return intents.get(0);
  }
}
