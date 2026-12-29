package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.sdk.PointResources;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.workbench.graph.domain.GraphException;
import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** 读取权限只在一次图分析中有效。同一冻结引用只读一次，不向其他算子投影成员数据。 */
public final class GraphPointBindings {
  public interface Reader {
    BindingSnapshot read(String bearer, SnapshotRef reference, Duration remaining)
        throws IOException, InterruptedException;

    default JsonNode directory(String bearer, Identity space) throws IOException, InterruptedException {
      throw new IOException("ASSET_SERVICE_UNAVAILABLE");
    }

    default JsonNode metering(String bearer, Identity space, Identity group, AssetResourceRef ref)
        throws IOException, InterruptedException {
      throw new IOException("ASSET_SERVICE_UNAVAILABLE");
    }
  }

  private static final String INPUT = "gewu.point.input";
  private static final String ASSOCIATION = "gewu.member.association";
  private final Reader reader;

  Reader reader() { return reader; }
  private final Supplier<String> targetGrants;
  private final Supplier<String> outputTargets;
  private final Set<SnapshotRef> samplingReferences;

  public GraphPointBindings(Reader reader) {
    this(reader, () -> "");
  }

  public GraphPointBindings(Reader reader, Supplier<String> targetGrants) {
    this(reader, targetGrants, () -> "[]");
  }

  public GraphPointBindings(Reader reader, Supplier<String> targetGrants, Supplier<String> outputTargets) {
    this(reader, targetGrants, outputTargets, Set.of());
  }

  public GraphPointBindings(Reader reader, Supplier<String> targetGrants, Supplier<String> outputTargets,
                            Collection<SnapshotRef> samplingReferences) {
    this.samplingReferences = Set.copyOf(samplingReferences);
    this.outputTargets = outputTargets;
    this.reader = reader;
    this.targetGrants = targetGrants;
  }

  Set<SnapshotRef> approved(Identity space, String group, String digest) {
    var result = new HashSet<SnapshotRef>();
    for (var ref : samplingReferences)
      if (ref.spaceId().equals(space) && ref.groupId().value().equals(group)
          && ref.contentDigest().value().equals(digest)) result.add(ref);
    return result;
  }

  Map<String, JsonNode> directory(Identity space) {
    return OutputTargets.read(outputTargets.get(), space);
  }

  /** 仅按需核对本次编辑范围。资产目录不跨用户缓存，拒绝和服务故障都不能退回编辑器计数。 */
  PressureScope pressureScope(String bearer, Identity space, String editor) throws InterruptedException {
    var scope = GraphDocuments.read(editor).get("pressureScope");
    if (scope == null) return null;
    return PressureScope.verify(scope, space, assets(bearer, space));
  }

  JsonNode assets(String bearer, Identity space) throws InterruptedException {
    try {
      var directory = reader.directory(bearer, space);
      if (directory == null) throw new GraphException("ASSET_SCOPE_DENIED", 403);
      return directory;
    } catch (IOException error) {
      throw new GraphException("ASSET_SERVICE_UNAVAILABLE", 503);
    }
  }

  record Result(Map<Identity, Context> contexts, Map<String, GraphSemanticAnalyzer.Issue> failures,
                Map<SnapshotRef, AssetBindingSnapshot> snapshots, Map<PackageDigest, MultiRoleSnapshot> sampling) {}

  Result prepare(String bearer, Identity space, LogicalGraph graph, Context base, long deadline)
      throws InterruptedException {
    return prepare(bearer, space, graph, base, deadline, null);
  }

