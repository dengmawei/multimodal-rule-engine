package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;

import io.gewu.platform.contracts.Identity;
import java.util.*;

/** 组树、物理部件与生产关联分别寻址。只有明确保存的集合成员才用于冻结。 */
public final class AssetGraph {
  public enum Relation { TREE, PART, PRODUCTION, GROUP_POINT }
  public record Edge(Relation kind, String parent, String role, String target) {
    public Edge {
      new Identity(parent);
      new Identity(role);
      new Identity(target);
    }
  }
  public record Scope(List<String> direct, List<String> subtree, List<String> linked) {}
  public record Impact(String groupId, Scope before, Scope after, List<Reference> snapshots) {}
  public record Projection(String role, String owner, String revision, List<Point> points) {}

  private final AssetDirectory directory;
  private final Map<Relation, Map<String, List<Edge>>> outgoing = new EnumMap<>(Relation.class);

  public AssetGraph(AssetDirectory directory, List<Edge> edges) {
    this.directory = directory;
    for (var kind : Relation.values()) outgoing.put(kind, new HashMap<>());
    var parents = new HashSet<String>();
    var roles = new HashSet<List<String>>();
    for (var edge : edges) {
      var parent = edge.parent();
      var target = edge.target();
      var kind = edge.kind();
      boolean group = kind == Relation.TREE || kind == Relation.GROUP_POINT;
      require((group ? directory.groups() : directory.assets()).containsKey(parent)
          && (kind == Relation.TREE ? directory.groups() : directory.assets()).containsKey(target),
          "/target", "RELATION_ENDPOINT_MISSING");
      if (kind == Relation.GROUP_POINT) {
        require(!directory.groups().get(parent).members().contains(target)
            && roles.add(List.of(kind.name(), parent)) && parents.add(kind.name() + target),
            "/target", "INVALID_GROUP_OWNER");
      } else {
        require(!parent.equals(target), "/target", "RELATION_CYCLE");
        if (kind != Relation.PRODUCTION)
          require(parents.add(kind.name() + target), "/target", "MULTIPLE_PARENTS");
        if (kind == Relation.PART)
          require(roles.add(List.of(kind.name(), parent, edge.role())), "/role", "DUPLICATE_ROLE");
      }
      outgoing.get(kind).computeIfAbsent(parent, ignored -> new ArrayList<>()).add(edge);
    }
    // 写入前的候选边也按数据库的稳定次序展开，预检和回读得到相同清单。
    outgoing.values().forEach(index -> index.values().forEach(list ->
        list.sort(Comparator.comparing(Edge::role).thenComparing(Edge::target))));
    acyclic(Relation.TREE);
    acyclic(Relation.PART);
  }

  private void acyclic(Relation kind) {
    var children = outgoing.get(kind);
    var roots = new HashSet<>(children.keySet());
    children.values().forEach(edges -> edges.forEach(edge -> roots.remove(edge.target())));
    var queue = new ArrayDeque<>(roots);
    int remaining = children.size();
    while (!queue.isEmpty()) {
      var edges = children.get(queue.remove());
      if (edges == null) continue;
      remaining--;
      edges.forEach(edge -> queue.add(edge.target()));
    }
    require(remaining == 0, "/target", "RELATION_CYCLE");
  }

  private List<Edge> edges(Relation kind, String id) {
    return outgoing.get(kind).getOrDefault(id, List.of());
  }

  /** 只投影直接子件或组本身的点，业务点所有权和绑定写入入口始终留在源实例。 */
  public List<Projection> project(Relation kind, String id) {
    require(kind == Relation.PART || kind == Relation.GROUP_POINT, "/kind", "INVALID_PROJECTION");
    require((kind == Relation.PART ? directory.assets() : directory.groups()).containsKey(id),
        "/id", "RELATION_ENDPOINT_MISSING");
    return edges(kind, id).stream().map(edge -> {
      var owner = directory.assets().get(edge.target());
      return new Projection(edge.role(), owner.assetId(), owner.revision(), List.copyOf(owner.points()));
    }).toList();
  }

  public Scope scope(String group) {
    var root = directory.groups().get(group);
    require(root != null, "/groupId", "GROUP_NOT_FOUND");
    var tree = new LinkedHashSet<String>();
    var queue = new ArrayDeque<String>();
    queue.add(group);
    while (!queue.isEmpty()) {
      var id = queue.remove();
      tree.addAll(directory.groups().get(id).members());
      edges(Relation.TREE, id).forEach(e -> queue.add(e.target()));
    }
    var linked = new LinkedHashSet<>(tree);
    for (var member : tree)
      edges(Relation.PRODUCTION, member).forEach(e -> linked.add(e.target()));
    return new Scope(List.copyOf(root.members()), List.copyOf(tree), List.copyOf(linked));
  }

  public List<Impact> impacts(AssetGraph after, Edge change) {
    var result = new ArrayList<Impact>();
    for (var group : directory.groups().values()) {
      var id = group.groupId();
      var old = scope(id);
      var updated = after.scope(id);
      boolean relevant = switch (change.kind()) {
        case GROUP_POINT -> id.equals(change.parent());
        case PART, PRODUCTION -> old.subtree().contains(change.parent());
        case TREE -> id.equals(change.parent());
      };
      if (relevant || !old.equals(updated))
        result.add(new Impact(id, old, updated, List.copyOf(group.snapshots())));
    }
    return List.copyOf(result);
  }
}
