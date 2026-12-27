package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningContractChecks;
import io.gewu.platform.json.WireException;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.Edge;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.Endpoint;
import java.io.IOException;
import java.util.*;

/** 工作台图分析只消费包侧发现和解析的冻结证据。 */
public final class GraphSemanticAnalyzer {
  private final GraphStructureAnalyzer structure = new GraphStructureAnalyzer();
  private final ConfigurationJsonCodec configCodec = new ConfigurationJsonCodec();

  /**
   * 实现方须验证包服务出处、原验证尝试及资源冻结上下文，并核对本次请求摘要，
   * 以证明实际解析消费了本次逐边输入。仅回显同包身份不能复用旧解析回执。
   */
  public interface NodePlanner {
    Reply<Discovery> discover(LogicalGraph.Node node) throws IOException, InterruptedException;
    Reply<Resolution> resolve(Discovery discovery, InputContracts inputs) throws IOException, InterruptedException;
  }

  public record Discovery(String nodeId, GraphPackageBinding binding, Identity validationAttempt,
      String canonicalConfigJson, PackageDigest configFingerprint, PortShape ports,
      PackageDigest resourceContextFingerprint) {
    public Discovery {
      new Identity(nodeId);
      Objects.requireNonNull(binding);
      Objects.requireNonNull(validationAttempt);
      Objects.requireNonNull(canonicalConfigJson);
      Objects.requireNonNull(configFingerprint);
      Objects.requireNonNull(ports);
      Objects.requireNonNull(resourceContextFingerprint);
    }
  }

  public record Resolution(GraphPackageBinding binding, Identity validationAttempt, ResolvedNode node) {
    public Resolution {
      Objects.requireNonNull(binding);
      Objects.requireNonNull(validationAttempt);
      Objects.requireNonNull(node);
    }
  }

  public record Reply<T>(String code, T value, List<Diagnostic> diagnostics) {
    public Reply {
      new Identity(code);
      if (code.equals("OK") != (value != null)) throw new IllegalArgumentException("planning reply mismatch");
      diagnostics = List.copyOf(diagnostics);
    }
  }