  Result prepare(String bearer, Identity space, LogicalGraph graph, Context base, long deadline,
      GraphPlanningProfile profile) throws InterruptedException {
    var grants = new HashSet<>(Arrays.asList(targetGrants.get().split(",")));
    var contexts = new HashMap<Identity, Context>();
    var failures = new LinkedHashMap<String, GraphSemanticAnalyzer.Issue>();
    var references = new HashMap<String, SnapshotRef>();
    var loaded = new HashMap<SnapshotRef, AssetBindingSnapshot>();
    var sampling = new HashMap<PackageDigest, MultiRoleSnapshot>();
    var snapshots = new SnapshotReads(bearer, deadline);
    Map<String, JsonNode> directory = null;
    for (var node : graph.nodes()) {
      var id = new Identity(node.nodeId());
      contexts.put(id, base);
      var type = node.packageBinding().operatorType();
      if (SamplingAssets.requiresSnapshot(type, node.configJson())) {
        var ref = profile == null ? null :
            profile.samplingReference(space, node.packageBinding().digest(), node.configJson());
        String field = SamplingAssets.referenceField(type);
        var fetched = ref == null ? null : snapshots.read(ref);
        var resource = fetched instanceof MultiRoleSnapshot roles
            ? SamplingAssets.project(type, node.configJson(), roles) : null;
        if (resource == null) {
          var code = snapshots.unavailable.contains(ref) ? "NODE_RESOLUTION_UNAVAILABLE" : "SAMPLING_SNAPSHOT_REQUIRED";
          failures.put(node.nodeId(), new GraphSemanticAnalyzer.Issue(code, node.nodeId(), null, null, field, null));
        } else {
          sampling.put(resource.contentDigest(), (MultiRoleSnapshot) fetched);
          contexts.put(id, new Context(base.revision(), Map.of(resource.resourceId(), resource)));
        }
        continue;
      }
      if (OutputTargets.OPERATOR.equals(type)) {
        if (directory == null) directory = directory(space);
        var resource = OutputTargets.resolve(directory, GraphDocuments.read(node.configJson()));
        if (resource == null) {
          failures.put(node.nodeId(), new GraphSemanticAnalyzer.Issue(
              "TARGET_SCOPE_DENIED", node.nodeId(), null, "result", "target", null));
        } else {
          contexts.put(id, new Context(base.revision(), Map.of(resource.resourceId(), resource)));
        }
        continue;
      }
      if ("gewu.result.output".equals(type)) {
        var targets = targetContext(space, base, GraphDocuments.read(node.configJson()), grants);
        if (targets == null) {
          failures.put(node.nodeId(), new GraphSemanticAnalyzer.Issue(
              "TARGET_SCOPE_DENIED", node.nodeId(), null, "result", "targets", null));
        } else contexts.put(id, targets);
        continue;
      }
      if (!INPUT.equals(type) && !ASSOCIATION.equals(type)) continue;
      var input = INPUT.equals(type);
      var config = GraphDocuments.read(node.configJson());
      // 样例批准的上限是 15 秒。区分无效参数与越权，最终仍须满足原包 schema 和精确配置许可。
      if (!input && config.has("validForMillis")) {
        // 规范化可能把 15000 写成 1.5E+4。按精确十进制值判断，避免按 JSON 词法或浮点舍入判定。
        var millis = new ConfigurationJsonCodec().canonicalize(node.configJson()).value().values().get("validForMillis");
        String reason = null;
        if (!(millis instanceof PublicValue.DecimalValue number)
            || number.value().signum() <= 0 || number.value().scale() > 0) {
          reason = "VALIDITY_INVALID";
        } else if (number.value().compareTo(java.math.BigDecimal.valueOf(15_000)) > 0) {
          reason = "VALIDITY_SCOPE_DENIED";
        }
        if (reason != null) {
          failures.put(node.nodeId(), new GraphSemanticAnalyzer.Issue(
              reason, node.nodeId(), null, "sample", "validForMillis", null));
          continue;
        }
      }
      String port = input ? "reading" : "sample";
      String field = input ? config.path("fieldPath").asString("fieldPath") : "snapshot";
      var ref = config.path("snapshot");
      String code = "SNAPSHOT_MISMATCH";
      if (!ref.isObject()) {
        code = "BINDING_MISSING";
      } else if (space.value().equals(ref.path("spaceId").asString(""))) {
        try {
          var key = new SnapshotRef(space, new Identity(text(ref, "groupId")),
              new Revision(text(ref, "revision")), new PackageDigest(text(ref, "contentDigest")));
          references.put(node.nodeId(), key);
          var fetched = snapshots.read(key);
          if (snapshots.unavailable.contains(key)) code = "NODE_RESOLUTION_UNAVAILABLE";
          else if (fetched instanceof AssetBindingSnapshot snapshot) {
            loaded.put(key, snapshot);
            var relation = PointResources.relation(snapshot, input ? Set.of("group.read", "stream.read") : Set.of("group.read"));
            if (matches(config, relation, input)) {
              contexts.put(id, new Context(base.revision(), Map.of(key.groupId(), relation)));
              continue;
            }
            if (!input) code = "MEMBERS_CHANGED";
          }
        } catch (IllegalArgumentException invalid) {
          // 引用格式、摘要或测点类型不符，禁止转用当前版本。
        }
      }
      failures.put(node.nodeId(), new GraphSemanticAnalyzer.Issue(code, node.nodeId(), null, port, field, null));
    }

    // 同形读数也可能来自另一份快照。保留关联配置，要求用户确认后再同步。
    for (var edge : graph.edges()) {
      var from = edge.from().nodeId();
      var to = edge.to().nodeId();
      if ("reading".equals(edge.from().portId()) && "sample".equals(edge.to().portId())
          && references.containsKey(from) && references.containsKey(to)
          && !failures.containsKey(from) && !references.get(from).equals(references.get(to))) {
        failures.putIfAbsent(to, new GraphSemanticAnalyzer.Issue("SNAPSHOT_MISMATCH", to,
            edge.edgeId(), "sample", "snapshot", null));
      }
    }
    return new Result(contexts, failures, loaded, Map.copyOf(sampling));
  }

