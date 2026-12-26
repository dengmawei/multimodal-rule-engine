package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.AssetBindingSnapshot;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.time.Instant;
import java.util.*;

/** 均温运行只用冻结成员解释采样。发布变化只产生提示，不替换当前分母、绑定或交付责任。 */
public final class PointDiagnosis {
  private PointDiagnosis() {}

  public record Release(Identity graph, Identity version, AssetBindingSnapshot snapshot,
                        long validityMillis, List<Target> targets) {
    public Release {
      List.of(graph, version, snapshot);
      new AssetBindingSnapshotJsonCodec().write(snapshot);
      targets = List.copyOf(targets);
      if (validityMillis <= 0 || targets.isEmpty() || bindings(targets).size() != targets.size()) {
        throw new IllegalArgumentException("POINT_RELEASE_INVALID");
      }
    }

    private static Map<Identity, Revision> bindings(List<Target> targets) {
      var values = new LinkedHashMap<Identity, Revision>();
      targets.forEach(target -> values.put(target.targetId(), target.bindingVersion()));
      return values;
    }

    public List<String> changes(Release published) {
      if (published == null) return List.of();
      var next = published.snapshot();
      if (!graph.equals(published.graph()) || !snapshot.ref().spaceId().equals(next.ref().spaceId())
          || !snapshot.ref().groupId().equals(next.ref().groupId())
          || (version.equals(published.version()) && !equals(published))) {
        throw new IllegalStateException("POINT_RELEASE_MISMATCH");
      }

      var changes = new ArrayList<String>();
      for (var asset : snapshot.members()) {
        var before = snapshot.bindings().get(asset);
        var after = next.bindings().get(asset);
        if (after == null) changes.add("移除成员 " + asset.value());
        else if (!before.equals(after) || !snapshot.stream().ref().equals(next.stream().ref())
            || !snapshot.template().equals(next.template())) {
          changes.add(asset.value() + " 绑定变更 " + before.acquisitionPointId().value() + " / "
              + before.bindingRevision().value() + " → " + after.acquisitionPointId().value() + " / "
              + after.bindingRevision().value());
        }
      }
      for (var asset : next.members()) {
        if (!snapshot.bindings().containsKey(asset)) changes.add("新增成员 " + asset.value());
      }
      var remaining = bindings(published.targets());
      for (var target : targets) {
        var after = remaining.remove(target.targetId());
        if (after == null) changes.add("移除目标 " + target.targetId().value());
        else if (!target.bindingVersion().equals(after)) {
          changes.add("目标 " + target.targetId().value() + " 绑定 " + target.bindingVersion().value()
              + " → " + after.value());
        }
      }
      remaining.forEach((id, rev) -> changes.add("新增目标 " + id.value() + " 绑定 " + rev.value()));
      if (validityMillis != published.validityMillis()) {
        changes.add("有效期 " + validityMillis + " → " + published.validityMillis() + " ms");
      }
      if (changes.isEmpty() && !version.equals(published.version())) changes.add("成员、绑定、目标与有效期未变");
      return List.copyOf(changes);
    }
  }

  public record Member(String assetId, String state, String lastValidAt) {
    public boolean missing() { return !"VALID".equals(state) && !"RECOVERED".equals(state); }
  }

  /** 与 Worker 的有效期边界一致，采用已提交采样时间。浏览器刷新时间不能让成员过期。 */
  public static List<Member> members(Release release, Map<Identity, Long> times, long eventTime) {
    return release.snapshot().members().stream().map(asset -> {
      var time = times.get(asset);
      if (time == null) return new Member(asset.value(), "MISSING", null);
      boolean expired = Long.compareUnsigned(eventTime - time, release.validityMillis()) >= 0;
      return new Member(asset.value(), expired ? "EXPIRED" : "VALID", Instant.ofEpochMilli(time).toString());
    }).toList();
  }

  public record Node(String nodeId, String operatorType, String state) {}
  public record Port(String nodeId, String portId) {}
  public record Edge(String edgeId, Port from, Port to) {}

  /** 节点来自运行计划。端口沿用固定四算子契约，禁止从草稿按名称反查。 */
  public record Nodes(String input, String associate, String mean, String output) {
    public Nodes {
      Set.of(input, associate, mean, output).forEach(Identity::new);
    }

    public List<Edge> edges() {
      return List.of(new Edge("reading", new Port(input, "reading"), new Port(associate, "sample")),
          new Edge("members", new Port(associate, "members"), new Port(mean, "collection")),
          new Edge("average", new Port(mean, "average"), new Port(output, "result")));
    }

    public List<Node> states(String calculation, String delivery, String failedNode) {
      var list = new ArrayList<Node>();
      boolean blocked = false;
      for (var id : List.of(input, associate, mean, output)) {
        String state = blocked ? "WAITING" : "NORMAL";
        if (id.equals(failedNode)) state = "FAILED";
        else if (id.equals(associate) && calculation.equals("WAITING")) state = "WAITING";
        if (id.equals(output) && !delivery.equals("NONE")) state = delivery;
        list.add(new Node(id, id.equals(input) ? "数据输入" : id.equals(associate) ? "成员关联"
            : id.equals(mean) ? "集合均值" : "结果输出", state));
        blocked |= state.equals("FAILED") || state.equals("WAITING");
      }
      return list;
    }
  }

  /** 仅接收执行端已确定的业务错误，通信超时、提交未知和交付拒绝不能进入此类型。 */
  public enum Failure {
    EVENT_TIME_REGRESSION("采样时间早于机组最近一次采样，成员关联失败"),
    INPUT_INVALID("采样不符合冻结的输入契约"),
    MEAN_INVALID("成员集合不满足均值计算条件");

    public final String reason;
    Failure(String reason) { this.reason = reason; }

    public String node(Nodes nodes) {
      return switch (this) {
        case EVENT_TIME_REGRESSION -> nodes.associate();
        case INPUT_INVALID -> nodes.input();
        case MEAN_INVALID -> nodes.mean();
      };
    }
  }
}