  public record Issue(String code, String nodeId, String edgeId, String portId, String fieldPath, Diagnostic detail) {}
  public record Result(LogicalGraph graph, Map<String, Discovery> discovered, Map<String, ResolvedNode> nodes,
      Map<String, EventContract> edgeContracts, List<Issue> issues) {
    public Result {
      Objects.requireNonNull(graph);
      discovered = orderedCopy(discovered);
      nodes = orderedCopy(nodes);
      edgeContracts = orderedCopy(edgeContracts);
      issues = List.copyOf(issues);
    }

    private static <T> Map<String, T> orderedCopy(Map<String, T> values) {
      return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
  }

  private record Frozen(Discovery discovery, ConfigView config, Map<String, PortContract> ports) {}
  private record Connections(Map<String, List<Edge>> incoming, Set<String> blocked) {}
  private enum PortStatus { KNOWN, UNKNOWN, INVALID }

  public Result analyze(LogicalGraph graph, NodePlanner planner) throws InterruptedException {
    return analyze(graph, planner, Map.of());
  }

  Result analyze(LogicalGraph graph, NodePlanner planner, Map<String, Issue> failures) throws InterruptedException {
    return analyze(graph, planner, failures, Map.of());
  }

  /** 场景预检可从已核验字段推导入口契约。它仅用于检查算子链，不构成正式来源包或执行证据。 */
  Result analyze(LogicalGraph graph, NodePlanner planner, Map<String, Issue> failures,
      Map<String, EventContract> boundaries) throws InterruptedException {
    var topology = structure.analyze(graph);
    var issues = new LinkedHashSet<Issue>();
    for (var issue : topology.issues())
      issues.add(issue(issue.code(), issue.nodeId(), issue.edgeId(), issue.portId()));

    var nodes = new TreeMap<String, LogicalGraph.Node>();
    var duplicates = new HashSet<String>();
    for (var node : graph.nodes())
      if (nodes.putIfAbsent(node.nodeId(), node) != null) duplicates.add(node.nodeId());
    duplicates.forEach(nodes::remove);

    // 配置准入与拓扑解析独立。即使草稿存在环，也要校验各唯一节点的配置，随后仍只按拓扑顺序解析契约。
    var frozen = new LinkedHashMap<String, Frozen>();
    for (var node : nodes.values()) {
      if (failures.containsKey(node.nodeId())) {
        var failure = failures.get(node.nodeId());
        issues.add(failure);
        // 目标失权不影响静态端口发现，保留连线和上游字段，禁止执行依赖目标授权的解析。
        if (!"TARGET_SCOPE_DENIED".equals(failure.code())) continue;
      }
      var proof = discover(node, planner, issues);
      if (proof != null) frozen.put(node.nodeId(), proof);
    }
    var connections = connect(graph, topology, frozen, issues, boundaries);
    var resolved = new LinkedHashMap<String, ResolvedNode>();
    var edgeContracts = new LinkedHashMap<String, EventContract>();
    for (String node : topology.order()) {
      var proof = frozen.get(node);
      if (proof == null) continue;
      var incoming = connections.incoming().getOrDefault(node, List.of());
      var inputs = inputs(node, proof, incoming, resolved, edgeContracts, issues, boundaries.get(node));
      if (inputs == null || connections.blocked().contains(node) || failures.containsKey(node)) continue;
      var value = resolve(node, proof, inputs, planner, issues);
      if (value != null) resolved.put(node, value);
    }
    var discovered = new LinkedHashMap<String, Discovery>();
    frozen.forEach((node, proof) -> {
      var identity = proof.discovery();
      discovered.put(node, new Discovery(identity.nodeId(), identity.binding(), identity.validationAttempt(),
          identity.canonicalConfigJson(), identity.configFingerprint(), canonicalShape(proof.ports()),
          identity.resourceContextFingerprint()));
    });
    return new Result(graph, discovered, resolved, edgeContracts, List.copyOf(issues));
  }

  private Frozen discover(LogicalGraph.Node node, NodePlanner planner, Set<Issue> issues)
      throws InterruptedException {
    try {
      var reply = planner.discover(node);
      if (!acceptReply(node.nodeId(), reply, issues)) return null;
      var proof = reply.value();
      var config = configCodec.canonicalize(proof.canonicalConfigJson());
      if (node.nodeId().equals(proof.nodeId()) && node.packageBinding().equals(proof.binding())
          && config.json().equals(proof.canonicalConfigJson()) && config.fingerprint().equals(proof.configFingerprint())
          && proof.ports().ports().size() <= 256)
        return new Frozen(proof, new ConfigView(config.value()), ports(proof.ports()));
      issues.add(issue("NODE_DISCOVERY_BINDING_MISMATCH", node.nodeId(), null, null));
    } catch (WireException invalid) {
      issues.add(issue("NODE_DISCOVERY_BINDING_MISMATCH", node.nodeId(), null, null));
    } catch (IOException unavailable) {
      issues.add(issue("NODE_DISCOVERY_UNAVAILABLE", node.nodeId(), null, null));
    }
    return null;
  }

  private static Connections connect(LogicalGraph graph, GraphStructureAnalyzer.Result topology,
      Map<String, Frozen> frozen, Set<Issue> issues, Map<String, EventContract> boundaries) {
    var incoming = new HashMap<String, List<Edge>>();
    var blocked = new HashSet<String>();
    var invalidInputs = new HashSet<Endpoint>();
    var connectedIds = new HashSet<>(topology.edges().stream().map(Edge::edgeId).toList());
    var counts = new HashMap<Endpoint, Integer>();
    boundaries.keySet().forEach(id -> counts.put(new Endpoint(id, "in"), 1));
    var uncertain = new HashMap<Endpoint, Integer>();
    for (var edge : graph.edges().stream().sorted(GraphStructureAnalyzer.EDGE_ORDER).toList()) {
      var source = checkPort(frozen, issues, edge.from(), edge.edgeId(), PortContract.Direction.OUTPUT);
      var target = checkPort(frozen, issues, edge.to(), edge.edgeId(), PortContract.Direction.INPUT);
      if (!connectedIds.contains(edge.edgeId()) || source == PortStatus.INVALID || target == PortStatus.INVALID) {
        invalidInputs.add(edge.to());
        continue;
      }
      incoming.computeIfAbsent(edge.to().nodeId(), ignored -> new ArrayList<>()).add(edge);
      // 已确知违法的边不能满足最小连接数，也不能消耗最大连接数。尚未知的边只贡献上界。
      var counter = source == PortStatus.KNOWN && target == PortStatus.KNOWN ? counts : uncertain;
      counter.merge(edge.from(), 1, Integer::sum);
      counter.merge(edge.to(), 1, Integer::sum);
    }
    invalidInputs.forEach(endpoint -> blocked.add(endpoint.nodeId()));

    frozen.forEach((node, proof) -> {
      for (var port : proof.ports().values()) {
        var endpoint = new Endpoint(node, port.portId());
        boolean input = port.direction() == PortContract.Direction.INPUT;
        int count = counts.getOrDefault(endpoint, 0);
        int possible = count + uncertain.getOrDefault(endpoint, 0);
        boolean missing = possible < port.connections().min() && (!input || !invalidInputs.contains(endpoint));
        if (!missing && count <= port.connections().max()) continue;
        issues.add(issue(input ? "INPUT_CARDINALITY" : "OUTPUT_CARDINALITY", node, null, port.portId()));
        // 输出约束影响整图可部署性。仍允许节点声明输出，以便检查无关的其余分支。
        if (input) blocked.add(node);
      }
    });
    return new Connections(incoming, blocked);
  }

  private static PortStatus checkPort(Map<String, Frozen> frozen, Set<Issue> issues, Endpoint endpoint,
      String edge, PortContract.Direction direction) {
    var node = frozen.get(endpoint.nodeId());
    if (node == null) return PortStatus.UNKNOWN; // 冻结证据未知，不能声称端口不存在。
    var port = node.ports().get(endpoint.portId());
    if (port != null && port.direction() == direction) return PortStatus.KNOWN;
    String side = direction == PortContract.Direction.OUTPUT ? "SOURCE" : "TARGET";
    String reason = port == null ? "_NOT_FOUND" : "_DIRECTION";
    issues.add(issue("EDGE_" + side + "_PORT" + reason, endpoint.nodeId(), edge, endpoint.portId()));
    return PortStatus.INVALID;
  }

  private static InputContracts inputs(String node, Frozen proof, List<Edge> incoming,
      Map<String, ResolvedNode> resolved, Map<String, EventContract> edgeContracts, Set<Issue> issues,
      EventContract boundary) {
    var bindings = new LinkedHashMap<String, List<InputContracts.Binding>>();
    if (boundary != null) {
      var port = proof.ports().get("in");
      if (port == null || port.direction() != PortContract.Direction.INPUT
          || PlanningContractChecks.compare(port.requirement(), boundary) != null) {
        issues.add(issue("SCENARIO_INPUT_MISMATCH", node, null, "in"));
        return null;
      }
      bindings.put("in", new ArrayList<>(List.of(new InputContracts.Binding(
          new Identity("input-contract"), new Identity("points"), "out", boundary))));
    }
    boolean compatible = true;
    for (var edge : incoming) {
      String portId = edge.to().portId();
      var upstream = resolved.get(edge.from().nodeId());
      if (upstream == null) {
        issues.add(issue("BLOCKED_BY_UPSTREAM", node, edge.edgeId(), portId));
        compatible = false;
        continue;
      }
      var contract = upstream.outputContracts().get(edge.from().portId());
      var mismatch = PlanningContractChecks.compare(proof.ports().get(portId).requirement(), contract);
      if (mismatch != null) {
        issues.add(new Issue("INPUT_" + mismatch.code(), node, edge.edgeId(), portId, mismatch.fieldPath(), null));
        compatible = false;
        continue;
      }
      edgeContracts.put(edge.edgeId(), contract);
      bindings.computeIfAbsent(portId, ignored -> new ArrayList<>())
          .add(new InputContracts.Binding(new Identity(edge.edgeId()), upstream.nodeId(), edge.from().portId(), contract));
    }
    return compatible ? new InputContracts(bindings) : null;
  }

  private static ResolvedNode resolve(String node, Frozen proof, InputContracts inputs, NodePlanner planner,
      Set<Issue> issues) throws InterruptedException {
    try {
      var reply = planner.resolve(proof.discovery(), inputs);
      if (!acceptReply(node, reply, issues)) return null;
      var resolution = reply.value();
      var result = resolution.node();
      var binding = proof.discovery().binding();
      if (!binding.equals(resolution.binding()) || !proof.discovery().validationAttempt().equals(resolution.validationAttempt())
          || !result.nodeId().value().equals(node) || !result.operatorType().equals(binding.operatorType())
          || !result.packageDigest().value().equals(binding.digest()) || !result.canonicalConfig().equals(proof.config())
          || !result.configFingerprint().equals(proof.discovery().configFingerprint())
          || !ports(result.portShape()).equals(proof.ports())) {
        issues.add(issue("NODE_RESOLUTION_BINDING_MISMATCH", node, null, null));
        return null;
      }
      if (!recordDiagnostics(node, result.diagnostics(), issues)) return null;
      for (var port : proof.ports().values()) {
        if (port.direction() != PortContract.Direction.OUTPUT) continue;
        var event = result.outputContracts().get(port.portId());
        var mismatch = PlanningContractChecks.compare(port.requirement(), event);
        if (mismatch != null) {
          issues.add(new Issue("OUTPUT_" + mismatch.code(), node, null, port.portId(), mismatch.fieldPath(), null));
          return null;
        }
        if (!PlanningContractChecks.matchesInherited(port, event, inputs)) {
          issues.add(issue("INHERITED_CONTRACT_MISMATCH", node, null, port.portId()));
          return null;
        }
      }
      var shape = canonicalShape(proof.ports());
      if (result.portShape().equals(shape)) return result;
      // 排序采用公共语义中的稳定端口 ID，其他内容保留已核对的原值。
      return new ResolvedNode(result.nodeId(), result.operatorType(), result.packageDigest(), result.canonicalConfig(),
          result.configFingerprint(), shape, result.outputContracts(), result.stateDescriptors(), result.requirements(),
          result.fixedDependencies(), result.requiredCapabilities(), result.diagnostics(),
          result.asyncOperation(), result.codecs());
    } catch (WireException invalid) {
      issues.add(issue("NODE_RESOLUTION_BINDING_MISMATCH", node, null, null));
      return null;
    } catch (IOException unavailable) {
      issues.add(issue("NODE_RESOLUTION_UNAVAILABLE", node, null, null));
      return null;
    }
  }

  private static Map<String, PortContract> ports(PortShape shape) {
    var ports = new TreeMap<String, PortContract>();
    for (var port : shape.ports()) ports.put(port.portId(), port);
    return ports;
  }

  private static PortShape canonicalShape(Map<String, PortContract> ports) {
    return new PortShape(List.copyOf(ports.values()));
  }

  private static boolean acceptReply(String node, Reply<?> reply, Set<Issue> issues) {
    boolean noError = recordDiagnostics(node, reply.diagnostics(), issues);
    if (reply.code().equals("OK")) return noError;
    if (noError) issues.add(issue(reply.code(), node, null, null));
    return false;
  }

  private static boolean recordDiagnostics(String node, List<Diagnostic> diagnostics, Set<Issue> issues) {
    boolean noError = true;
    for (var diagnostic : diagnostics) {
      issues.add(new Issue(diagnostic.code(), node, null, null, null, diagnostic));
      if (diagnostic.severity() == Diagnostic.Severity.ERROR) noError = false;
    }
    return noError;
  }

  private static Issue issue(String code, String node, String edge, String port) {
    return new Issue(code, node, edge, port, null, null);
  }
}