  /** 单次分析内共享读取结果，明确缺失和读取不可用分别缓存。跨请求必须重新授权。 */
  private final class SnapshotReads {
    private final String bearer;
    private final long deadline;
    private final Map<SnapshotRef, BindingSnapshot> values = new HashMap<>();
    private final Set<SnapshotRef> unavailable = new HashSet<>();

    SnapshotReads(String bearer, long deadline) {
      this.bearer = bearer;
      this.deadline = deadline;
    }

    BindingSnapshot read(SnapshotRef ref) throws InterruptedException {
      if (values.containsKey(ref)) return values.get(ref);
      BindingSnapshot result = null;
      try {
        var remaining = Duration.ofNanos(deadline - System.nanoTime());
        if (remaining.toMillis() < 1) throw new IOException();
        var fetched = reader.read(bearer, ref, remaining);
        if (fetched != null && ref.equals(fetched.ref())) result = fetched;
      } catch (IOException offline) {
        unavailable.add(ref);
      } catch (IllegalArgumentException invalid) {
        // 版本、引用或正文校验失败，禁止回退到当前版本。
      }
      values.put(ref, result);
      return result;
    }
  }

  /** 目标权限由空间授予，禁止从图配置推导权限。只向输出包提供本节点请求的已授权修订。 */
  private static Context targetContext(Identity space, Context base, JsonNode config, Set<String> grants) {
    var targets = config.path("targets");
    if (!targets.isArray() || targets.isEmpty()) return null;
    var resources = new HashMap<Identity, ResourceSnapshot>();
    try {
      for (var item : targets) {
        var id = new Identity(text(item, "id"));
        var revision = new Revision(text(item, "bindingRevision"));
        if (!grants.contains(space.value() + "/" + id.value() + "/" + revision.value())) return null;
        var digest = PlanningFingerprint.of("result-target-v1", List.of(space, id, revision));
        var description = new PublicValue.ObjectValue(Map.of(
            "bindingRevision", new PublicValue.TextValue(revision.value())));
        resources.put(id, new ResourceSnapshot(id, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
            digest, description, Set.of("result.publish")));
      }
      return new Context(base.revision(), resources);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static String text(JsonNode value, String key) {
    return value.path(key).asString("");
  }

  private static boolean matches(JsonNode config, ResourceSnapshot relation, boolean input) {
    var fields = relation.description().values();
    var points = (PublicValue.ObjectValue) fields.get("points");
    if (points.values().size() != 2) return false;
    if (input) {
      return List.of("sourceInstanceId", "streamId", "streamRevision", "parserRevision", "templatePointId", "fieldPath")
          .stream().allMatch(key -> ((PublicValue.TextValue) fields.get(key)).value().equals(text(config, key)));
    }
    var members = config.path("members");
    return relation.resourceId().value().equals(text(config, "groupId")) && members.isArray() && members.size() == 2
        && !members.get(0).equals(members.get(1))
        && members.valueStream().allMatch(id -> points.values().containsKey(id.asString("")));
  }
}
